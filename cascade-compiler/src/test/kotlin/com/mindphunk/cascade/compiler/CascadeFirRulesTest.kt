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

/**
 * Comprehensive FIR & IR safety rule tests for pure non-suspending `@Cascade` DAGs.
 */
class CascadeFirRulesTest {

    @Test
    fun `FIR rejects suspend @Cascade functions`() {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.fir

            import com.mindphunk.cascade.runtime.Cascade

            class BadSuspendCascade {
                @Cascade
                suspend fun illegalSuspend(): Int = 42
            }
            """.trimIndent(),
            fileName = "BadSuspendCascade.kt",
        )
        assertFalse(result.isSuccess, "suspend @Cascade must be rejected by FIR")
        assertTrue(
            result.errors.any { it.message.contains("cannot be 'suspend'") },
            "Expected CASCADE_CANNOT_BE_SUSPEND, got: ${result.errors}",
        )
    }

    @Test
    fun `FIR rejects calling @Cascade or implicit cascadeLeaf outside Cascade context`() {
        val result = CascadeCompilerTestHarness.compile(
            """
            package test.fir

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.cascadeLeaf

            class OutsideCaller {
                private fun loadSecret(): String = cascadeLeaf { "secret" }

                @Cascade
                fun compute(): String = loadSecret()

                fun badEntry(): String = compute()
            }
            """.trimIndent(),
            fileName = "OutsideCaller.kt",
        )
        assertFalse(result.isSuccess)
        assertTrue(
            result.errors.any { it.message.contains("can only be invoked from another @Cascade") },
            "Expected CASCADE_CALL_OUTSIDE_CONTEXT, got: ${result.errors}",
        )
    }

    @Test
    fun `FIR rejects direct and mutually recursive @Cascade functions and callable references`() {
        val directRec = CascadeCompilerTestHarness.compile(
            """
            package test.fir

            import com.mindphunk.cascade.runtime.Cascade

            class DirectRec {
                @Cascade
                fun loop(n: Int): Int = if (n <= 0) 0 else loop(n - 1)
            }
            """.trimIndent(),
            fileName = "DirectRec.kt",
        )
        assertFalse(directRec.isSuccess)
        assertTrue(directRec.errors.any { it.message.contains("Recursive or mutually recursive") })

        val mutualRec = CascadeCompilerTestHarness.compile(
            """
            package test.fir

            import com.mindphunk.cascade.runtime.Cascade

            class MutualRec {
                @Cascade
                fun ping(n: Int): Int = if (n <= 0) 0 else pong(n - 1)

                @Cascade
                fun pong(n: Int): Int = ping(n - 1)
            }
            """.trimIndent(),
            fileName = "MutualRec.kt",
        )
        assertFalse(mutualRec.isSuccess)
        assertTrue(mutualRec.errors.any { it.message.contains("Recursive or mutually recursive") })

        val callableRef = CascadeCompilerTestHarness.compile(
            """
            package test.fir

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.cascadeLeaf

            class BadRef {
                @Cascade
                fun load(id: String): String = cascadeLeaf { id }

                fun getRef() = ::load
            }
            """.trimIndent(),
            fileName = "BadRef.kt",
        )
        assertFalse(callableRef.isSuccess)
        assertTrue(callableRef.errors.any { it.message.contains("Callable references") })
    }

    @Test
    fun `FIR preserves structured-concurrency safety lints inside cascadeLeaf lambdas`() {
        val swallowCancel = CascadeCompilerTestHarness.compile(
            """
            package test.fir

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.cascadeLeaf

            class BadCatchLeaf {
                @Cascade
                fun loadSafe(): String = cascadeLeaf {
                    try {
                        "ok"
                    } catch (e: Exception) {
                        "swallowed"
                    }
                }
            }
            """.trimIndent(),
            fileName = "BadCatchLeaf.kt",
        )
        assertFalse(swallowCancel.isSuccess)
        assertTrue(swallowCancel.errors.any { it.message.contains("CancellationException") })

        val rawTimeout = CascadeCompilerTestHarness.compile(
            """
            package test.fir

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.cascadeLeaf
            import kotlinx.coroutines.withTimeout

            class BadTimeoutLeaf {
                @Cascade
                fun loadTimed(): String = cascadeLeaf {
                    withTimeout(100L) { "ok" }
                }
            }
            """.trimIndent(),
            fileName = "BadTimeoutLeaf.kt",
        )
        assertFalse(rawTimeout.isSuccess)
        assertTrue(rawTimeout.errors.any { it.message.contains("withTimeoutOrNull") })
    }
}
