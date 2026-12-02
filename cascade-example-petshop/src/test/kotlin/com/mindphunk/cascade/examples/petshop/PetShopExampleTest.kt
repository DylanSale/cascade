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
import kotlinx.coroutines.withTimeout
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

        val report = withTimeout(5_000L) {
            service.streamCatalogSse(
                request = PetCatalogRequest(
                    userId = "adopter-42",
                    currency = "AUD",
                    offset = 9_990,
                    limit = 5,
                    includeVetHistory = false,
                    includeTelemetry = false,
                ),
            ) { events.add(it) }
        }

        val petEvents = events.filter { it.event == "pet" }
        val telemetryEvents = events.filter { it.event == "telemetry" }
        assertEquals(5, petEvents.size, "Expected 5 hydrated pet SSE events")
        assertEquals(0, telemetryEvents.size, "Telemetry events must be omitted when includeTelemetry=false")
        assertTrue(petEvents.first().data.contains("\"petId\":\"pet-9990\""))
        assertTrue(petEvents.last().data.contains("\"petId\":\"pet-9994\""))
        assertTrue(petEvents.all { it.data.contains("\"vetSummary\":null") })
        assertEquals("profile", events[events.size - 2].event)
        assertEquals("done", events.last().event)

        // Verify Cascade pure DAG optimizations directly via backend RPC counters
        assertEquals(5, backends.catalogFetchCount.get(), "O(1) skip(9990).take(5) must only fetch 5 catalog entries")
        assertEquals(1, backends.catalogBatchRpcCount.get(), "Bounded take(5) on randomAccessStream must coalesce all 5 catalog entries into 1 quiescent batch")
        assertEquals(1, backends.userPrefRpcCount.get(), "User preferences fetched once")
        assertEquals(1, backends.exchangeRateRpcCount.get(), "Auto-memoized cascadeLeaf FX rate fetched once")
        assertEquals(1, backends.shelterBatchRpcCount.get(), "All shelter lookups must coalesce into 1 quiescent batch")
        assertEquals(1, backends.inventoryBatchRpcCount.get(), "All inventory lookups must coalesce into 1 quiescent batch")
        assertEquals(0, backends.vetBatchRpcCount.get(), "Vet history & PetHydrationOutputs.vetAuditSummary must be lazily pruned")
        assertEquals(0, backends.vetFetchCount.get(), "loadVetRecord must never be called when includeVetHistory=false and includeAudit=false")
        assertEquals(0, events.count { it.event == "audit" }, "Audit events must be omitted when includeAudit=false")
        assertEquals(0, backends.telemetryConfigRpcCount.get(), "tapWithLazy telemetryRegion must be lazily pruned when disabled")

        // Verify CascadeProfiler captured auto-inferred locations, critical path, and valid Perfetto JSON
        assertTrue(report.criticalPathSpanIds.isNotEmpty())
        assertEquals(3, report.totalBatchRounds, "Expected 3 quiescent batch rounds (catalog + shelters + inventory)")
        assertTrue(report.toPerfettoJson().contains("\"Cascade DAG Nodes\""))
    }

    @Test
    fun `enabling vet history and telemetry activates lazy vet batch and tapWithLazy side-channel`() = runBlocking(Dispatchers.Default) {
        val backends = PetShopBackends(catalogSize = 1_000, simulatedRpcDelayMs = 10L)
        val service = PetShopDagService(backends)
        val events = mutableListOf<SseEvent>()

        val report = withTimeout(5_000L) {
            service.streamCatalogSse(
                request = PetCatalogRequest(
                    userId = "adopter-99",
                    currency = "USD",
                    offset = 500,
                    limit = 4,
                    includeVetHistory = true,
                    includeTelemetry = true,
                ),
            ) { events.add(it) }
        }

        val petEvents = events.filter { it.event == "pet" }
        val telemetryEvents = events.filter { it.event == "telemetry" }
        assertEquals(4, petEvents.size)
        assertEquals(4, telemetryEvents.size)
        assertTrue(petEvents.all { it.data.contains("Vaccinated (checkup 2026-11-15)") })
        assertTrue(telemetryEvents.all { it.data.contains("\"region\":\"ap-southeast-2\"") })

        assertEquals(4, backends.catalogFetchCount.get())
        assertEquals(1, backends.catalogBatchRpcCount.get(), "All 4 catalog lookups must coalesce into 1 quiescent batch")
        assertEquals(1, backends.shelterBatchRpcCount.get())
        assertEquals(1, backends.inventoryBatchRpcCount.get())
        assertEquals(1, backends.vetBatchRpcCount.get(), "All 4 vet lookups must coalesce into 1 quiescent batch")
        assertEquals(1, backends.telemetryConfigRpcCount.get(), "tapWithLazy telemetryRegion runs once when tapped")
        assertEquals(4, report.totalBatchRounds, "Expected 4 quiescent batch rounds (catalog + shelters + inventory + vet)")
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
    fun `enabling both includeAudit and includeVetHistory emits audit events and deduplicates loadVetRecord`() = runBlocking(Dispatchers.Default) {
        val backends = PetShopBackends(catalogSize = 1_000, simulatedRpcDelayMs = 10L)
        val service = PetShopDagService(backends)
        val events = mutableListOf<SseEvent>()

        val report = withTimeout(5_000L) {
            service.streamCatalogSse(
                request = PetCatalogRequest(
                    userId = "auditor-1",
                    currency = "AUD",
                    offset = 100,
                    limit = 5,
                    includeVetHistory = true,
                    includeTelemetry = false,
                    includeAudit = true,
                ),
            ) { events.add(it) }
        }

        val petEvents = events.filter { it.event == "pet" }
        val auditEvents = events.filter { it.event == "audit" }
        assertEquals(5, petEvents.size)
        assertEquals(5, auditEvents.size, "Expected 5 separate audit SSE events when includeAudit=true")
        assertTrue(petEvents.all { it.data.contains("Vaccinated (checkup 2026-11-15)") })
        assertTrue(auditEvents.first().data.contains("\"petId\":\"pet-100\""))
        assertTrue(auditEvents.first().data.contains("\"lastCheckupDate\":\"2026-11-15\""))
        assertTrue(auditEvents.last().data.contains("\"petId\":\"pet-104\""))

        // 1. Deduplicates loadVetRecord across vetSummary + vetAuditSummary (5 fetches in 1 batch, NOT 10)
        assertEquals(1, backends.vetBatchRpcCount.get(), "All vet lookups must coalesce into 1 batch RPC")
        assertEquals(5, backends.vetFetchCount.get(), "Auto-memoized cascadeLeaf must deduplicate loadVetRecord to 1 fetch per pet (5, not 10)")
        assertTrue(report.totalMemoHits >= 5, "Expected at least 5 automatic cascadeLeaf memo hits for deduplicated loadVetRecord calls, got ${report.totalMemoHits}")
    }

    @Test
    fun `disabling both includeAudit and includeVetHistory never calls loadVetRecord`() = runBlocking(Dispatchers.Default) {
        val backends = PetShopBackends(catalogSize = 500, simulatedRpcDelayMs = 10L)
        val service = PetShopDagService(backends)
        val events = mutableListOf<SseEvent>()

        withTimeout(5_000L) {
            service.streamCatalogSse(
                request = PetCatalogRequest(
                    userId = "guest-2",
                    currency = "USD",
                    offset = 20,
                    limit = 4,
                    includeVetHistory = false,
                    includeTelemetry = false,
                    includeAudit = false,
                ),
            ) { events.add(it) }
        }

        assertEquals(4, events.count { it.event == "pet" })
        assertEquals(0, events.count { it.event == "audit" })
        assertEquals(0, backends.vetBatchRpcCount.get(), "vetLoader batch must never fire when both flags are false")
        assertEquals(0, backends.vetFetchCount.get(), "loadVetRecord must never be called when both flags are false")
    }

    @Test
    fun `PetShopSseServer serves async Perfetto JSON, lane-packed flow JSON, and interactive HTML DAG`() {
        val backends = PetShopBackends(catalogSize = 100, simulatedRpcDelayMs = 5L)
        val service = PetShopDagService(backends)
        PetShopSseServer(service, port = 0).use { server ->
            server.start()
            val base = "http://127.0.0.1:${server.actualPort}"

            val streamBody = java.net.URI("$base/pets/stream?userId=dylan&currency=AUD&offset=10&limit=3&includeVetHistory=true&includeAudit=true")
                .toURL().readText()
            assertTrue(streamBody.contains("event: pet"))
            assertTrue(streamBody.contains("event: audit"))

            val asyncJson = java.net.URI("$base/pets/profile.json").toURL().readText()
            assertTrue(asyncJson.contains("\"Batch Rounds\""))
            assertTrue(asyncJson.contains("\"ph\":\"b\""))
            assertTrue(!asyncJson.contains("\"ph\":\"s\""), "Async profile must not emit unbound flow events")

            val flowJson = java.net.URI("$base/pets/profile-flow.json").toURL().readText()
            assertTrue(flowJson.contains("\"ph\":\"X\""))
            assertTrue(flowJson.contains("\"ph\":\"s\""))
            assertTrue(flowJson.contains("\"ph\":\"f\""))
            assertTrue(flowJson.contains("Batch Lane 1"))

            val dagHtml = java.net.URI("$base/pets/dag.html").toURL().readText()
            assertTrue(dagHtml.startsWith("<!DOCTYPE html>"))
            assertTrue(dagHtml.contains("Pet Shop Cascade DAG"))
            assertTrue(dagHtml.contains("vetLoader.load"))
            assertTrue(dagHtml.contains("id=\"dag-svg\""))
        }
    }

    @Test
    fun `PetShopSseServer close shuts down its backing ExecutorService`() {
        val backends = PetShopBackends(catalogSize = 10, simulatedRpcDelayMs = 1L)
        val service = PetShopDagService(backends)
        val server = PetShopSseServer(service, port = 0)
        server.start()
        val serverField = PetShopSseServer::class.java.getDeclaredField("server").apply { isAccessible = true }
        val httpServer = serverField.get(server) as com.sun.net.httpserver.HttpServer
        val executor = httpServer.executor as java.util.concurrent.ExecutorService
        assertFalse(executor.isShutdown, "Executor must be running before close()")
        server.close()
        assertTrue(executor.isShutdown, "ExecutorService must be shut down after PetShopSseServer.close()")
    }

    @Test
    fun `large page limit=3000 with vet history and audit completes without node key collisions`() = runBlocking(Dispatchers.Default) {
        val backends = PetShopBackends(catalogSize = 10_000, simulatedRpcDelayMs = 1L)
        val service = PetShopDagService(backends)
        val events = mutableListOf<SseEvent>()

        withTimeout(30_000L) {
            service.streamCatalogSse(
                request = PetCatalogRequest(
                    userId = "dylan",
                    currency = "AUD",
                    offset = 0,
                    limit = 3_000,
                    includeVetHistory = true,
                    includeTelemetry = false,
                    includeAudit = true,
                ),
            ) { events.add(it) }
        }

        val petEvents = events.filter { it.event == "pet" }
        val auditEvents = events.filter { it.event == "audit" }
        assertEquals(3_000, petEvents.size, "Expected all 3,000 pet SSE events")
        assertEquals(3_000, auditEvents.size, "Expected all 3,000 audit SSE events")
        assertTrue(petEvents.first().data.contains("\"petId\":\"pet-0\""))
        assertTrue(petEvents.last().data.contains("\"petId\":\"pet-2999\""))
        assertEquals("profile", events[events.size - 2].event)
        assertEquals("done", events.last().event)
        assertEquals("{\"count\":3000}", events.last().data)
    }
}
