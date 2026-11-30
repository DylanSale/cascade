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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PetShopExampleTest {

    @Test
    fun `deep pagination uses O(1) skip, coalesces hydration batches, and lazily prunes vet and telemetry RPCs`() = runBlocking(Dispatchers.Default) {
        val backends = PetShopBackends(catalogSize = 10_000, simulatedRpcDelayMs = 10L)
        val service = PetShopDagService(backends)
        val events = mutableListOf<SseEvent>()

        val report = service.streamCatalogSse(
            request = PetCatalogRequest(
                userId = "adopter-42",
                currency = "AUD",
                offset = 9_990,
                limit = 5,
                includeVetHistory = false,
                includeTelemetry = false,
            ),
        ) { events.add(it) }

        val petEvents = events.filter { it.event == "pet" }
        val telemetryEvents = events.filter { it.event == "telemetry" }
        assertEquals(5, petEvents.size, "Expected 5 hydrated pet SSE events")
        assertEquals(0, telemetryEvents.size, "Telemetry events must be omitted when includeTelemetry=false")
        assertTrue(petEvents.first().data.contains("\"petId\":\"pet-9990\""))
        assertTrue(petEvents.last().data.contains("\"petId\":\"pet-9994\""))
        assertTrue(petEvents.all { it.data.contains("\"vetSummary\":null") })
        assertEquals("profile", events[events.size - 2].event)
        assertEquals("done", events.last().event)

        // Verify Cascade optimizations directly via backend RPC counters
        assertEquals(5, backends.catalogFetchCount.get(), "O(1) skip(9990).take(5) must only fetch 5 catalog entries")
        assertEquals(1, backends.userPrefRpcCount.get(), "User preferences fetched once")
        assertEquals(1, backends.exchangeRateRpcCount.get(), "@Memoize FX rate fetched once")
        assertEquals(1, backends.shelterBatchRpcCount.get(), "All shelter lookups must coalesce into 1 quiescent batch")
        assertEquals(1, backends.inventoryBatchRpcCount.get(), "All inventory lookups must coalesce into 1 quiescent batch")
        assertEquals(0, backends.vetBatchRpcCount.get(), "Vet history must be lazily pruned when disabled")
        assertEquals(0, backends.telemetryConfigRpcCount.get(), "tapWith telemetryConfig must be lazily pruned when disabled")

        // Verify CascadeProfiler captured critical path and valid Perfetto JSON
        assertTrue(report.criticalPathSpanIds.isNotEmpty())
        assertEquals(2, report.totalBatchRounds, "Expected 2 quiescent batch rounds (shelters + inventory)")
        assertTrue(report.toPerfettoJson().contains("\"Cascade DAG Nodes\""))
    }

    @Test
    fun `enabling vet history and telemetry activates Tier-2 vet batch and tapWith side-channel`() = runBlocking(Dispatchers.Default) {
        val backends = PetShopBackends(catalogSize = 1_000, simulatedRpcDelayMs = 10L)
        val service = PetShopDagService(backends)
        val events = mutableListOf<SseEvent>()

        val report = service.streamCatalogSse(
            request = PetCatalogRequest(
                userId = "adopter-99",
                currency = "USD",
                offset = 500,
                limit = 4,
                includeVetHistory = true,
                includeTelemetry = true,
            ),
        ) { events.add(it) }

        val petEvents = events.filter { it.event == "pet" }
        val telemetryEvents = events.filter { it.event == "telemetry" }
        assertEquals(4, petEvents.size)
        assertEquals(4, telemetryEvents.size)
        assertTrue(petEvents.all { it.data.contains("Vaccinated (checkup 2026-11-15)") })
        assertTrue(telemetryEvents.all { it.data.contains("\"region\":\"ap-southeast-2\"") })

        assertEquals(4, backends.catalogFetchCount.get())
        assertEquals(1, backends.shelterBatchRpcCount.get())
        assertEquals(1, backends.inventoryBatchRpcCount.get())
        assertEquals(1, backends.vetBatchRpcCount.get(), "All 4 vet lookups must coalesce into 1 quiescent batch")
        assertEquals(1, backends.telemetryConfigRpcCount.get(), "tapWith telemetryConfig runs once when tapped")
        assertEquals(3, report.totalBatchRounds, "Expected 3 quiescent batch rounds (shelters + inventory + vet)")
    }

    @Test
    fun `live HTTP SSE server streams hydrated pet events and serves Perfetto JSON profile`() {
        val backends = PetShopBackends(catalogSize = 5_000, simulatedRpcDelayMs = 5L)
        val service = PetShopDagService(backends)

        PetShopSseServer(service, port = 0).use { server ->
            server.start()
            val client = HttpClient.newHttpClient()

            val streamRequest = HttpRequest.newBuilder()
                .uri(
                    URI.create(
                        "http://127.0.0.1:${server.actualPort}/pets/stream" +
                            "?userId=dylan&currency=AUD&offset=4995&limit=3&includeVetHistory=true&includeTelemetry=true",
                    ),
                )
                .GET()
                .build()

            val streamResponse = client.send(streamRequest, HttpResponse.BodyHandlers.ofString())
            assertEquals(200, streamResponse.statusCode())
            val contentType = streamResponse.headers().firstValue("Content-Type").orElse("")
            assertTrue(contentType.startsWith("text/event-stream"), "Expected text/event-stream, got: $contentType")

            val body = streamResponse.body()
            assertTrue(body.contains("event: pet\n"))
            assertTrue(body.contains("\"petId\":\"pet-4995\""))
            assertTrue(body.contains("\"petId\":\"pet-4997\""))
            assertTrue(body.contains("event: telemetry\n"))
            assertTrue(body.contains("event: profile\n"))
            assertTrue(body.contains("event: done\n"))
            assertFalse(body.contains("\"petId\":\"pet-0\""))

            val profileRequest = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:${server.actualPort}/pets/profile.json"))
                .GET()
                .build()
            val profileResponse = client.send(profileRequest, HttpResponse.BodyHandlers.ofString())
            assertEquals(200, profileResponse.statusCode())
            val perfettoJson = profileResponse.body()
            assertTrue(perfettoJson.contains("\"traceEvents\""))
            assertTrue(perfettoJson.contains("\"Critical Path\""))
            assertTrue(perfettoJson.contains("\"Batch Rounds\""))
        }
    }

    @Test
    fun `pure non-suspending @Cascade PetShop DAG hydrates in parallel and lazily prunes vet history`() = runBlocking(Dispatchers.Default) {
        val backends = PetShopBackends(catalogSize = 100, simulatedRpcDelayMs = 10L)
        val summary = backends.fetchCatalogEntry(7)
        val pureDag = PurePetShopDag(backends)

        val res = pureDag.runHydration(
            summary = summary,
            userId = "dylan",
            currency = "AUD",
            includeVetHistory = false,
        )

        assertEquals("pet-7", res.value.petId)
        assertEquals(null, res.value.vetSummary)
        assertEquals(1, backends.userPrefRpcCount.get())
        assertEquals(1, backends.exchangeRateRpcCount.get())
        assertEquals(1, backends.shelterBatchRpcCount.get())
        assertEquals(1, backends.inventoryBatchRpcCount.get())
        assertEquals(0, backends.vetBatchRpcCount.get(), "Vet history must be lazily pruned")
        assertTrue(res.profile.toPerfettoJson().contains("\"Critical Path\""))
    }
}
