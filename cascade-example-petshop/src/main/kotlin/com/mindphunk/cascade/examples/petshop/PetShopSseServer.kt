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

import com.mindphunk.cascade.runtime.CascadeProfileReport
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * Lightweight zero-dependency HTTP Server-Sent Events (SSE) server demonstrating live
 * streaming hydration over Cascade DAGs plus Perfetto JSON profile inspection.
 *
 * Endpoints:
 * - `GET /pets/stream?userId=u1&currency=AUD&offset=9990&limit=5&includeVetHistory=true&includeTelemetry=true`
 * - `GET /pets/profile.json` (last captured Perfetto/Chrome Trace Event JSON for `ui.perfetto.dev`)
 */
class PetShopSseServer(
    private val service: PetShopDagService,
    port: Int = 8080,
) : AutoCloseable {
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0)
    private val executor: ExecutorService = Executors.newCachedThreadPool()
    private val lastProfile = AtomicReference<CascadeProfileReport?>(null)

    val actualPort: Int
        get() = server.address.port

    init {
        server.executor = executor
        server.createContext("/pets/stream") { exchange ->
            handleStream(exchange)
        }
        server.createContext("/pets/profile.json") { exchange ->
            handleWithErrorLogging(exchange, ::handleProfileAsync)
        }
        server.createContext("/pets/profile-flow.json") { exchange ->
            handleWithErrorLogging(exchange, ::handleProfileFlow)
        }
        server.createContext("/pets/dag.html") { exchange ->
            handleWithErrorLogging(exchange, ::handleDagHtml)
        }
    }

    fun start() {
        server.start()
    }

    override fun close() {
        server.stop(0)
        executor.shutdown()
    }

    private fun handleWithErrorLogging(exchange: HttpExchange, handler: (HttpExchange) -> Unit) {
        try {
            handler(exchange)
        } catch (t: Throwable) {
            System.err.println("[PetShopSseServer] Unhandled error for ${exchange.requestURI}: ${t.message}")
            t.printStackTrace(System.err)
            runCatching {
                val msg = "Internal Server Error: ${t.message ?: t::class.java.simpleName}"
                val bytes = msg.toByteArray(StandardCharsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "text/plain; charset=utf-8")
                exchange.sendResponseHeaders(500, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
        }
    }

    private fun handleStream(exchange: HttpExchange) {
        val params = parseQueryParams(exchange.requestURI.rawQuery)
        val request = PetCatalogRequest(
            userId = params["userId"] ?: "guest",
            currency = params["currency"] ?: "USD",
            offset = params["offset"]?.toIntOrNull() ?: 0,
            limit = params["limit"]?.toIntOrNull() ?: 5,
            includeVetHistory = params["includeVetHistory"]?.toBooleanStrictOrNull() ?: false,
            includeTelemetry = params["includeTelemetry"]?.toBooleanStrictOrNull() ?: false,
            includeAudit = params["includeAudit"]?.toBooleanStrictOrNull() ?: false,
        )

        exchange.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
        exchange.responseHeaders.add("Cache-Control", "no-cache")
        exchange.responseHeaders.add("Connection", "keep-alive")
        exchange.sendResponseHeaders(200, 0)

        exchange.responseBody.use { out ->
            try {
                val report = runBlocking(Dispatchers.Default) {
                    service.streamCatalogSse(request) { sseEvent ->
                        val bytes = sseEvent.toWireFormat().toByteArray(StandardCharsets.UTF_8)
                        kotlinx.coroutines.withContext(Dispatchers.IO) {
                            out.write(bytes)
                            out.flush()
                        }
                    }
                }
                lastProfile.set(report)
            } catch (t: Throwable) {
                System.err.println("[PetShopSseServer] Error streaming ${exchange.requestURI}: ${t.message}")
                t.printStackTrace(System.err)
                runCatching {
                    val errMsg = escapeJsonValue(t.message ?: t::class.java.simpleName)
                    val errEvent = SseEvent(id = "error", event = "error", data = "{\"message\":\"$errMsg\"}")
                    out.write(errEvent.toWireFormat().toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                }
            }
        }
    }

    private fun handleProfileAsync(exchange: HttpExchange) {
        val params = parseQueryParams(exchange.requestURI.rawQuery)
        val verbose = params["verbose"]?.toBooleanStrictOrNull() ?: false
        val json = lastProfile.get()?.toPerfettoJson(includeInternalNodes = verbose) ?: """{"traceEvents":[]}"""
        val bytes = json.toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun handleProfileFlow(exchange: HttpExchange) {
        val params = parseQueryParams(exchange.requestURI.rawQuery)
        val verbose = params["verbose"]?.toBooleanStrictOrNull() ?: false
        val json = lastProfile.get()?.toPerfettoFlowJson(includeInternalNodes = verbose) ?: """{"traceEvents":[]}"""
        val bytes = json.toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun handleDagHtml(exchange: HttpExchange) {
        val params = parseQueryParams(exchange.requestURI.rawQuery)
        val verbose = params["verbose"]?.toBooleanStrictOrNull() ?: false
        val report = lastProfile.get()
        val html = report?.toInteractiveHtml(
            title = "Pet Shop Cascade DAG",
            includeInternalNodesByDefault = verbose,
        ) ?: """<!DOCTYPE html>
<html lang="en"><head><meta charset="utf-8"><title>Pet Shop Cascade DAG</title></head>
<body style="font-family:sans-serif;background:#0f1117;color:#e6ebf5;padding:32px;">
  <h1>No Cascade DAG run captured yet</h1>
  <p>Trigger a stream request first, then reload this page:</p>
  <p><a style="color:#60a5fa;" href="/pets/stream?userId=dylan&currency=AUD&offset=9990&limit=5&includeVetHistory=true&includeAudit=true&includeTelemetry=true">/pets/stream?userId=dylan&amp;currency=AUD&amp;offset=9990&amp;limit=5&amp;includeVetHistory=true&amp;includeAudit=true&amp;includeTelemetry=true</a></p>
</body></html>"""
        val bytes = html.toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun parseQueryParams(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        return rawQuery.split('&').mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) {
                null
            } else {
                val key = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8)
                val value = URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8)
                key to value
            }
        }.toMap()
    }
}

fun main() {
    val backends = PetShopBackends()
    val service = PetShopDagService(backends)
    val server = PetShopSseServer(service, port = 8080)
    server.start()
    println("Cascade Pet Shop SSE server listening on http://127.0.0.1:${server.actualPort}")
    println("Try: curl -N 'http://127.0.0.1:${server.actualPort}/pets/stream?userId=dylan&currency=AUD&offset=9990&limit=5&includeVetHistory=true&includeTelemetry=true'")
    println("Perfetto async trace: http://127.0.0.1:${server.actualPort}/pets/profile.json")
    println("Perfetto flow trace:  http://127.0.0.1:${server.actualPort}/pets/profile-flow.json")
    println("Interactive DAG HTML: http://127.0.0.1:${server.actualPort}/pets/dag.html")
}
