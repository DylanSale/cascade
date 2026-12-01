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
import com.mindphunk.cascade.runtime.Memoize
import com.mindphunk.cascade.runtime.WarmStream
import com.mindphunk.cascade.runtime.cascadeLeaf
import com.mindphunk.cascade.runtime.cascadeMap
import com.mindphunk.cascade.runtime.cascadeProfiled
import com.mindphunk.cascade.runtime.collectToList
import com.mindphunk.cascade.runtime.randomAccessStream
import com.mindphunk.cascade.runtime.tapWithLazy
import java.util.Locale

/**
 * Multi-output result demonstrating QFlow-style per-field dead-branch pruning:
 * if a caller only reads [card], [vetAuditSummary] is never prefetched or evaluated.
 */
data class PetHydrationOutputs(
    val card: HydratedPetCard,
    val vetAuditSummary: String,
)

/**
 * Pure, non-suspending Pet Shop Applicative DAG service compiled by the Cascade K2 compiler plugin.
 *
 * Zero `suspend` on `@Cascade` functions, zero `cascadeValue`, and zero `.await()`:
 * 1. O(1) structural pagination over a 10,000-entry [WarmStream] via `skip(offset).take(limit)`.
 * 2. Lazy side-channel telemetry via `tapWithLazy` (pruning `telemetryRegion` RPC when disabled).
 * 3. Per-request `@Memoize` FX rate deduplication across all hydrated pets.
 * 4. Parallel page fan-out via `cascadeMap` with deterministic quiescent-round `BatchLoader` coalescing.
 * 5. Per-field lazy `data class` multi-output pruning (`PetHydrationOutputs`) and lazy `if` pruning.
 * 6. Built-in `cascadeProfiled` critical-path/slack/drag & Perfetto JSON profiling.
 */
