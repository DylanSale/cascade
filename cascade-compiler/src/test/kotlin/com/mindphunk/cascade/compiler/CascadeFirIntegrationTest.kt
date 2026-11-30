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

package com.mindphunk.cascade.compiler

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CascadeFirIntegrationTest {

    @Test
    fun `calling @Cascade function outside cascade context fails compilation`() {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.fir

            import com.mindphunk.cascade.runtime.Cascade

            @Cascade
            suspend fun computeValue(): Int = 42

            fun regularCaller(): Int {
                return computeValue()
            }
            """.trimIndent(),
        )

        assertFalse(result.isSuccess, "Expected compilation failure when calling @Cascade outside context")
        assertTrue(
            result.errors.any { it.message.contains("@Cascade functions can only be invoked") },
            "Expected CASCADE_CALL_OUTSIDE_CONTEXT error, got: ${result.errors}",
        )
    }

    @Test
    fun `calling @Cascade function from another @Cascade function compiles cleanly`() {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.fir

            import com.mindphunk.cascade.runtime.Cascade

            @Cascade
            suspend fun leafValue(): Int = 42

            @Cascade
            suspend fun parentValue(): Int = leafValue() + 1
            """.trimIndent(),
        )

        assertTrue(result.isSuccess, "Expected compilation success, got errors: ${result.errors}")
    }

    @Test
    fun `calling @Cascade function inside cascade block compiles cleanly`() {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.fir

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.cascade

            @Cascade
            suspend fun leafValue(): Int = 42

            suspend fun entryPoint(): Int = cascade {
                leafValue()
            }
            """.trimIndent(),
        )

        assertTrue(result.isSuccess, "Expected compilation success inside cascade { ... }, got errors: ${result.errors}")
    }

    @Test
    fun `catching Exception inside @Cascade fails compilation`() {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.fir

            import com.mindphunk.cascade.runtime.Cascade

            @Cascade
            suspend fun unsafeCatch(): Int {
                return try {
                    10
                } catch (e: Exception) {
                    0
                }
            }
            """.trimIndent(),
        )

        assertFalse(result.isSuccess, "Expected compilation failure when catching Exception inside @Cascade")
        assertTrue(
            result.errors.any { it.message.contains("swallow coroutine cancellation") },
            "Expected CANCELLATION_SWALLOWED_IN_CASCADE error, got: ${result.errors}",
        )
    }

    @Test
    fun `using raw withTimeout inside @Cascade fails compilation`() {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.fir

            import com.mindphunk.cascade.runtime.Cascade
            import kotlinx.coroutines.withTimeout

            @Cascade
            suspend fun unsafeTimeout(): Int = withTimeout(100) {
                42
            }
            """.trimIndent(),
        )

        assertFalse(result.isSuccess, "Expected compilation failure when using raw withTimeout inside @Cascade")
        assertTrue(
            result.errors.any { it.message.contains("withTimeoutOrNull") },
            "Expected RAW_WITH_TIMEOUT_IN_CASCADE error, got: ${result.errors}",
        )
    }

    @Test
    fun `using Flow toList inside @Cascade fails compilation`() {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.fir

            import com.mindphunk.cascade.runtime.Cascade
            import kotlinx.coroutines.flow.Flow
            import kotlinx.coroutines.flow.toList

            @Cascade
            suspend fun unsafeToList(flow: Flow<Int>): List<Int> = flow.toList()
            """.trimIndent(),
        )

        assertFalse(result.isSuccess, "Expected compilation failure when using Flow.toList() inside @Cascade")
        assertTrue(
            result.errors.any { it.message.contains("collectToList") },
            "Expected BLOCKING_TO_LIST_IN_CASCADE error, got: ${result.errors}",
        )
    }

    @Test
    fun `calling @Cascade function from regular suspend fun outside cascade fails compilation`() {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.fir

            import com.mindphunk.cascade.runtime.Cascade

            @Cascade
            suspend fun computeAsync(): Int = 42

            suspend fun regularSuspendCaller(): Int {
                return computeAsync()
            }
            """.trimIndent(),
        )

        assertFalse(result.isSuccess, "Expected compilation failure when calling @Cascade from regular suspend fun")
        assertTrue(
            result.errors.any { it.message.contains("@Cascade functions can only be invoked") },
            "Expected CASCADE_CALL_OUTSIDE_CONTEXT error, got: ${result.errors}",
        )
    }

    @Test
    fun `calling @Cascade function inside regular lambda outside cascade fails compilation`() {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.fir

            import com.mindphunk.cascade.runtime.Cascade

            @Cascade
            suspend fun transform(x: Int): Int = x * 2

            fun regularLambdaCaller(): List<Int> {
                return listOf(1, 2, 3).map { transform(it) }
            }
            """.trimIndent(),
        )

        assertFalse(result.isSuccess, "Expected compilation failure when calling @Cascade inside regular lambda")
        assertTrue(
            result.errors.any { it.message.contains("@Cascade functions can only be invoked") },
            "Expected CASCADE_CALL_OUTSIDE_CONTEXT error, got: ${result.errors}",
        )
    }

    @Test
    fun `calling @InternalCascadeApi plumbing from user code fails compilation without opt-in`() {
        val source = """
            package test.api

            import com.mindphunk.cascade.runtime.GatedEvictingLog
            import com.mindphunk.cascade.runtime.GraphContext
            import com.mindphunk.cascade.runtime.LazyValue

            fun leakInternal(ctx: GraphContext, node: LazyValue<Int>) {
                node.prefetch(ctx)
                val log = GatedEvictingLog<Int>()
                println(log)
            }
        """.trimIndent()

        val result = CascadeCompilerTestHarness.compile(source, "InternalApiLeak.kt", optInInternalApi = false)
        assertFalse(result.isSuccess, "Expected compilation error when calling @InternalCascadeApi without opt-in")
        assertTrue(
            result.errors.any { it.message.contains("internal Cascade compiler/runtime API") },
            "Expected InternalCascadeApi opt-in error, got: ${result.errors}",
        )
    }
}
