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

import com.mindphunk.cascade.runtime.BatchLoader
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicInteger

/**
 * Simulated Pet Shop backend services with invocation counters so callers and tests can
 * observe O(1) stream skipping, deterministic quiescent batching, automatic `cascadeLeaf` deduplication,
 * and lazy dead-branch pruning directly.
 */
class PetShopBackends(
    val catalogSize: Int = 10_000,
    private val simulatedRpcDelayMs: Long = 10L,
) {
    val catalogFetchCount = AtomicInteger(0)
    val catalogBatchRpcCount = AtomicInteger(0)
    val userPrefRpcCount = AtomicInteger(0)
    val exchangeRateRpcCount = AtomicInteger(0)
    val shelterBatchRpcCount = AtomicInteger(0)
    val inventoryBatchRpcCount = AtomicInteger(0)
    val vetBatchRpcCount = AtomicInteger(0)
    val vetFetchCount = AtomicInteger(0)
    val telemetryConfigRpcCount = AtomicInteger(0)

    private val speciesList = listOf("Dog", "Cat", "Rabbit", "Parrot")
    private val breedsBySpecies = mapOf(
        "Dog" to listOf("Kelpie", "Border Collie", "Corgi", "Golden Retriever"),
        "Cat" to listOf("Ragdoll", "Siamese", "Maine Coon", "Domestic Shorthair"),
        "Rabbit" to listOf("Holland Lop", "Netherland Dwarf"),
        "Parrot" to listOf("Cockatiel", "Galah", "Budgerigar"),
    )
    private val cities = listOf("Adelaide", "Melbourne", "Sydney", "Brisbane")

    val shelterLoader: BatchLoader<String, ShelterInfo> = BatchLoader(
        groupName = "petshop.shelters",
        windowMs = 60_000L, // Quiescent round coordinator flushes immediately in 0ms
    ) { shelterIds ->
        shelterBatchRpcCount.incrementAndGet()
        delay(simulatedRpcDelayMs)
        shelterIds.associateWith { id ->
            val num = id.removePrefix("shelter-").toIntOrNull() ?: 0
            ShelterInfo(
                shelterId = id,
                name = "Paws & Claws Sanctuary #$num",
                city = cities[num % cities.size],
                verified = true,
            )
        }
    }

    val inventoryLoader: BatchLoader<String, InventoryStatus> = BatchLoader(
        groupName = "petshop.inventory",
        windowMs = 60_000L,
    ) { petIds ->
        inventoryBatchRpcCount.incrementAndGet()
        delay(simulatedRpcDelayMs)
        petIds.associateWith { id ->
            val num = id.removePrefix("pet-").toIntOrNull() ?: 0
            InventoryStatus(
                petId = id,
                available = num % 7 != 0,
                adoptionHoldCount = num % 3,
            )
        }
    }

    val vetLoader: BatchLoader<String, VetRecord> = BatchLoader(
        groupName = "petshop.vet",
        windowMs = 60_000L,
    ) { vetIds ->
        vetBatchRpcCount.incrementAndGet()
        delay(simulatedRpcDelayMs)
        vetIds.associateWith { id ->
            vetFetchCount.incrementAndGet()
            VetRecord(
                vetRecordId = id,
                vaccinated = true,
                lastCheckupDate = "2026-11-15",
            )
        }
    }

    val catalogLoader: BatchLoader<Int, PetSummary> = BatchLoader(
        groupName = "petshop.catalog",
        windowMs = 60_000L,
    ) { indices ->
        catalogBatchRpcCount.incrementAndGet()
        delay(simulatedRpcDelayMs)
        indices.associateWith { index ->
            catalogFetchCount.incrementAndGet()
            val species = speciesList[index % speciesList.size]
            val breeds = breedsBySpecies.getValue(species)
            val breed = breeds[index % breeds.size]
            PetSummary(
                petId = "pet-$index",
                name = "${species.take(3)}-$index",
                species = species,
                breed = breed,
                basePriceCents = 15_000L + (index % 5) * 5_000L,
                shelterId = "shelter-${index % 4}",
                vetRecordId = "vet-$index",
            )
        }
    }

    suspend fun fetchCatalogEntry(index: Int): PetSummary = catalogLoader.load(index)

    suspend fun fetchUserPreferences(userId: String): UserPreferences {
        userPrefRpcCount.incrementAndGet()
        delay(simulatedRpcDelayMs)
        return UserPreferences(
            userId = userId,
            displayName = "Adopter-$userId",
            favoriteSpecies = "Dog",
            loyaltyDiscountPct = 10,
        )
    }

    suspend fun fetchExchangeRate(currency: String): Double {
        exchangeRateRpcCount.incrementAndGet()
        delay(simulatedRpcDelayMs)
        return when (currency.uppercase()) {
            "AUD" -> 1.52
            "EUR" -> 0.92
            "GBP" -> 0.79
            else -> 1.0
        }
    }

    suspend fun fetchTelemetryRegionTag(): String {
        telemetryConfigRpcCount.incrementAndGet()
        delay(simulatedRpcDelayMs)
        return "ap-southeast-2"
    }
}
