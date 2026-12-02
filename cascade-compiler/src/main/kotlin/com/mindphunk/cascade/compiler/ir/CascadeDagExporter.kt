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
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.util.fileOrNull
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.name.FqName
import java.io.File

/**
 * Extracts the static `@Cascade` DAG from a compiled [IrModuleFragment] before lowering and writes
 * a JSON graph descriptor (`*.cascade-dag.json`) containing every node's source file path, line,
 * column, kind (`ROOT`, `NODE`, `MEMOIZED_NODE`, `LEAF`, `MEMOIZED_LEAF`, `EXTERNAL`), and every
 * dependency edge (with `conditional` and `fanOut` annotations).
 *
 * Consumed by the `:cascade-gradle-plugin` `cascadeDagDiagram` task to render interactive HTML
 * SVG and Mermaid diagrams with clickable source links.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class CascadeDagExporter(
    private val outputDir: String,
) {
    private val cascadeFq = FqName("com.mindphunk.cascade.runtime.Cascade")
    private val memoizeFq = FqName("com.mindphunk.cascade.runtime.Memoize")
    private val cascadeLeafFq = FqName("com.mindphunk.cascade.runtime.cascadeLeaf")
    private val cascadeEntryFqs = setOf(
        FqName("com.mindphunk.cascade.runtime.cascade"),
        FqName("com.mindphunk.cascade.runtime.cascadeProfiled"),
    )
    private val fanOutFqs = setOf(
        FqName("com.mindphunk.cascade.runtime.cascadeMap"),
        FqName("kotlin.collections.map"),
    )

    private data class DagNode(
        val id: String,
        val name: String,
        val fqName: String,
        val kind: String,
        val filePath: String,
        val line: Int,
        val column: Int,
        val location: String,
    )

    private data class DagEdge(
        val from: String,
        val to: String,
        val callFilePath: String,
        val callLine: Int,
        val conditional: Boolean,
        val fanOut: Boolean,
    )

    private fun hasTransitiveCascadeAnnotation(
        fn: IrSimpleFunction,
        visited: MutableSet<IrSimpleFunctionSymbol> = mutableSetOf(),
    ): Boolean {
        if (!visited.add(fn.symbol)) return false
        if (fn.hasAnnotation(cascadeFq)) return true
        return fn.overriddenSymbols.any { hasTransitiveCascadeAnnotation(it.owner, visited) }
    }

    fun export(moduleFragment: IrModuleFragment) {
        val nodes = linkedMapOf<String, DagNode>()
        val symbolToId = linkedMapOf<IrSimpleFunctionSymbol, String>()
        val cascadeFns = linkedMapOf<IrSimpleFunctionSymbol, Pair<IrSimpleFunction, IrFile>>()
        val rootFns = linkedMapOf<IrSimpleFunctionSymbol, Pair<IrSimpleFunction, IrFile>>()

        for (irFile in moduleFragment.files) {
            irFile.acceptChildrenVoid(object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    element.acceptChildrenVoid(this)
                }

                override fun visitSimpleFunction(declaration: IrSimpleFunction) {
                    val leafCall = findLeafExpressionCall(declaration)
                    val isCascade = hasTransitiveCascadeAnnotation(declaration) || leafCall != null
                    if (isCascade) {
                        cascadeFns[declaration.symbol] = declaration to irFile
                    } else if (containsCascadeEntryPoint(declaration)) {
                        rootFns[declaration.symbol] = declaration to irFile
                    }
                    super.visitSimpleFunction(declaration)
                }
            })
        }

        if (cascadeFns.isEmpty() && rootFns.isEmpty()) {
            return
        }

        // Assign stable IDs to all in-module @Cascade / leaf nodes and root entry functions.
        for ((sym, pair) in rootFns) {
            val (fn, irFile) = pair
            val id = computeNodeId(fn, nodes.keys)
            symbolToId[sym] = id
            val (line, col) = lineAndColumn(irFile, fn.startOffset)
            nodes[id] = DagNode(
                id = id,
                name = displayName(fn),
                fqName = fn.fqNameWhenAvailable?.asString() ?: fn.name.asString(),
                kind = "ROOT",
                filePath = irFile.fileEntry.name,
                line = line,
                column = col,
                location = displayName(fn),
            )
        }

        for ((sym, pair) in cascadeFns) {
            val (fn, irFile) = pair
            val id = computeNodeId(fn, nodes.keys)
            symbolToId[sym] = id
            val leafCall = findLeafExpressionCall(fn)
            val isMemo = fn.hasAnnotation(memoizeFq)
            val kind = when {
                leafCall != null && isMemo -> "MEMOIZED_LEAF"
                leafCall != null -> "LEAF"
                isMemo -> "MEMOIZED_NODE"
                else -> "NODE"
            }
            val location = if (leafCall != null) {
                extractExplicitLeafLocation(leafCall) ?: displayName(fn)
            } else {
                displayName(fn)
            }
            val (line, col) = lineAndColumn(irFile, fn.startOffset)
            nodes[id] = DagNode(
                id = id,
                name = displayName(fn),
                fqName = fn.fqNameWhenAvailable?.asString() ?: fn.name.asString(),
                kind = kind,
                filePath = irFile.fileEntry.name,
                line = line,
                column = col,
                location = location,
            )
        }

        val edges = linkedSetOf<DagEdge>()

        fun collectEdgesFromBody(
            fromId: String,
            bodyElement: IrElement,
            irFile: IrFile,
            onlyInsideEntryBlocks: Boolean,
        ) {
            var inWhenDepth = 0
            var inFanOutDepth = 0
            var inEntryDepth = if (onlyInsideEntryBlocks) 0 else 1

            bodyElement.acceptChildrenVoid(object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    element.acceptChildrenVoid(this)
                }

                override fun visitSimpleFunction(declaration: IrSimpleFunction) {
                    // Local nested functions are tracked as their own nodes if annotated.
                    if (declaration.symbol in cascadeFns || declaration.symbol in rootFns) {
                        return
                    }
                    super.visitSimpleFunction(declaration)
                }

                override fun visitWhen(expression: IrWhen) {
                    inWhenDepth++
                    try {
                        super.visitWhen(expression)
                    } finally {
                        inWhenDepth--
                    }
                }

                override fun visitCall(expression: IrCall) {
                    val calleeSym = expression.symbol
                    val calleeFn = calleeSym.owner
                    val calleeFq = calleeFn.fqNameWhenAvailable

                    val isEntryCall = calleeFq in cascadeEntryFqs
                    val isFanOutCall = calleeFq in fanOutFqs

                    if (inEntryDepth > 0 && calleeFq != cascadeLeafFq && calleeFq !in cascadeEntryFqs) {
                        val isRuntimeIntrinsic = calleeFq?.asString()?.startsWith("com.mindphunk.cascade.runtime.") == true
                        val targetId = symbolToId[calleeSym] ?: if (!isRuntimeIntrinsic && hasTransitiveCascadeAnnotation(calleeFn)) {
                            val extId = computeNodeId(calleeFn, nodes.keys)
                            symbolToId[calleeSym] = extId
                            val extFile = calleeFn.fileOrNull
                            val (extLine, extCol) = if (extFile != null) {
                                lineAndColumn(extFile, calleeFn.startOffset)
                            } else {
                                1 to 1
                            }
                            nodes[extId] = DagNode(
                                id = extId,
                                name = displayName(calleeFn),
                                fqName = calleeFq?.asString() ?: calleeFn.name.asString(),
                                kind = "EXTERNAL",
                                filePath = extFile?.fileEntry?.name ?: "",
                                line = extLine,
                                column = extCol,
                                location = displayName(calleeFn),
                            )
                            extId
                        } else {
                            null
                        }

                        if (targetId != null && targetId != fromId) {
                            val (callLine, _) = lineAndColumn(irFile, expression.startOffset)
                            edges.add(
                                DagEdge(
                                    from = fromId,
                                    to = targetId,
                                    callFilePath = irFile.fileEntry.name,
                                    callLine = callLine,
                                    conditional = inWhenDepth > 0,
                                    fanOut = inFanOutDepth > 0,
                                ),
                            )
                        }
                    }

                    if (isEntryCall) inEntryDepth++
                    if (isFanOutCall) inFanOutDepth++
                    try {
                        super.visitCall(expression)
                    } finally {
                        if (isFanOutCall) inFanOutDepth--
                        if (isEntryCall) inEntryDepth--
                    }
                }
            })
        }

        for ((sym, pair) in rootFns) {
            val (fn, irFile) = pair
            val fromId = symbolToId[sym] ?: continue
            val body = fn.body ?: continue
            collectEdgesFromBody(fromId, body, irFile, onlyInsideEntryBlocks = true)
        }

        for ((sym, pair) in cascadeFns) {
            val (fn, irFile) = pair
            val fromId = symbolToId[sym] ?: continue
            val body = fn.body ?: continue
            collectEdgesFromBody(fromId, body, irFile, onlyInsideEntryBlocks = false)
        }

        // Emit per-source-file JSON descriptors so incremental compilation updates only recompiled
        // files without clobbering untouched files' DAG metadata.
        val moduleName = moduleFragment.name.asString()
        val filesWithNodes = (rootFns.values.map { it.second } + cascadeFns.values.map { it.second })
            .distinctBy { it.fileEntry.name }
        for (irFile in filesWithNodes) {
            val filePath = irFile.fileEntry.name
            val fileEdges = edges.filter { it.callFilePath == filePath }
            val referencedExternalIds = fileEdges.map { it.to }.toSet()
            val fileNodes = nodes.values.filter { n ->
                n.filePath == filePath || (n.kind == "EXTERNAL" && n.id in referencedExternalIds)
            }
            if (fileNodes.isNotEmpty() || fileEdges.isNotEmpty()) {
                writeJson(moduleName, filePath, fileNodes, fileEdges)
            }
        }
    }

    private fun findLeafExpressionCall(declaration: IrSimpleFunction): IrCall? {
        val body = declaration.body as? IrBlockBody ?: return null
        val ret = body.statements.singleOrNull() as? IrReturn ?: return null
        val call = ret.value as? IrCall ?: return null
        return if (call.symbol.owner.fqNameWhenAvailable == cascadeLeafFq) call else null
    }

    private fun extractExplicitLeafLocation(leafCall: IrCall): String? {
        val firstArg = leafCall.arguments.firstOrNull() as? IrConst ?: return null
        val str = firstArg.value as? String ?: return null
        return str.takeIf { it.isNotBlank() }
    }

    private fun containsCascadeEntryPoint(declaration: IrSimpleFunction): Boolean {
        var found = false
        declaration.body?.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                if (!found) element.acceptChildrenVoid(this)
            }

            override fun visitCall(expression: IrCall) {
                if (expression.symbol.owner.fqNameWhenAvailable in cascadeEntryFqs) {
                    found = true
                    return
                }
                super.visitCall(expression)
            }
        })
        return found
    }

    private fun displayName(fn: IrSimpleFunction): String {
        val ownerClass = fn.parent as? IrClass
        return if (ownerClass != null && !ownerClass.name.isSpecial) {
            "${ownerClass.name.asString()}.${fn.name.asString()}"
        } else {
            fn.name.asString()
        }
    }

    private fun computeNodeId(fn: IrSimpleFunction, existing: Set<String>): String {
        val base = fn.fqNameWhenAvailable?.asString() ?: displayName(fn)
        if (base !in existing) return base
        var idx = 2
        while ("$base#$idx" in existing) idx++
        return "$base#$idx"
    }

    private fun lineAndColumn(irFile: IrFile, offset: Int): Pair<Int, Int> {
        if (offset < 0) return 1 to 1
        val line = irFile.fileEntry.getLineNumber(offset) + 1
        val col = irFile.fileEntry.getColumnNumber(offset) + 1
        return line.coerceAtLeast(1) to col.coerceAtLeast(1)
    }

    private fun writeJson(moduleName: String, sourceFilePath: String, nodes: List<DagNode>, edges: List<DagEdge>) {
        val dir = File(outputDir)
        dir.mkdirs()
        val safeModule = moduleName.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_').ifEmpty { "module" }
        val fileHash = Integer.toUnsignedString(sourceFilePath.hashCode(), 16).padStart(8, '0')
        val outFile = File(dir, "$safeModule-$fileHash.cascade-dag.json")
        val json = buildString {
            appendLine("{")
            appendLine("  \"module\": \"${escapeJson(moduleName)}\",")
            appendLine("  \"nodes\": [")
            nodes.forEachIndexed { idx, n ->
                val comma = if (idx < nodes.lastIndex) "," else ""
                appendLine(
                    "    {\"id\": \"${escapeJson(n.id)}\", " +
                        "\"name\": \"${escapeJson(n.name)}\", " +
                        "\"fqName\": \"${escapeJson(n.fqName)}\", " +
                        "\"kind\": \"${escapeJson(n.kind)}\", " +
                        "\"filePath\": \"${escapeJson(n.filePath)}\", " +
                        "\"line\": ${n.line}, " +
                        "\"column\": ${n.column}, " +
                        "\"location\": \"${escapeJson(n.location)}\"}$comma",
                )
            }
            appendLine("  ],")
            appendLine("  \"edges\": [")
            edges.forEachIndexed { idx, e ->
                val comma = if (idx < edges.lastIndex) "," else ""
                appendLine(
                    "    {\"from\": \"${escapeJson(e.from)}\", " +
                        "\"to\": \"${escapeJson(e.to)}\", " +
                        "\"callFilePath\": \"${escapeJson(e.callFilePath)}\", " +
                        "\"callLine\": ${e.callLine}, " +
                        "\"conditional\": ${e.conditional}, " +
                        "\"fanOut\": ${e.fanOut}}$comma",
                )
            }
            appendLine("  ]")
            appendLine("}")
        }
        outFile.writeText(json)
    }

    private fun escapeJson(value: String): String = buildString(value.length + 8) {
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")

                '"' -> append("\\\"")

                '\b' -> append("\\b")

                '\u000C' -> append("\\f")

                '\n' -> append("\\n")

                '\r' -> append("\\r")

                '\t' -> append("\\t")

                else -> if (ch.code < 0x20) {
                    append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    append(ch)
                }
            }
        }
    }
}
