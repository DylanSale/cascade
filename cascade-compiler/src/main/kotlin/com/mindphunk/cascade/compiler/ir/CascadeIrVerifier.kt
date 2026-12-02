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
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrTry
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.IrVararg
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.typeOrNull
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.primaryConstructor
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.name.FqName
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

internal data class PreLoweringFnSnapshot(
    val symbol: IrSimpleFunctionSymbol,
    val name: String,
    val origParamCount: Int,
    val hasDispatchReceiver: Boolean,
    val isMemoized: Boolean,
)

internal data class PreLoweringModuleSnapshot(
    val functions: List<PreLoweringFnSnapshot>,
    val callEdges: List<Pair<Int, Int>>,
)

internal data class ExtractedNodeObl(
    val nodeId: Int,
    val prefetchDeps: List<Int>,
    val uncondAwaitedDeps: List<Int>,
    val condOnlyAwaitedDeps: List<Int>,
)

internal data class ExtractedLazyProductObl(
    val arity: Int,
    val projectedIndices: List<Int>,
)

internal data class ExtractedMemoObl(
    val expectedArgCount: Int,
    val allReturnsWrapped: Boolean,
    val actualArgCounts: List<Int>,
)

internal data class ExtractedFnObl(
    val name: String,
    val isNonSuspend: Boolean,
    val returnsLazyValue: Boolean,
    val hasContextParam: Boolean,
    val hasKeyParam: Boolean,
    val origParamCount: Int,
    val liftedLazyParamCount: Int,
    val numVars: Int,
    val varRanks: List<Int>,
    val nodes: List<ExtractedNodeObl>,
    val lazyProducts: List<ExtractedLazyProductObl>,
    val memo: ExtractedMemoObl?,
)

internal data class ExtractedModuleObl(
    val numFuncs: Int,
    val callEdges: List<Pair<Int, Int>>,
    val funcRanks: List<Int>,
    val functions: List<ExtractedFnObl>,
)

