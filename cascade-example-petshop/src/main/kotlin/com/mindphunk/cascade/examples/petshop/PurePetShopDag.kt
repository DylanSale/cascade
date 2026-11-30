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
 * Prototype non-suspending Pet Shop hydration DAG showcasing zero `suspend`, zero `cascadeValue`,
 * and zero `.await()` in graph wiring code.
 */
class PurePetShopDag(
    private val backends: PetShopBackends,
) {
    @Cascade
    fun loadUserPrefs(userId: String): UserPreferences = cascadeLeaf("pure.userPrefs") {
        backends.fetchUserPreferences(userId)
    }

    @Cascade
    fun loadFxRate(currency: String): Double = cascadeLeaf("pure.fxRate") {
        backends.fetchExchangeRate(currency)
    }

    @Cascade
    fun loadShelter(shelterId: String): ShelterInfo = cascadeLeaf("pure.shelter") {
        backends.shelterLoader.load(shelterId)
    }

    @Cascade
    fun loadInventory(petId: String): InventoryStatus = cascadeLeaf("pure.inventory") {
        backends.inventoryLoader.load(petId)
    }

    @Cascade
    fun loadVetRecord(vetRecordId: String): VetRecord = cascadeLeaf("pure.vet") {
        backends.vetLoader.load(vetRecordId)
    }

    @Cascade
    fun hydrateSinglePet(
        summary: PetSummary,
        userId: String,
        currency: String,
        includeVetHistory: Boolean,
    ): HydratedPetCard {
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
        return HydratedPetCard(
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
    }

    suspend fun runHydration(
        summary: PetSummary,
        userId: String,
        currency: String,
        includeVetHistory: Boolean,
    ): CascadeProfiledResult<HydratedPetCard> = cascadeGraphProfiled {
        hydrateSinglePet(summary, userId, currency, includeVetHistory)
    }
}
