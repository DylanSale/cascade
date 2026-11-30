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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CascadeLeanVerifyIrTest {

    @Test
    fun `verifyIr=true invokes Lean 4 cascade_verify to machine-check pure non-suspending @Cascade lowering`() = runBlocking(Dispatchers.Default) {
        val result = CascadeCompilerTestHarness.compile(
            sourceCode = """
                package test.lean

                import com.mindphunk.cascade.runtime.Cascade
                import com.mindphunk.cascade.runtime.cascade
                import com.mindphunk.cascade.runtime.cascadeLeaf

                class LeanVerifiedDag {
                    private fun loadA(): Int = cascadeLeaf { 20 }
                    private fun loadB(): Int = cascadeLeaf { 22 }

                    @Cascade
                    fun sumPair(): Int {
                        val p = loadA() to loadB()
                        return p.first + p.second
                    }

                    suspend fun execute(): Int = cascade { sumPair() }
                }
            """.trimIndent(),
            fileName = "LeanVerifiedDag.kt",
            verifyIr = true,
        )

        assertTrue(result.isSuccess, "Lean 4 verifyIr compilation failed: ${result.errors}")
        val clazz = result.loadClass("test.lean.LeanVerifiedDag")
        val instance = clazz.getDeclaredConstructor().newInstance()
        val executeMethod = clazz.getMethod("execute", kotlin.coroutines.Continuation::class.java)
        val answer = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Int> { cont ->
            executeMethod.invoke(instance, cont)
        }
        assertEquals(42, answer)
    }
}