/**
 * Compile-time formal translation validation (`-Pcascade:verifyIr=true`) backed by Lean 4.36.0
 * (`CascadeProof.lean` / `CascadeProof.olean`).
 *
 * Extracts real structural and dataflow obligations directly from the pre- and post-lowering K2 IR
 * of every `@Cascade` and implicit `cascadeLeaf` function in the module and machine-checks them
 * inside Lean 4's kernel using `pure_dag_verify`:
 * 1. Module call-graph acyclicity (real call edges + topological rank witness -> `¬ Reachable u u`).
 * 2. Lowered signature preservation (`!isSuspend`, `LazyValue<T>` return, `$context`/`$key`,
 *    exact count of lifted `LazyValue` regular & extension-receiver parameters).
 * 3. Per-`GraphContext.node` dependency soundness: intra-function node DAG acyclicity, zero
 *    self-dependency, complete parallel prefetch of every unconditionally awaited dependency, and
 *    zero speculative prefetch of conditional-only (`if`/`when`) branch dependencies.
 * 4. `LazyProduct` + `projectLazyField` bounds safety and unread-sibling pruning.
 * 5. `@Memoize` return-path coverage and receiver+parameter key-tuple arity completeness.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class CascadeIrVerifier(
    private val leanBinary: String?,
    private val leanProofDir: String?,
) {
    private val lazyValueFqName = FqName("com.mindphunk.cascade.runtime.LazyValue")
    private val graphContextFqName = FqName("com.mindphunk.cascade.runtime.GraphContext")
    private val graphNodeFqName = FqName("com.mindphunk.cascade.runtime.GraphContext.node")
    private val lazyAwaitFqName = FqName("com.mindphunk.cascade.runtime.LazyValue.await")
    private val lazyProductFqName = FqName("com.mindphunk.cascade.runtime.lazyProduct")
    private val projectLazyFieldFqName = FqName("com.mindphunk.cascade.runtime.projectLazyField")
    private val memoizeLazyFqName = FqName("com.mindphunk.cascade.runtime.memoizeLazyValue")

    fun verifyModule(moduleFragment: IrModuleFragment, snapshot: PreLoweringModuleSnapshot) {
        if (snapshot.functions.isEmpty()) return
        val moduleObl = extractModuleObligation(snapshot)
        verifyObligations(moduleObl)
    }

    internal fun extractModuleObligation(snapshot: PreLoweringModuleSnapshot): ExtractedModuleObl {
        val numFuncs = snapshot.functions.size
        val funcRanks = computeTopologicalRanks(numFuncs, snapshot.callEdges)
        val fnObls = snapshot.functions.map { fnSnap ->
            extractFunctionObligation(fnSnap)
        }
        return ExtractedModuleObl(
            numFuncs = numFuncs,
            callEdges = snapshot.callEdges,
            funcRanks = funcRanks,
            functions = fnObls,
        )
    }

    private fun isAnonymousLambda(fn: IrSimpleFunction): Boolean = fn.origin == IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA

    private fun unwrapReceiverValue(expr: IrExpression?): IrGetValue? {
        var cur = expr
        while (cur is IrTypeOperatorCall) {
            cur = cur.argument
        }
        return cur as? IrGetValue
    }

    private fun extractFunctionObligation(fnSnap: PreLoweringFnSnapshot): ExtractedFnObl {
        val fn = fnSnap.symbol.owner
        val isNonSuspend = !fn.isSuspend
        val returnsLazyValue = fn.returnType.classFqName == lazyValueFqName
        val hasContextParam = fn.parameters.any {
            it.name.asString() == "\$context" && it.type.classFqName == graphContextFqName
        }
        val hasKeyParam = fn.parameters.any { it.name.asString() == "\$key" }
        val liftedLazyParamCount = fn.parameters.count { p ->
            (p.kind == IrParameterKind.Regular || p.kind == IrParameterKind.ExtensionReceiver) &&
                p.name.asString() != "\$context" &&
                p.name.asString() != "\$key" &&
                p.type.classFqName == lazyValueFqName
        }

        // Assign integer VarIds to every LazyValue parameter and local variable in fn's body
        // (including anonymous lambdas generated for branches/try/cascadeMap).
        val varToId = linkedMapOf<IrValueSymbol, Int>()
        var nextVarId = 0
        for (p in fn.parameters) {
            if (p.type.classFqName == lazyValueFqName) {
                varToId[p.symbol] = nextVarId++
            }
        }
        fn.body?.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                element.acceptChildrenVoid(this)
            }

            override fun visitSimpleFunction(declaration: IrSimpleFunction) {
                if (!isAnonymousLambda(declaration)) return
                for (p in declaration.parameters) {
                    if (p.type.classFqName == lazyValueFqName && p.symbol !in varToId) {
                        varToId[p.symbol] = nextVarId++
                    }
                }
                super.visitSimpleFunction(declaration)
            }

            override fun visitVariable(declaration: IrVariable) {
                if (declaration.type.classFqName == lazyValueFqName && declaration.symbol !in varToId) {
                    varToId[declaration.symbol] = nextVarId++
                }
                super.visitVariable(declaration)
            }
        })

        // Extract every GraphContext.node(...) call, LazyProduct, and projectLazyField call.
        val nodes = mutableListOf<ExtractedNodeObl>()
        val productArityByVar = linkedMapOf<IrValueSymbol, Int>()
        val projectedByProductVar = linkedMapOf<IrValueSymbol, MutableList<Int>>()
        val standaloneProducts = mutableListOf<ExtractedLazyProductObl>()
        val seenNodeCalls = mutableSetOf<IrCall>()

        fun extractNodeCall(call: IrCall, boundNodeId: Int) {
            if (!seenNodeCalls.add(call)) return
            val prefetchDeps = linkedSetOf<Int>()
            val prefetchFn = (call.arguments.getOrNull(4) as? IrFunctionExpression)?.function
            prefetchFn?.body?.acceptChildrenVoid(object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    element.acceptChildrenVoid(this)
                }

                override fun visitGetValue(expression: IrGetValue) {
                    varToId[expression.symbol]?.let { prefetchDeps.add(it) }
                    super.visitGetValue(expression)
                }
            })

            val uncondAwaits = linkedSetOf<Int>()
            val condBranchAwaits = linkedSetOf<Int>()
            val computeFn = (call.arguments.getOrNull(5) as? IrFunctionExpression)?.function
            if (computeFn?.body == null) {
                // Malformed GraphContext.node without a compute lambda body must fail verification.
                prefetchDeps.add(boundNodeId)
            } else {
                // Pass 1: unconditional awaits (skips IrWhen branch results / later conditions, IrTry, nested fns)
                computeFn.body!!.acceptChildrenVoid(object : IrVisitorVoid() {
                    override fun visitElement(element: IrElement) {
                        element.acceptChildrenVoid(this)
                    }

                    override fun visitSimpleFunction(declaration: IrSimpleFunction) {
                        // Do not descend into nested lambdas for outer node's unconditional awaits
                    }

                    override fun visitWhen(expression: IrWhen) {
                        expression.branches.firstOrNull()?.condition?.accept(this, null)
                    }

                    override fun visitTry(aTry: IrTry) {
                        // Try/catch internals are exception-guarded, not unconditionally prefetched
                    }

                    override fun visitCall(expression: IrCall) {
                        if (expression.symbol.owner.fqNameWhenAvailable == lazyAwaitFqName) {
                            val recv = unwrapReceiverValue(expression.dispatchReceiver)
                            if (recv != null) {
                                varToId[recv.symbol]?.let { uncondAwaits.add(it) }
                            }
                        }
                        super.visitCall(expression)
                    }
                })

                // Pass 2: conditional-only awaits inside IrWhen branch results, non-first conditions, and IrTry catches
                val condOnlyCollector = object : IrVisitorVoid() {
                    override fun visitElement(element: IrElement) {
                        element.acceptChildrenVoid(this)
                    }

                    override fun visitSimpleFunction(declaration: IrSimpleFunction) {
                        if (!isAnonymousLambda(declaration)) return
                        super.visitSimpleFunction(declaration)
                    }

                    override fun visitCall(expression: IrCall) {
                        if (expression.symbol.owner.fqNameWhenAvailable == lazyAwaitFqName) {
                            val recv = unwrapReceiverValue(expression.dispatchReceiver)
                            if (recv != null) {
                                varToId[recv.symbol]?.let { id ->
                                    if (id !in uncondAwaits) {
                                        condBranchAwaits.add(id)
                                    }
                                }
                            }
                        }
                        super.visitCall(expression)
                    }
                }
                computeFn.body!!.acceptChildrenVoid(object : IrVisitorVoid() {
                    override fun visitElement(element: IrElement) {
                        element.acceptChildrenVoid(this)
                    }

                    override fun visitSimpleFunction(declaration: IrSimpleFunction) {
                        // Outer node's conditional branches live directly in computeFn
                    }

                    override fun visitWhen(expression: IrWhen) {
                        expression.branches.forEachIndexed { idx, branch ->
                            if (idx > 0) {
                                branch.condition.accept(condOnlyCollector, null)
                            }
                            branch.result.accept(condOnlyCollector, null)
                        }
                    }

                    override fun visitTry(aTry: IrTry) {
                        for (c in aTry.catches) {
                            c.result.accept(condOnlyCollector, null)
                        }
                    }
                })
            }

            nodes.add(
                ExtractedNodeObl(
                    nodeId = boundNodeId,
                    prefetchDeps = prefetchDeps.toList(),
                    uncondAwaitedDeps = uncondAwaits.toList(),
                    condOnlyAwaitedDeps = condBranchAwaits.toList(),
                ),
            )
        }

        fun extractArrayArgCount(expr: IrElement?): Int? {
            val arrayCall = expr as? IrCall ?: return null
            val vararg = arrayCall.arguments.firstOrNull { it is IrVararg } as? IrVararg ?: return null
            return vararg.elements.size
        }

        val seenProductCalls = mutableSetOf<IrCall>()

        fn.body?.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                element.acceptChildrenVoid(this)
            }

            override fun visitSimpleFunction(declaration: IrSimpleFunction) {
                // Descend into anonymous lambdas (branch/try/cascadeMap bodies) so nested nodes
                // and LazyProduct projections are verified, while skipping separately tracked local fns.
                if (!isAnonymousLambda(declaration)) return
                super.visitSimpleFunction(declaration)
            }

            override fun visitVariable(declaration: IrVariable) {
                val init = declaration.initializer
                if (init is IrCall) {
                    when (init.symbol.owner.fqNameWhenAvailable) {
                        graphNodeFqName -> {
                            val id = varToId.getOrPut(declaration.symbol) { nextVarId++ }
                            extractNodeCall(init, id)
                        }

                        lazyProductFqName -> {
                            if (seenProductCalls.add(init)) {
                                val arity = extractArrayArgCount(init.arguments.getOrNull(3))
                                if (arity != null) {
                                    productArityByVar[declaration.symbol] = arity
                                    projectedByProductVar.getOrPut(declaration.symbol) { mutableListOf() }
                                }
                            }
                        }
                    }
                }
                super.visitVariable(declaration)
            }

            override fun visitCall(expression: IrCall) {
                when (expression.symbol.owner.fqNameWhenAvailable) {
                    graphNodeFqName -> {
                        if (expression !in seenNodeCalls) {
                            extractNodeCall(expression, nextVarId++)
                        }
                    }

                    lazyProductFqName -> {
                        if (seenProductCalls.add(expression)) {
                            val arity = extractArrayArgCount(expression.arguments.getOrNull(3))
                            if (arity != null) {
                                standaloneProducts.add(ExtractedLazyProductObl(arity, emptyList()))
                            }
                        }
                    }

                    projectLazyFieldFqName -> {
                        // projectLazyField(0: source, 1: fieldIndex, 2: context, 3: key, 4: location, 5: fallbackExtract)
                        val recv = expression.arguments.getOrNull(0)
                        val fieldIdxConst = (expression.arguments.getOrNull(1) as? IrConst)?.value as? Int
                        val unwrappedRecv = unwrapReceiverValue(recv)
                        when {
                            unwrappedRecv != null && unwrappedRecv.symbol in productArityByVar -> {
                                val arity = productArityByVar.getValue(unwrappedRecv.symbol)
                                val idxToRecord = fieldIdxConst ?: arity // non-constant index fails bounds check
                                projectedByProductVar.getOrPut(unwrappedRecv.symbol) { mutableListOf() }.add(idxToRecord)
                            }

                            recv is IrCall && recv.symbol.owner.fqNameWhenAvailable == lazyProductFqName -> {
                                val arity = extractArrayArgCount(recv.arguments.getOrNull(3))
                                if (arity != null) {
                                    seenProductCalls.add(recv)
                                    val idxToRecord = fieldIdxConst ?: arity
                                    standaloneProducts.add(ExtractedLazyProductObl(arity, listOf(idxToRecord)))
                                }
                            }

                            recv != null -> {
                                // Infer struct arity from the LazyValue<S> type argument's primary constructor
                                val structType = (recv.type as? IrSimpleType)?.arguments?.firstOrNull()?.typeOrNull
                                val arity = structType?.classOrNull?.owner?.primaryConstructor?.parameters
                                    ?.count { it.kind == IrParameterKind.Regular }
                                if (arity != null && arity > 0) {
                                    val idxToRecord = fieldIdxConst ?: arity
                                    standaloneProducts.add(ExtractedLazyProductObl(arity, listOf(idxToRecord)))
                                }
                            }
                        }
                    }
                }
                super.visitCall(expression)
            }
        })

        val allLazyProducts = productArityByVar.map { (sym, arity) ->
            ExtractedLazyProductObl(
                arity = arity,
                projectedIndices = projectedByProductVar[sym].orEmpty().distinct(),
            )
        } + standaloneProducts

        // Extract real @Memoize / implicit cascadeLeaf wrapping & key-tuple arg counts across every IrReturn of fn.
        val memoObl = if (fnSnap.isMemoized && fn.body != null) {
            val expectedArgCount = (if (fnSnap.hasDispatchReceiver) 1 else 0) + fnSnap.origParamCount
            var allReturnsWrapped = true
            val actualArgCounts = mutableListOf<Int>()
            fn.body!!.acceptChildrenVoid(object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    element.acceptChildrenVoid(this)
                }

                override fun visitSimpleFunction(declaration: IrSimpleFunction) {
                    // Do not inspect returns of nested lambdas
                }

                override fun visitReturn(expression: IrReturn) {
                    if (expression.returnTargetSymbol == fn.symbol) {
                        val valCall = expression.value as? IrCall
                        if (valCall != null && valCall.symbol.owner.fqNameWhenAvailable == memoizeLazyFqName) {
                            val count = extractArrayArgCount(valCall.arguments.getOrNull(3))
                            if (count != null) {
                                actualArgCounts.add(count)
                            } else {
                                allReturnsWrapped = false
                            }
                        } else {
                            allReturnsWrapped = false
                        }
                    }
                    super.visitReturn(expression)
                }
            })
            ExtractedMemoObl(
                expectedArgCount = expectedArgCount,
                allReturnsWrapped = allReturnsWrapped,
                actualArgCounts = actualArgCounts,
            )
        } else {
            null
        }

        val intraEdges = nodes.flatMap { n -> n.prefetchDeps.map { d -> d to n.nodeId } }
        val varRanks = computeTopologicalRanks(nextVarId, intraEdges)

        return ExtractedFnObl(
            name = fnSnap.name,
            isNonSuspend = isNonSuspend,
            returnsLazyValue = returnsLazyValue,
            hasContextParam = hasContextParam,
            hasKeyParam = hasKeyParam,
            origParamCount = fnSnap.origParamCount,
            liftedLazyParamCount = liftedLazyParamCount,
            numVars = nextVarId,
            varRanks = varRanks,
            nodes = nodes,
            lazyProducts = allLazyProducts,
            memo = memoObl,
        )
    }

    /**
     * Computes a topological rank witness `ranks[u]` via Kahn's algorithm so every edge `(u, v)` in
     * an acyclic graph satisfies `ranks[u] < ranks[v]`. If the graph contains a cycle, cyclic nodes
     * cannot be strictly ranked and Lean 4's `checkAcyclicGraph` will reject the certificate.
     */
    internal fun computeTopologicalRanks(numNodes: Int, edges: List<Pair<Int, Int>>): List<Int> {
        if (numNodes <= 0) return emptyList()
        val inDegree = IntArray(numNodes)
        val outgoing = Array(numNodes) { mutableListOf<Int>() }
        for ((u, v) in edges) {
            if (u in 0 until numNodes && v in 0 until numNodes) {
                outgoing[u].add(v)
                inDegree[v]++
            }
        }
        val queue = ArrayDeque<Int>()
        for (i in 0 until numNodes) {
            if (inDegree[i] == 0) queue.addLast(i)
        }
        val ranks = IntArray(numNodes)
        var nextRank = 1
        while (queue.isNotEmpty()) {
            val u = queue.removeFirst()
            ranks[u] = nextRank++
            for (v in outgoing[u]) {
                inDegree[v]--
                if (inDegree[v] == 0) {
                    queue.addLast(v)
                }
            }
        }
        return ranks.toList()
    }

    internal fun renderLeanCertificate(moduleObl: ExtractedModuleObl): String = buildString {
        appendLine("import CascadeProof")
        appendLine("open CascadeProof")
        appendLine()

        fun formatNatList(xs: List<Int>): String = xs.joinToString(", ", prefix = "[", postfix = "]")
        fun formatEdgeList(es: List<Pair<Int, Int>>): String = es.joinToString(", ", prefix = "[", postfix = "]") { (u, v) -> "($u, $v)" }

        appendLine("def moduleObl : PureDagModuleObl := {")
        appendLine("  numFuncs := ${moduleObl.numFuncs},")
        appendLine("  callEdges := ${formatEdgeList(moduleObl.callEdges)},")
        appendLine("  funcRanks := ${formatNatList(moduleObl.funcRanks)},")
        appendLine("  functions := [")
        for ((idx, fn) in moduleObl.functions.withIndex()) {
            val comma = if (idx < moduleObl.functions.lastIndex) "," else ""
            val safeCommentName = fn.name.replace('\r', ' ').replace('\n', ' ')
            appendLine("    { -- $safeCommentName")
            appendLine("      isNonSuspend := ${fn.isNonSuspend},")
            appendLine("      returnsLazyValue := ${fn.returnsLazyValue},")
            appendLine("      hasContextParam := ${fn.hasContextParam},")
            appendLine("      hasKeyParam := ${fn.hasKeyParam},")
            appendLine("      origParamCount := ${fn.origParamCount},")
            appendLine("      liftedLazyParamCount := ${fn.liftedLazyParamCount},")
            appendLine("      numVars := ${fn.numVars},")
            appendLine("      varRanks := ${formatNatList(fn.varRanks)},")
            val nodesStr = fn.nodes.joinToString(", ", prefix = "[", postfix = "]") { n ->
                "{ nodeId := ${n.nodeId}, " +
                    "prefetchDeps := ${formatNatList(n.prefetchDeps)}, " +
                    "uncondAwaitedDeps := ${formatNatList(n.uncondAwaitedDeps)}, " +
                    "condOnlyAwaitedDeps := ${formatNatList(n.condOnlyAwaitedDeps)} }"
            }
            appendLine("      nodes := $nodesStr,")
            val lpStr = fn.lazyProducts.joinToString(", ", prefix = "[", postfix = "]") { lp ->
                "{ arity := ${lp.arity}, projectedIndices := ${formatNatList(lp.projectedIndices)} }"
            }
            appendLine("      lazyProducts := $lpStr,")
            val memoStr = fn.memo?.let { m ->
                "some { expectedArgCount := ${m.expectedArgCount}, " +
                    "allReturnsWrapped := ${m.allReturnsWrapped}, " +
                    "actualArgCounts := ${formatNatList(m.actualArgCounts)} }"
            } ?: "none"
            appendLine("      memo := $memoStr")
            appendLine("    }$comma")
        }
        appendLine("  ]")
        appendLine("}")
        appendLine()
        appendLine("theorem verify_module : PureDagModuleValid moduleObl := by")
        appendLine("  pure_dag_verify")
    }

    internal fun verifyObligations(moduleObl: ExtractedModuleObl) {
        val leanExe = leanBinary?.takeIf { it.isNotBlank() } ?: "lean"
        val proofDir = leanProofDir?.takeIf { it.isNotBlank() } ?: "cascade-proof"
        val proofDirFile = File(proofDir)
        if (!proofDirFile.isDirectory) {
            throw IllegalStateException("Cascade Lean proof directory not found: ${proofDirFile.absolutePath}")
        }

        val leanSource = renderLeanCertificate(moduleObl)
        System.getProperty("cascade.verifyIr.dumpFile")?.takeIf { it.isNotBlank() }?.let { dumpPath ->
            File(dumpPath).writeText(leanSource)
        }
        val tmpFile = Files.createTempFile("cascade_verify_", ".lean").toFile()
        val outFile = Files.createTempFile("cascade_verify_out_", ".log").toFile()
        try {
            tmpFile.writeText(leanSource)
            val pb = ProcessBuilder(leanExe, tmpFile.absolutePath)
            val existingLeanPath = pb.environment()["LEAN_PATH"]
            pb.environment()["LEAN_PATH"] = if (existingLeanPath.isNullOrBlank()) {
                proofDirFile.absolutePath
            } else {
                "${proofDirFile.absolutePath}${File.pathSeparator}$existingLeanPath"
            }
            pb.redirectErrorStream(true)
            pb.redirectOutput(outFile)
            val proc = pb.start()
            val finished = proc.waitFor(LEAN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                throw IllegalStateException(
                    "Lean 4 pure_dag_verify timed out after ${LEAN_TIMEOUT_SECONDS}s\n--- Generated Lean Certificate ---\n$leanSource",
                )
            }
            val exitCode = proc.exitValue()
            val output = outFile.readText()
            if (exitCode != 0) {
                throw IllegalStateException(
                    "Lean 4 pure_dag_verify failed (exit=$exitCode):\n$output\n--- Generated Lean Certificate ---\n$leanSource",
                )
            }
        } finally {
            tmpFile.delete()
            outFile.delete()
        }
    }

    private companion object {
        const val LEAN_TIMEOUT_SECONDS = 60L
    }
}
