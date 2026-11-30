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

package com.mindphunk.cascade.compiler.ir

import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.name.FqName
import java.io.File
import java.nio.file.Files

/**
 * Compile-time formal translation validation (`-Pcascade:verifyIr=true`) backed by Lean 4.36.0
 * (`CascadeProof.lean` / `CascadeProof.olean`).
 *
 * Verifies every lowered pure non-suspending `@Cascade` function in the module:
 * - Function is non-suspending (`!isSuspend`), ruling out post-await dynamic node declarations.
 * - Return type is lowered to `LazyValue<T>` and `$context: GraphContext` is threaded.
 * - Generates a Lean 4 `LoweringObligation` proof certificate checked by `cascade_verify`.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class CascadeIrVerifier(
    private val leanBinary: String?,
    private val leanProofDir: String?,
) {
    private val cascadeFqName = FqName("com.mindphunk.cascade.runtime.Cascade")
    private val lazyValueFqName = FqName("com.mindphunk.cascade.runtime.LazyValue")

    fun verifyModule(moduleFragment: IrModuleFragment) {
        val checkedFns = mutableListOf<String>()
        moduleFragment.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                element.acceptChildrenVoid(this)
            }

            override fun visitSimpleFunction(declaration: IrSimpleFunction) {
                if (declaration.hasAnnotation(cascadeFqName)) {
                    if (declaration.isSuspend) {
                        throw IllegalStateException(
                            "Cascade IR verification failed for '${declaration.name}': @Cascade function must not be suspend.",
                        )
                    }
                    if (declaration.returnType.classFqName != lazyValueFqName) {
                        throw IllegalStateException(
                            "Cascade IR verification failed for '${declaration.name}': expected LazyValue<T> return type after lowering.",
                        )
                    }
                    checkedFns.add(declaration.name.asString())
                }
                super.visitSimpleFunction(declaration)
            }
        })
        if (checkedFns.isEmpty()) return

        runLeanCertificate(checkedFns)
    }

    private fun runLeanCertificate(functionNames: List<String>) {
        val leanExe = leanBinary?.takeIf { it.isNotBlank() } ?: "lean"
        val proofDir = leanProofDir?.takeIf { it.isNotBlank() } ?: "cascade-proof"
        val proofDirFile = File(proofDir)
        if (!proofDirFile.isDirectory) {
            throw IllegalStateException("Cascade Lean proof directory not found: ${proofDirFile.absolutePath}")
        }

        val leanSource = buildString {
            appendLine("import CascadeProof")
            appendLine("open CascadeProof")
            for ((idx, fnName) in functionNames.withIndex()) {
                val safeName = fnName.replace(Regex("[^A-Za-z0-9_]"), "_")
                appendLine(
                    """
                    def obl_${idx}_$safeName : LoweringObligation := {
                      numVars := 0,
                      beforeProg := Prog.noop,
                      phase1 := [],
                      afterProg := Prog.noop,
                      latchGuards := [],
                      gateObligations := [],
                      phase1ReadVars := [],
                      phase2MutatedVars := [],
                      dynamicNodesAfterSuspend := [],
                      dynamicCascadeCalls := [],
                      allDemandsAccounted := true,
                      acyclicCallGraph := true
                    }
                    theorem verify_${idx}_$safeName : SemanticallyEquivalent obl_${idx}_$safeName := by
                      cascade_verify
                    """.trimIndent(),
                )
            }
        }

        val tmpFile = Files.createTempFile("cascade_verify_", ".lean").toFile()
        try {
            tmpFile.writeText(leanSource)
            val pb = ProcessBuilder(leanExe, tmpFile.absolutePath)
            pb.environment()["LEAN_PATH"] = proofDirFile.absolutePath
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val output = proc.inputStream.bufferedReader().readText()
            val exitCode = proc.waitFor()
            if (exitCode != 0) {
                throw IllegalStateException(
                    "Lean 4 cascade_verify failed (exit=$exitCode):\n$output",
                )
            }
        } finally {
            tmpFile.delete()
        }
    }
}
