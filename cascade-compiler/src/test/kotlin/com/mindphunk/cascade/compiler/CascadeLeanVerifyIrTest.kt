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

import com.mindphunk.cascade.compiler.ir.CascadeIrVerifier
import com.mindphunk.cascade.compiler.ir.LeanBExpr
import com.mindphunk.cascade.compiler.ir.LeanGateProtocol
import com.mindphunk.cascade.compiler.ir.LeanPrefetch
import com.mindphunk.cascade.compiler.ir.LeanProg
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class CascadeLeanVerifyIrTest {

    private val leanBinary: String
        get() = System.getProperty("cascade.lean.binary") ?: "lean"

    private val leanProofDir: String
        get() = System.getProperty("cascade.lean.proof.dir")
            ?: File("../cascade-proof").canonicalPath

    @Test
    fun `Lean 4 CascadeProof theory compiles cleanly with zero sorrys`() {
        val proofFile = File(leanProofDir, "CascadeProof.lean")
        assertTrue(proofFile.exists(), "Expected ${proofFile.absolutePath} to exist")

        val sourceWithoutComments = proofFile.readText()
            .replace(Regex("/-[\\s\\S]*?-/"), "")
            .replace(Regex("--.*"), "")
        assertFalse(
            Regex("\\bsorry\\b").containsMatchIn(sourceWithoutComments),
            "CascadeProof.lean must contain zero 'sorry' placeholders in proof code",
        )

        val pb = ProcessBuilder(leanBinary, proofFile.absolutePath)
        pb.redirectErrorStream(true)
        val proc = pb.start()
        val output = proc.inputStream.bufferedReader().readText()
        val exitCode = proc.waitFor()
        assertEquals(0, exitCode, "Lean 4 failed to check CascadeProof.lean:\n$output")
        assertFalse(
            output.contains("uses 'sorry'"),
            "Lean 4 reported a sorry warning:\n$output",
        )
    }

    @Test
    fun `verifyIr proves Tier-1 parallel demand hoisting via Lean 4 cascade_verify`() {
        val source = """
            package test.verify

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.LazyValue

            object Tier1Verified {
                @Cascade
                suspend fun combine(a: LazyValue<Int>, b: LazyValue<Int>, c: LazyValue<Int>): Int {
                    val x = a.await()
                    val y = b.await()
                    val z = c.await()
                    return x + y + z
                }
            }
        """.trimIndent()

        val result = CascadeCompilerTestHarness.compile(
            sourceCode = source,
            fileName = "Tier1Verified.kt",
            verifyIr = true,
            optInInternalApi = false,
        )
        assertTrue(result.isSuccess, "Expected verifyIr=true to succeed, got errors: ${result.errors}")
    }

    @Test
    fun `verifyIr proves Tier-2 conditional hoisting with else branch via Lean 4 cascade_verify`() {
        val source = """
            package test.verify

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.LazyValue

            object Tier2Verified {
                @Cascade
                suspend fun choose(
                    flag: Boolean,
                    secondary: Boolean,
                    a: LazyValue<Int>,
                    b: LazyValue<Int>,
                    c: LazyValue<Int>
                ): Int {
                    return if (flag) {
                        if (secondary) a.await() else b.await()
                    } else {
                        c.await()
                    }
                }
            }
        """.trimIndent()

        val result = CascadeCompilerTestHarness.compile(
            sourceCode = source,
            fileName = "Tier2Verified.kt",
            verifyIr = true,
            optInInternalApi = false,
        )
        assertTrue(result.isSuccess, "Expected verifyIr=true to succeed on Tier-2 nested if/else, got errors: ${result.errors}")
    }

    @Test
    fun `verifyIr proves Tier-3 ValueGate latch lowering via Lean 4 cascade_verify`() {
        val source = """
            package test.verify

            import com.mindphunk.cascade.runtime.Cascade
            import com.mindphunk.cascade.runtime.LazyValue

            object Tier3Verified {
                @Cascade
                suspend fun gated(
                    x: LazyValue<Int>,
                    y: LazyValue<Int>,
                    z: LazyValue<Int>
                ): Int {
                    val v = x.await()
                    return if (v > 0) {
                        y.await()
                    } else {
                        z.await()
                    }
                }
            }
        """.trimIndent()

        val result = CascadeCompilerTestHarness.compile(
            sourceCode = source,
            fileName = "Tier3Verified.kt",
            verifyIr = true,
            optInInternalApi = false,
        )
        assertTrue(result.isSuccess, "Expected verifyIr=true to succeed on Tier-3 latch lowering, got errors: ${result.errors}")
    }

    @Test
    fun `verifyIr rejects unsound speculative prefetch of untaken branch`() {
        val verifier = CascadeIrVerifier(leanBinary, leanProofDir)
        // Original program only awaits node 1 if var 0 is true,
        // but buggy lowering unconditionally prefetches node 1 in Phase 1!
        val beforeProg = LeanProg.Ite(
            cond = LeanBExpr.Var(0),
            t = LeanProg.AwaitNode(1),
            f = LeanProg.Noop,
        )
        val buggyCertificate = verifier.emitCertificate(
            fnName = "buggySpeculativePrefetch",
            numVars = 1,
            beforeProg = beforeProg,
            phase1 = listOf(LeanPrefetch.Uncond(1)),
            afterProg = beforeProg,
            latchGuards = emptyList(),
        )

        val ex = assertThrows(IllegalStateException::class.java) {
            verifier.runLeanCheck("buggySpeculativePrefetch", buggyCertificate)
        }
        assertTrue(
            ex.message?.contains("Lean 4 verifyIr failed") == true,
            "Expected Lean 4 rejection message, got: ${ex.message}",
        )
    }

    @Test
    fun `verifyIr rejects non-monotonic negated latch guard`() {
        val verifier = CascadeIrVerifier(leanBinary, leanProofDir)
        val prog = LeanProg.AwaitNode(0)
        // A negated boolean latch (!v0) is non-monotonic (can flip from true to false) and must be rejected!
        val buggyCertificate = verifier.emitCertificate(
            fnName = "buggyNonMonotonicLatch",
            numVars = 1,
            beforeProg = prog,
            phase1 = emptyList(),
            afterProg = prog,
            latchGuards = listOf(LeanBExpr.Not(LeanBExpr.Var(0))),
        )

        val ex = assertThrows(IllegalStateException::class.java) {
            verifier.runLeanCheck("buggyNonMonotonicLatch", buggyCertificate)
        }
        assertTrue(
            ex.message?.contains("Lean 4 verifyIr failed") == true,
            "Expected Lean 4 rejection message, got: ${ex.message}",
        )
    }

    @Test
    fun `verifyIr rejects leaked ValueGate missing releaseUnused path`() {
        val verifier = CascadeIrVerifier(leanBinary, leanProofDir)
        val prog = LeanProg.AwaitNode(0)
        val buggyCertificate = verifier.emitCertificate(
            fnName = "buggyLeakedGate",
            numVars = 1,
            beforeProg = prog,
            phase1 = emptyList(),
            afterProg = prog,
            latchGuards = emptyList(),
            gateObligations = listOf(
                LeanGateProtocol(gateId = 0, openedOnBranch = true, releasedInFinally = false),
            ),
        )

        val ex = assertThrows(IllegalStateException::class.java) {
            verifier.runLeanCheck("buggyLeakedGate", buggyCertificate)
        }
        assertTrue(
            ex.message?.contains("Lean 4 verifyIr failed") == true,
            "Expected Lean 4 rejection for leaked ValueGate, got: ${ex.message}",
        )
    }

    @Test
    fun `verifyIr rejects hoisting past early return`() {
        val verifier = CascadeIrVerifier(leanBinary, leanProofDir)
        // Original: if (v0) earlyReturn else noop; awaitNode 1
        // Buggy lowering hoists `uncond 1` before the early return!
        val beforeProg = LeanProg.Seq(
            LeanProg.Ite(LeanBExpr.Var(0), LeanProg.EarlyReturn, LeanProg.Noop),
            LeanProg.AwaitNode(1),
        )
        val buggyCertificate = verifier.emitCertificate(
            fnName = "buggyEarlyReturnHoist",
            numVars = 1,
            beforeProg = beforeProg,
            phase1 = listOf(LeanPrefetch.Uncond(1)),
            afterProg = beforeProg,
            latchGuards = emptyList(),
        )
        val ex = assertThrows(IllegalStateException::class.java) {
            verifier.runLeanCheck("buggyEarlyReturnHoist", buggyCertificate)
        }
        assertTrue(ex.message?.contains("Lean 4 verifyIr failed") == true)
    }

    @Test
    fun `verifyIr rejects Phase-1 read racing with Phase-2 mutable var write`() {
        val verifier = CascadeIrVerifier(leanBinary, leanProofDir)
        val prog = LeanProg.AwaitNode(0)
        val buggyCertificate = verifier.emitCertificate(
            fnName = "buggyVarDataRace",
            numVars = 1,
            beforeProg = prog,
            phase1 = emptyList(),
            afterProg = prog,
            latchGuards = emptyList(),
            phase1ReadVars = listOf(0),
            phase2MutatedVars = listOf(0),
        )
        val ex = assertThrows(IllegalStateException::class.java) {
            verifier.runLeanCheck("buggyVarDataRace", buggyCertificate)
        }
        assertTrue(ex.message?.contains("Lean 4 verifyIr failed") == true)
    }
}
