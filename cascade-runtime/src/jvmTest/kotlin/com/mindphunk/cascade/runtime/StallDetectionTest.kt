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

package com.mindphunk.cascade.runtime

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class StallDetectionTest {

    @Test
    fun `stall detector fires callback with CascadeStackTrace when a node exceeds threshold`() = runTest {
        val stalls = CopyOnWriteArrayList<CascadeStackTrace>()

        val result = cascadeWithContext(
            stallThresholdMs = 50L,
            onStall = { trace, _ -> stalls.add(trace) },
        ) { context ->
            val slowNode = context.node(key = 300, location = "SlowRpc.kt:77") {
                delay(120)
                "done"
            }
            context.sealBlueprints()
            slowNode.await()
        }

        assertEquals("done", result)
        assertEquals(1, stalls.size, "Expected exactly 1 stall report for 120ms node with 50ms threshold")
        assertTrue(
            stalls[0].format().contains("SlowRpc.kt:77"),
            "Stall trace should include SlowRpc.kt:77, got: ${stalls[0].format()}",
        )
    }

    @Test
    fun `stall detector does not fire when node finishes within threshold`() = runTest {
        val stalls = CopyOnWriteArrayList<CascadeStackTrace>()

        val result = cascadeWithContext(
            stallThresholdMs = 200L,
            onStall = { trace, _ -> stalls.add(trace) },
        ) { context ->
            val fastNode = context.node(key = 301, location = "FastRpc.kt:12") {
                delay(20)
                "fast"
            }
            context.sealBlueprints()
            fastNode.await()
        }

        assertEquals("fast", result)
        assertTrue(stalls.isEmpty(), "Fast node must not trigger stall detector")
    }
}
