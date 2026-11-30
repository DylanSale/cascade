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
import com.mindphunk.cascade.runtime.CascadeProfiledResult
import com.mindphunk.cascade.runtime.cascadeGraphProfiled
import com.mindphunk.cascade.runtime.cascadeLeaf

/**
 * Multi-output result showing QFlow-style per-field dead-branch pruning:
 * if a caller only reads [card], [vetAuditSummary] is never fetched or evaluated.
 */
data class PetHydrationOutputs(
    val card: HydratedPetCard,
    val vetAuditSummary: String,
)

/**
 * Prototype non-suspending Pet Shop hydration DAG showcasing:
 * - Zero `suspend`, zero `cascadeValue`, and zero `.await()` in graph wiring code.
 * - Implicit `@Cascade` on `private fun ... = cascadeLeaf { ... }` with auto-inferred Perfetto locations.
 * - Per-field lazy `data class` projection (`PetHydrationOutputs`).
 */
class PurePetShopDag(
    private val backends: PetShopBackends,
) {
    private fun loadUserPrefs(userId: String): UserPreferences = cascadeLeaf {
        backends.fetchUserPreferences(userId)
    }

    private fun loadFxRate(currency: String): Double = cascadeLeaf {
        backends.fetchExchangeRate(currency)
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

    @Cascade
    fun hydrateWithOutputs(
        summary: PetSummary,
        userId: String,
        currency: String,
        includeVetHistory: Boolean,
    ): PetHydrationOutputs {
        val prefs = loadUserPrefs(userId)
        val rate = loadFxRate(currency)
        val shelter = loadShelter(summary.shelterId)
        val inventory = loadInventory(summary.petId)
        val vetSummary = if (includeVetHistory) {
            val rec = loadVetRecord(summary.vetRecordId)
            "Vaccinated (checkup ${rec.lastCheckupDate})"
        } else {
            null
        }
        val discounted = summary.basePriceCents * (100 - prefs.loyaltyDiscountPct) / 100
        val price = "%.2f".format((discounted / 100.0) * rate)
        val card = HydratedPetCard(
            petId = summary.petId,
            name = summary.name,
            species = summary.species,
            breed = summary.breed,
            displayPrice = price,
            shelterName = shelter.name,
            shelterCity = shelter.city,
            available = inventory.available,
            isFavoriteMatch = summary.species.equals(prefs.favoriteSpecies, ignoreCase = true),
            vetSummary = vetSummary,
        )
        val audit = loadVetRecord(summary.vetRecordId).lastCheckupDate
        return PetHydrationOutputs(card = card, vetAuditSummary = audit)
    }

    @Cascade
    fun hydrateSinglePet(
        summary: PetSummary,
        userId: String,
        currency: String,
        includeVetHistory: Boolean,
    ): HydratedPetCard = hydrateWithOutputs(summary, userId, currency, includeVetHistory).card

    suspend fun runHydration(
        summary: PetSummary,
        userId: String,
        currency: String,
        includeVetHistory: Boolean,
    ): CascadeProfiledResult<HydratedPetCard> = cascadeGraphProfiled {
        hydrateSinglePet(summary, userId, currency, includeVetHistory)
    }
}
