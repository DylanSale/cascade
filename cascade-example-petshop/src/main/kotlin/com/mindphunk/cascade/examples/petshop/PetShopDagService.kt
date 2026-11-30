/*
 * Copyright 2026 Dylan Sale
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.mindphunk.cascade.examples.petshop

import com.mindphunk.cascade.runtime.Cascade
import com.mindphunk.cascade.runtime.CascadeProfileReport
import com.mindphunk.cascade.runtime.LazyValue
import com.mindphunk.cascade.runtime.Memoize
import com.mindphunk.cascade.runtime.WarmStream
import com.mindphunk.cascade.runtime.awaitAll
import com.mindphunk.cascade.runtime.cascadeProfiled
import com.mindphunk.cascade.runtime.cascadeRandomAccessStream
import com.mindphunk.cascade.runtime.cascadeValue
import com.mindphunk.cascade.runtime.collectToList
import java.util.Locale

/**
 * Pet Shop Applicative DAG service compiled by the Cascade K2 compiler plugin.
 *
 * Demonstrates:
 * 1. O(1) structural pagination over a 10,000-entry [com.mindphunk.cascade.runtime.WarmStream] via `skip(offset).take(limit)`.
 * 2. Lazy side-channel telemetry via `tapWith` (pruning `telemetryConfig` RPC when disabled).
 * 3. Per-request `@Memoize` FX rate deduplication across all hydrated pets.
 * 4. Tier-1 parallel demand hoisting + Tier-2 conditional vet-history hydration.
 * 5. Deterministic quiescent-round `BatchLoader` coalescing across shelters, inventory, and vet records.
 * 6. Built-in `cascadeProfiled` critical-path/slack/drag & Perfetto JSON profiling.
 */