class PetShopDagService(
    private val backends: PetShopBackends,
) {
    @Cascade
    @Memoize
    fun loadExchangeRate(currency: String): Double = cascadeLeaf {
        backends.fetchExchangeRate(currency)
    }

    private fun loadUserPreferences(userId: String): UserPreferences = cascadeLeaf {
        backends.fetchUserPreferences(userId)
    }

    private fun loadTelemetryRegion(): String = cascadeLeaf {
        backends.fetchTelemetryRegionTag()
    }

    private fun loadShelter(shelterId: String): ShelterInfo = cascadeLeaf {
        backends.shelterLoader.load(shelterId)
    }

    private fun loadInventory(petId: String): InventoryStatus = cascadeLeaf {
        backends.inventoryLoader.load(petId)
    }

    private fun loadVetRecord(vetRecordId: String): VetRecord = cascadeLeaf {
        backends.vetLoader.load(vetRecordId)
    }

    private fun openPaginatedCatalogStream(offset: Int, limit: Int): WarmStream<PetSummary> = randomAccessStream(size = backends.catalogSize) { idx ->
        backends.fetchCatalogEntry(idx)
    }.skip(offset).take(limit)

    private fun collectPets(stream: WarmStream<PetSummary>): List<PetSummary> = cascadeLeaf {
        stream.collectToList()
    }

    private fun collectTelemetry(stream: WarmStream<StreamTelemetryEvent>): List<StreamTelemetryEvent> = cascadeLeaf {
        stream.collectToList()
    }

    @Cascade
    fun hydrateWithOutputs(
        summary: PetSummary,
        prefs: UserPreferences,
        fxRate: Double,
        includeVetHistory: Boolean,
    ): PetHydrationOutputs {
        val shelter = loadShelter(summary.shelterId)
        val inventory = loadInventory(summary.petId)
        val vetSummary = if (includeVetHistory) {
            val record = loadVetRecord(summary.vetRecordId)
            val vax = if (record.vaccinated) "Vaccinated" else "Pending"
            "$vax (checkup ${record.lastCheckupDate})"
        } else {
            null
        }

        val discountedCents = summary.basePriceCents * (100 - prefs.loyaltyDiscountPct) / 100
        val displayPrice = String.format(Locale.US, "%.2f", (discountedCents / 100.0) * fxRate)

        val card = HydratedPetCard(
            petId = summary.petId,
            name = summary.name,
            species = summary.species,
            breed = summary.breed,
            displayPrice = displayPrice,
            shelterName = shelter.name,
            shelterCity = shelter.city,
            available = inventory.available,
            isFavoriteMatch = summary.species.equals(prefs.favoriteSpecies, ignoreCase = true),
            vetSummary = vetSummary,
        )
        // Always wired as a second output, but completely pruned whenever callers only read `.card`!
        val audit = loadVetRecord(summary.vetRecordId).lastCheckupDate
        return PetHydrationOutputs(card = card, vetAuditSummary = audit)
    }

    @Cascade
    fun hydratePage(
        page: List<PetSummary>,
        prefs: UserPreferences,
        fxRate: Double,
        includeVetHistory: Boolean,
    ): Pair<List<HydratedPetCard>, List<VetAuditEvent>> {
        val cards = page.cascadeMap { summary ->
            hydrateWithOutputs(summary, prefs, fxRate, includeVetHistory).card
        }
        val audits = page.cascadeMap { summary ->
            VetAuditEvent(
                petId = summary.petId,
                lastCheckupDate = hydrateWithOutputs(summary, prefs, fxRate, includeVetHistory).vetAuditSummary,
            )
        }
        return cards to audits
    }

    @Cascade
    fun collectPageAndTelemetry(
        resultsStream: WarmStream<PetSummary>,
        telemetryStream: WarmStream<StreamTelemetryEvent>,
    ): Pair<List<StreamTelemetryEvent>, List<PetSummary>> = // Telemetry cursor opens first so side-channel captures every item emitted by resultsStream
        collectTelemetry(telemetryStream) to collectPets(resultsStream)

    @Cascade
    fun runCatalogDag(request: PetCatalogRequest): Triple<List<HydratedPetCard>, List<VetAuditEvent>, List<StreamTelemetryEvent>> {
        val prefs = loadUserPreferences(request.userId)
        val fxRate = loadExchangeRate(request.currency)
        val telemetryRegion = loadTelemetryRegion()

        val pageStream = openPaginatedCatalogStream(request.offset, request.limit)
        val (resultsStream, telemetryStream) = pageStream.tapWithLazy(telemetryRegion) { pet, idx, elapsedNs, region ->
            StreamTelemetryEvent(
                petId = pet.petId,
                index = idx,
                elapsedNanos = elapsedNs,
                regionTag = region,
            )
        }

        val (telemetryEvents, page) = if (request.includeTelemetry) {
            collectPageAndTelemetry(resultsStream, telemetryStream)
        } else {
            emptyList<StreamTelemetryEvent>() to collectPets(resultsStream)
        }

        val (cards, auditEvents) = hydratePage(page, prefs, fxRate, request.includeVetHistory)
        return Triple(cards, auditEvents, telemetryEvents)
    }

    /**
     * Executes the pure Pet Shop catalog DAG inside [cascadeProfiled] and streams
     * progressive [SseEvent] frames to [onEvent].
     */
    suspend fun streamCatalogSse(
        request: PetCatalogRequest,
        onEvent: suspend (SseEvent) -> Unit,
    ): CascadeProfileReport {
        val profiled = cascadeProfiled {
            val (cards, audits, telemetry) = runCatalogDag(request)
            Triple(
                cards,
                if (request.includeAudit) audits else emptyList(),
                telemetry,
            )
        }

        val (cards, auditEvents, telemetryEvents) = profiled.value
        val report = profiled.profile
        var seq = 1

        for (card in cards) {
            onEvent(SseEvent(id = "${seq++}", event = "pet", data = card.toJson()))
        }
        for (audit in auditEvents) {
            onEvent(SseEvent(id = "${seq++}", event = "audit", data = audit.toJson()))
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
