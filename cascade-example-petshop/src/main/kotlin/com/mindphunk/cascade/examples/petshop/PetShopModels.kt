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

data class PetCatalogRequest(
    val userId: String,
    val currency: String = "USD",
    val offset: Int = 0,
    val limit: Int = 5,
    val includeVetHistory: Boolean = false,
    val includeTelemetry: Boolean = false,
    val includeAudit: Boolean = false,
)

data class PetSummary(
    val petId: String,
    val name: String,
    val species: String,
    val breed: String,
    val basePriceCents: Long,
    val shelterId: String,
    val vetRecordId: String,
)

data class UserPreferences(
    val userId: String,
    val displayName: String,
    val favoriteSpecies: String,
    val loyaltyDiscountPct: Int,
)

data class ShelterInfo(
    val shelterId: String,
    val name: String,
    val city: String,
    val verified: Boolean,
)

data class InventoryStatus(
    val petId: String,
    val available: Boolean,
    val adoptionHoldCount: Int,
)

data class VetRecord(
    val vetRecordId: String,
    val vaccinated: Boolean,
    val lastCheckupDate: String,
)

data class HydratedPetCard(
    val petId: String,
    val name: String,
    val species: String,
    val breed: String,
    val displayPrice: String,
    val shelterName: String,
    val shelterCity: String,
    val available: Boolean,
    val isFavoriteMatch: Boolean,
    val vetSummary: String?,
) {
    fun toJson(): String {
        val vetJson = if (vetSummary != null) "\"${escapeJsonValue(vetSummary)}\"" else "null"
        return "{" +
            "\"petId\":\"${escapeJsonValue(petId)}\"," +
            "\"name\":\"${escapeJsonValue(name)}\"," +
            "\"species\":\"${escapeJsonValue(species)}\"," +
            "\"breed\":\"${escapeJsonValue(breed)}\"," +
            "\"displayPrice\":\"${escapeJsonValue(displayPrice)}\"," +
            "\"shelterName\":\"${escapeJsonValue(shelterName)}\"," +
            "\"shelterCity\":\"${escapeJsonValue(shelterCity)}\"," +
            "\"available\":$available," +
            "\"isFavoriteMatch\":$isFavoriteMatch," +
            "\"vetSummary\":$vetJson" +
            "}"
    }
}

data class StreamTelemetryEvent(
    val petId: String,
    val index: Int,
    val elapsedNanos: Long,
    val regionTag: String,
) {
    fun toJson(): String = "{" +
        "\"petId\":\"${escapeJsonValue(petId)}\"," +
        "\"index\":$index," +
        "\"elapsedUs\":${elapsedNanos / 1_000L}," +
        "\"region\":\"${escapeJsonValue(regionTag)}\"" +
        "}"
}

data class VetAuditEvent(
    val petId: String,
    val lastCheckupDate: String,
) {
    fun toJson(): String = "{" +
        "\"petId\":\"${escapeJsonValue(petId)}\"," +
        "\"lastCheckupDate\":\"${escapeJsonValue(lastCheckupDate)}\"" +
        "}"
}

data class SseEvent(
    val id: String,
    val event: String,
    val data: String,
) {
    fun toWireFormat(): String = "id: $id\nevent: $event\ndata: $data\n\n"
}

internal fun escapeJsonValue(raw: String): String = buildString(raw.length) {
    for (ch in raw) {
        when (ch) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(ch)
        }
    }
}