class PetShopDagService(
    private val backends: PetShopBackends,
) {
    @Cascade
    @Memoize
    suspend fun loadExchangeRate(currency: String): Double = backends.fetchExchangeRate(currency)

    @Cascade
    suspend fun loadUserPreferences(userId: String): UserPreferences = backends.fetchUserPreferences(userId)

    @Cascade
    suspend fun loadShelter(shelterId: String): ShelterInfo = backends.shelterLoader.load(shelterId)

    @Cascade
    suspend fun loadInventory(petId: String): InventoryStatus = backends.inventoryLoader.load(petId)

    @Cascade
    suspend fun loadVetRecord(vetRecordId: String): VetRecord = backends.vetLoader.load(vetRecordId)

    @Cascade
    suspend fun hydratePet(
        summary: PetSummary,
        prefs: LazyValue<UserPreferences>,
        fxRate: LazyValue<Double>,
        includeVetHistory: Boolean,
    ): HydratedPetCard {
        val shelter = cascadeValue(location = "shelter:${summary.shelterId}") {
            loadShelter(summary.shelterId)
        }
        val inventory = cascadeValue(location = "inventory:${summary.petId}") {
            loadInventory(summary.petId)
        }
        val vet = if (includeVetHistory) {
            cascadeValue(location = "vet:${summary.vetRecordId}") {
                loadVetRecord(summary.vetRecordId)
            }
        } else {
            null
        }

        // K2 CascadeDemandHoister automatically prefetches all independent nodes in parallel!
        val userPrefs = prefs.await()
        val rate = fxRate.await()
        val shelterInfo = shelter.await()
        val inventoryInfo = inventory.await()
        val vetSummary = if (vet != null) {
            val record = vet.await()
            val vax = if (record.vaccinated) "Vaccinated" else "Pending"
            "$vax (checkup ${record.lastCheckupDate})"
        } else {
            null
        }

        val discountedCents = summary.basePriceCents * (100 - userPrefs.loyaltyDiscountPct) / 100
        val convertedAmount = (discountedCents / 100.0) * rate
        val displayPrice = String.format(Locale.US, "%.2f", convertedAmount)

        return HydratedPetCard(
            petId = summary.petId,
            name = summary.name,
            species = summary.species,
            breed = summary.breed,
            displayPrice = displayPrice,
            shelterName = shelterInfo.name,
            shelterCity = shelterInfo.city,
            available = inventoryInfo.available,
            isFavoriteMatch = summary.species.equals(userPrefs.favoriteSpecies, ignoreCase = true),
            vetSummary = vetSummary,
        )
    }

    @Cascade
    suspend fun hydratePage(
        page: List<PetSummary>,
        prefs: LazyValue<UserPreferences>,
        fxRate: LazyValue<Double>,
        includeVetHistory: Boolean,
    ): List<HydratedPetCard> {
        val hydratedNodes = page.map { summary ->
            cascadeValue(location = "hydrate:${summary.petId}") {
                hydratePet(summary, prefs, fxRate, includeVetHistory)
            }
        }
        return hydratedNodes.awaitAll()
    }

    @Cascade
    suspend fun collectPageWithTelemetry(
        resultsStream: WarmStream<PetSummary>,
        telemetryStream: WarmStream<StreamTelemetryEvent>,
    ): Pair<List<PetSummary>, List<StreamTelemetryEvent>> {
        val telemetryNode = cascadeValue(location = "streamTelemetry") {
            telemetryStream.collectToList()
        }
        val pageNode = cascadeValue(location = "catalogPage") {
            resultsStream.collectToList()
        }
        // Both are Tier-1 unconditional: telemetryNode registers its tap ticket first,
        // then pageNode streams items through resultsStream into the side-channel log.
        val telemetry = telemetryNode.await()
        val page = pageNode.await()
        return page to telemetry
    }

    /**
     * Executes the full Pet Shop catalog DAG and streams progressive [SseEvent] frames to [onEvent].
     */
    suspend fun streamCatalogSse(
        request: PetCatalogRequest,
        onEvent: suspend (SseEvent) -> Unit,
    ): CascadeProfileReport {
        val profiled = cascadeProfiled {
            val prefs = cascadeValue(location = "userPrefs:${request.userId}") {
                loadUserPreferences(request.userId)
            }
            val fxRate = cascadeValue(location = "fxRate:${request.currency}") {
                loadExchangeRate(request.currency)
            }
            val telemetryRegion = cascadeValue(location = "telemetryRegion") {
                backends.fetchTelemetryRegionTag()
            }

            // O(1) skippable WarmStream over the full 10,000-item catalog
            val catalogStream = cascadeRandomAccessStream(size = backends.catalogSize) { idx ->
                backends.fetchCatalogEntry(idx)
            }
            val pageStream = catalogStream.skip(request.offset).take(request.limit)

            // Lazy side-channel telemetry tap: telemetryRegion is ONLY fetched if includeTelemetry == true
            val (resultsStream, telemetryStream) = pageStream.tapWith(telemetryRegion) { pet, idx, elapsedNs, region ->
                StreamTelemetryEvent(
                    petId = pet.petId,
                    index = idx,
                    elapsedNanos = elapsedNs,
                    regionTag = region,
                )
            }

            val (page, telemetryEvents) = if (request.includeTelemetry) {
                collectPageWithTelemetry(resultsStream, telemetryStream)
            } else {
                resultsStream.collectToList() to emptyList()
            }
            val cards = hydratePage(page, prefs, fxRate, request.includeVetHistory)
            cards to telemetryEvents
        }

        val (cards, telemetryEvents) = profiled.value
        val report = profiled.profile
        var seq = 1

        for (card in cards) {
            onEvent(SseEvent(id = "${seq++}", event = "pet", data = card.toJson()))
        }
        for (telemetry in telemetryEvents) {
            onEvent(SseEvent(id = "${seq++}", event = "telemetry", data = telemetry.toJson()))
        }

        val profileSummaryJson = "{" +
            "\"totalDurationMs\":${report.totalDurationNanos / 1_000_000L}," +
            "\"nodes\":${report.nodes.size}," +
            "\"batchRounds\":${report.totalBatchRounds}," +
            "\"memoHits\":${report.totalMemoHits}," +
            "\"memoMisses\":${report.totalMemoMisses}," +
            "\"criticalPathLength\":${report.criticalPathSpanIds.size}" +
            "}"
        onEvent(SseEvent(id = "${seq++}", event = "profile", data = profileSummaryJson))
        onEvent(SseEvent(id = "${seq++}", event = "done", data = "{\"count\":${cards.size}}"))
        return report
    }
}
