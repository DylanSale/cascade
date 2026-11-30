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
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrBlock
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrElseBranch
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrLoop
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrSetValue
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrTry
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.name.FqName
import java.io.File
import java.nio.file.Files

internal sealed class LeanBExpr {
    data class Const(val value: Boolean) : LeanBExpr()
    data class Var(val id: Int) : LeanBExpr()
    data class Not(val inner: LeanBExpr) : LeanBExpr()
    data class And(val left: LeanBExpr, val right: LeanBExpr) : LeanBExpr()
    data class Or(val left: LeanBExpr, val right: LeanBExpr) : LeanBExpr()

    fun toLean(): String = when (this) {
        is Const -> "(BExpr.const $value)"
        is Var -> "(BExpr.var $id)"
        is Not -> "(BExpr.not ${inner.toLean()})"
        is And -> "(BExpr.and ${left.toLean()} ${right.toLean()})"
        is Or -> "(BExpr.or ${left.toLean()} ${right.toLean()})"
    }
}

internal sealed class LeanProg {
    data object Noop : LeanProg()
    data object EarlyReturn : LeanProg()
    data class AwaitNode(val nodeId: Int) : LeanProg()
    data class Seq(val p1: LeanProg, val p2: LeanProg) : LeanProg()
    data class Ite(val cond: LeanBExpr, val t: LeanProg, val f: LeanProg) : LeanProg()

    fun toLean(): String = when (this) {
        Noop -> "Prog.noop"
        EarlyReturn -> "Prog.earlyReturn"
        is AwaitNode -> "(Prog.awaitNode $nodeId)"
        is Seq -> "(Prog.seq ${p1.toLean()} ${p2.toLean()})"
        is Ite -> "(Prog.ite ${cond.toLean()} ${t.toLean()} ${f.toLean()})"
    }
}

internal sealed class LeanPrefetch {
    data class Uncond(val nodeId: Int) : LeanPrefetch()
    data class Guarded(val cond: LeanBExpr, val nodeId: Int) : LeanPrefetch()

    fun toLean(): String = when (this) {
        is Uncond -> "(PrefetchItem.uncond $nodeId)"
        is Guarded -> "(PrefetchItem.guarded ${cond.toLean()} $nodeId)"
    }
}

internal data class LeanGateProtocol(
    val gateId: Int,
    val openedOnBranch: Boolean,
    val releasedInFinally: Boolean,
) {
    fun toLean(): String = "{ gateId := $gateId, openedOnBranch := $openedOnBranch, releasedInFinally := $releasedInFinally }"
}

internal data class FunctionSnapshot(
    val fnName: String,
    val nodeIds: MutableMap<IrValueSymbol, Int>,
    val varIds: MutableMap<String, Int>,
    val beforeProg: LeanProg,
)

/**
 * Translation validator that snapshots each `@Cascade` function before and after
 * [CascadeDemandHoister], emits a Lean 4 proof certificate using the `cascade_verify` tactic,
 * and invokes Lean 4 to machine-check functional equivalence.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class CascadeIrVerifier(
    private val leanBinary: String?,
    private val leanProofDir: String?,
) {
    private val cascadeFqName = FqName("com.mindphunk.cascade.runtime.Cascade")
    private val lazyValueAwaitFqName = FqName("com.mindphunk.cascade.runtime.LazyValue.await")
    private val lazyValuePrefetchFqName = FqName("com.mindphunk.cascade.runtime.LazyValue.prefetch")
    private val lazyValueReserveGateFqName = FqName("com.mindphunk.cascade.runtime.LazyValue.reserveGate")
    private val valueGateOpenFqName = FqName("com.mindphunk.cascade.runtime.ValueGate.openAndAwait")
    private val valueGateEarlyPrefetchFqName = FqName("com.mindphunk.cascade.runtime.ValueGate.triggerEarlyPrefetch")
    private val valueGateReleaseFqName = FqName("com.mindphunk.cascade.runtime.ValueGate.releaseUnused")
    private val sealBlueprintsFqName = FqName("com.mindphunk.cascade.runtime.GraphContext.sealBlueprints")
    private val builderFqNames = setOf(
        FqName("com.mindphunk.cascade.runtime.cascadeValue"),
        FqName("com.mindphunk.cascade.runtime.cascadeStream"),
        FqName("com.mindphunk.cascade.runtime.cascadeRandomAccessStream"),
    )

    private val snapshots = mutableMapOf<IrFunction, FunctionSnapshot>()

    fun snapshotBefore(fn: IrFunction) {
        if (!fn.hasAnnotation(cascadeFqName)) return
        val body = fn.body as? IrBlockBody ?: return
        val nodeIds = mutableMapOf<IrValueSymbol, Int>()
        val varIds = mutableMapOf<String, Int>()
        val beforeProg = extractProg(body, nodeIds, varIds, emptyMap(), emptyMap())
        if (beforeProg != LeanProg.Noop) {
            snapshots[fn] = FunctionSnapshot(fn.name.asString(), nodeIds, varIds, beforeProg)
        }
    }

    fun verifyAfter(fn: IrFunction) {
        val snap = snapshots[fn] ?: return
        val body = fn.body as? IrBlockBody ?: return

        val condVarAliases = mutableMapOf<IrValueSymbol, LeanBExpr>()
        val gateVarToNodeId = mutableMapOf<IrValueSymbol, Int>()
        val phase1 = mutableListOf<LeanPrefetch>()
        val latchGuards = mutableListOf<LeanBExpr>()

        // Find sealBlueprints() boundary separating Phase 1 from Phase 2
        val sealIndex = body.statements.indexOfFirst { stmt ->
            stmt is IrCall && stmt.symbol.owner.fqNameWhenAvailable == sealBlueprintsFqName
        }

        if (sealIndex >= 0) {
            for (i in 0 until sealIndex) {
                val stmt = body.statements[i]
                if (stmt is IrVariable && stmt.name.asString().startsWith("_cascadeCond_")) {
                    stmt.initializer?.let { init ->
                        condVarAliases[stmt.symbol] = extractBExpr(init, snap.varIds, condVarAliases)
                    }
                } else if (stmt is IrVariable && stmt.name.asString().startsWith("_cascadeGate_")) {
                    val initCall = stmt.initializer as? IrCall
                    if (initCall?.symbol?.owner?.fqNameWhenAvailable == lazyValueReserveGateFqName) {
                        val recv = (initCall.dispatchReceiver as? IrGetValue)?.symbol
                        if (recv != null) {
                            gateVarToNodeId[stmt.symbol] = snap.nodeIds.getOrPut(recv) { snap.nodeIds.size }
                        }
                    }
                } else {
                    collectPhase1Prefetches(stmt, snap.nodeIds, snap.varIds, condVarAliases, phase1)
                }
            }
        }

        val phase2Stmts = if (sealIndex >= 0) {
            body.statements.subList(sealIndex + 1, body.statements.size)
        } else {
            body.statements
        }

        // Collect any guarded latch expressions in Phase 2
        for (stmt in phase2Stmts) {
            collectLatchGuards(stmt, snap.varIds, condVarAliases, latchGuards)
        }

        val openedGates = mutableSetOf<IrValueSymbol>()
        val releasedGates = mutableSetOf<IrValueSymbol>()
        for (stmt in phase2Stmts) {
            collectGateLifecycleCalls(stmt, openedGates, releasedGates)
        }
        val gateObligations = gateVarToNodeId.entries.mapIndexed { idx, (sym, _) ->
            LeanGateProtocol(
                gateId = idx,
                openedOnBranch = sym in openedGates,
                releasedInFinally = sym in releasedGates,
            )
        }

        val phase1ReadVars = mutableSetOf<Int>()
        for (p in phase1) {
            if (p is LeanPrefetch.Guarded) collectBExprVars(p.cond, phase1ReadVars)
        }
        val phase2MutatedVars = mutableSetOf<Int>()
        for (stmt in phase2Stmts) {
            collectMutatedVars(stmt, snap.varIds, phase2MutatedVars)
        }

        val dynamicNodesAfterSuspend = mutableListOf<Int>()
        val dynamicCascadeCalls = mutableListOf<Int>()
        for (stmt in phase2Stmts) {
            collectDynamicBuilders(stmt, dynamicNodesAfterSuspend)
            collectDynamicCascadeCalls(stmt, fn.parameters.map { it.symbol }.toSet() + condVarAliases.keys, dynamicCascadeCalls)
        }

        val afterProg = extractStmtList(phase2Stmts, snap.nodeIds, snap.varIds, condVarAliases, gateVarToNodeId)
        val hoistedOrGatedNodes = phase1.map {
            when (it) {
                is LeanPrefetch.Uncond -> it.nodeId
                is LeanPrefetch.Guarded -> it.nodeId
            }
        }.toSet() + gateVarToNodeId.values.toSet()
        val awaitedInAfter = collectAwaitedNodes(afterProg)
        val allDemandsAccounted = awaitedInAfter.all { it in hoistedOrGatedNodes }

        val leanSource = emitCertificate(
            fnName = snap.fnName,
            numVars = snap.varIds.size,
            beforeProg = snap.beforeProg,
            phase1 = phase1,
            afterProg = afterProg,
            latchGuards = latchGuards,
            gateObligations = gateObligations,
            phase1ReadVars = phase1ReadVars.sorted(),
            phase2MutatedVars = phase2MutatedVars.sorted(),
            dynamicNodesAfterSuspend = dynamicNodesAfterSuspend,
            dynamicCascadeCalls = dynamicCascadeCalls,
            allDemandsAccounted = allDemandsAccounted,
        )
        runLeanCheck(snap.fnName, leanSource)
    }

    private fun collectPhase1Prefetches(
        element: IrElement,
        nodeIds: MutableMap<IrValueSymbol, Int>,
        varIds: MutableMap<String, Int>,
        condAliases: Map<IrValueSymbol, LeanBExpr>,
        out: MutableList<LeanPrefetch>,
    ) {
        when (element) {
            is IrCall -> {
                if (element.symbol.owner.fqNameWhenAvailable == lazyValuePrefetchFqName) {
                    val recv = (element.dispatchReceiver as? IrGetValue)?.symbol ?: return
                    val id = nodeIds.getOrPut(recv) { nodeIds.size }
                    out.add(LeanPrefetch.Uncond(id))
                }
            }

            is IrWhen -> {
                for (branch in element.branches) {
                    if (branch is IrElseBranch) continue
                    val cond = extractBExpr(branch.condition, varIds, condAliases)
                    val inner = mutableListOf<LeanPrefetch>()
                    collectPhase1Prefetches(branch.result, nodeIds, varIds, condAliases, inner)
                    for (p in inner) {
                        when (p) {
                            is LeanPrefetch.Uncond -> out.add(LeanPrefetch.Guarded(cond, p.nodeId))
                            is LeanPrefetch.Guarded -> out.add(LeanPrefetch.Guarded(LeanBExpr.And(cond, p.cond), p.nodeId))
                        }
                    }
                }
            }

            is IrBlock -> element.statements.forEach { collectPhase1Prefetches(it, nodeIds, varIds, condAliases, out) }

            else -> Unit
        }
    }

    private val allowedRuntimeDemands = setOf(
        FqName("com.mindphunk.cascade.runtime.collectToList"),
        FqName("com.mindphunk.cascade.runtime.awaitAll"),
    )

    private fun collectDynamicCascadeCalls(
        element: IrElement,
        staticSymbols: Set<IrValueSymbol>,
        out: MutableList<Int>,
    ) {
        var dynamicDepth = 0
        fun isConditionDynamic(cond: IrExpression): Boolean {
            var dyn = false
            cond.accept(
                object : IrVisitorVoid() {
                    override fun visitElement(element: IrElement) {
                        if (!dyn) element.acceptChildrenVoid(this)
                    }
                    override fun visitGetValue(expression: IrGetValue) {
                        val owner = expression.symbol.owner
                        if ((owner is IrVariable && owner.isVar) || expression.symbol !in staticSymbols) {
                            dyn = true
                        }
                    }
                },
                null,
            )
            return dyn
        }
        element.accept(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    element.acceptChildrenVoid(this)
                }
                override fun visitFunctionExpression(expression: IrFunctionExpression) {}
                override fun visitLoop(loop: IrLoop) {
                    dynamicDepth++
                    try {
                        super.visitLoop(loop)
                    } finally {
                        dynamicDepth--
                    }
                }
                override fun visitWhen(expression: IrWhen) {
                    if (expression.origin == IrStatementOrigin.ANDAND || expression.origin == IrStatementOrigin.OROR) {
                        super.visitWhen(expression)
                        return
                    }
                    val anyDynamicBranch = expression.branches.any { b ->
                        b !is IrElseBranch && isConditionDynamic(b.condition)
                    }
                    if (anyDynamicBranch) {
                        dynamicDepth++
                        try {
                            super.visitWhen(expression)
                        } finally {
                            dynamicDepth--
                        }
                    } else {
                        super.visitWhen(expression)
                    }
                }
                override fun visitCall(expression: IrCall) {
                    val owner = expression.symbol.owner
                    if (dynamicDepth > 0 &&
                        owner.hasAnnotation(cascadeFqName) &&
                        owner.fqNameWhenAvailable !in builderFqNames &&
                        owner.fqNameWhenAvailable !in allowedRuntimeDemands
                    ) {
                        out.add(out.size)
                    }
                    super.visitCall(expression)
                }
            },
            null,
        )
    }

    private fun collectDynamicBuilders(element: IrElement, out: MutableList<Int>) {
        element.accept(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    element.acceptChildrenVoid(this)
                }
                override fun visitCall(expression: IrCall) {
                    if (expression.symbol.owner.fqNameWhenAvailable in builderFqNames) {
                        out.add(out.size)
                    }
                    super.visitCall(expression)
                }
            },
            null,
        )
    }

    private fun collectAwaitedNodes(prog: LeanProg): Set<Int> = when (prog) {
        LeanProg.Noop, LeanProg.EarlyReturn -> emptySet()
        is LeanProg.AwaitNode -> setOf(prog.nodeId)
        is LeanProg.Seq -> collectAwaitedNodes(prog.p1) + collectAwaitedNodes(prog.p2)
        is LeanProg.Ite -> collectAwaitedNodes(prog.t) + collectAwaitedNodes(prog.f)
    }

    private fun collectBExprVars(expr: LeanBExpr, out: MutableSet<Int>) {
        when (expr) {
            is LeanBExpr.Const -> Unit

            is LeanBExpr.Var -> out.add(expr.id)

            is LeanBExpr.Not -> collectBExprVars(expr.inner, out)

            is LeanBExpr.And -> {
                collectBExprVars(expr.left, out)
                collectBExprVars(expr.right, out)
            }

            is LeanBExpr.Or -> {
                collectBExprVars(expr.left, out)
                collectBExprVars(expr.right, out)
            }
        }
    }

    private fun collectMutatedVars(
        element: IrElement,
        varIds: Map<String, Int>,
        out: MutableSet<Int>,
    ) {
        element.accept(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    element.acceptChildrenVoid(this)
                }

                override fun visitSetValue(expression: IrSetValue) {
                    val key = "sym:${System.identityHashCode(expression.symbol)}:${expression.symbol.owner.name.asString()}"
                    varIds[key]?.let { out.add(it) }
                    super.visitSetValue(expression)
                }
            },
            null,
        )
    }

    private fun collectGateLifecycleCalls(
        element: IrElement,
        openedGates: MutableSet<IrValueSymbol>,
        releasedInFinallyGates: MutableSet<IrValueSymbol>,
    ) {
        var insideFinallyDepth = 0
        element.accept(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    element.acceptChildrenVoid(this)
                }

                override fun visitTry(aTry: IrTry) {
                    aTry.tryResult.accept(this, null)
                    aTry.catches.forEach { it.accept(this, null) }
                    aTry.finallyExpression?.let { fin ->
                        insideFinallyDepth++
                        try {
                            fin.accept(this, null)
                        } finally {
                            insideFinallyDepth--
                        }
                    }
                }

                override fun visitCall(expression: IrCall) {
                    val fq = expression.symbol.owner.fqNameWhenAvailable
                    val recv = (expression.dispatchReceiver as? IrGetValue)?.symbol
                    if (recv != null) {
                        if (fq == valueGateOpenFqName) {
                            openedGates.add(recv)
                        } else if (fq == valueGateReleaseFqName && insideFinallyDepth > 0) {
                            releasedInFinallyGates.add(recv)
                        }
                    }
                    super.visitCall(expression)
                }
            },
            null,
        )
    }

    private fun collectLatchGuards(
        element: IrElement,
        varIds: MutableMap<String, Int>,
        condAliases: Map<IrValueSymbol, LeanBExpr>,
        out: MutableList<LeanBExpr>,
    ) {
        element.accept(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    element.acceptChildrenVoid(this)
                }

                override fun visitWhen(expression: IrWhen) {
                    for (branch in expression.branches) {
                        if (branch is IrElseBranch) continue
                        val resultCall = branch.result as? IrCall
                        if (resultCall?.symbol?.owner?.fqNameWhenAvailable == valueGateEarlyPrefetchFqName) {
                            out.add(extractBExpr(branch.condition, varIds, condAliases))
                        } else {
                            branch.result.accept(this, null)
                        }
                    }
                }
            },
            null,
        )
    }

    private fun extractStmtList(
        stmts: List<IrElement>,
        nodeIds: MutableMap<IrValueSymbol, Int>,
        varIds: MutableMap<String, Int>,
        condAliases: Map<IrValueSymbol, LeanBExpr>,
        gateMap: Map<IrValueSymbol, Int>,
    ): LeanProg {
        var acc: LeanProg = LeanProg.Noop
        for (s in stmts) {
            val p = extractProg(s, nodeIds, varIds, condAliases, gateMap)
            acc = combineSeq(acc, p)
        }
        return acc
    }

    private fun extractProg(
        element: IrElement,
        nodeIds: MutableMap<IrValueSymbol, Int>,
        varIds: MutableMap<String, Int>,
        condAliases: Map<IrValueSymbol, LeanBExpr>,
        gateMap: Map<IrValueSymbol, Int>,
    ): LeanProg {
        return when (element) {
            is IrBlockBody -> extractStmtList(element.statements, nodeIds, varIds, condAliases, gateMap)

            is IrFunctionExpression -> LeanProg.Noop

            is IrTry -> extractProg(element.tryResult, nodeIds, varIds, condAliases, gateMap)

            is IrReturn -> combineSeq(extractProg(element.value, nodeIds, varIds, condAliases, gateMap), LeanProg.EarlyReturn)

            is IrWhen -> {
                if (element.origin == IrStatementOrigin.ANDAND || element.origin == IrStatementOrigin.OROR) {
                    return LeanProg.Noop
                }
                var acc: LeanProg = LeanProg.Noop
                for (branch in element.branches.asReversed()) {
                    if (branch is IrElseBranch) {
                        acc = extractProg(branch.result, nodeIds, varIds, condAliases, gateMap)
                    } else {
                        val cond = extractBExpr(branch.condition, varIds, condAliases)
                        val tProg = extractProg(branch.result, nodeIds, varIds, condAliases, gateMap)
                        if (tProg != LeanProg.Noop || acc != LeanProg.Noop) {
                            acc = LeanProg.Ite(cond, tProg, acc)
                        }
                    }
                }
                acc
            }

            is IrCall -> {
                val fq = element.symbol.owner.fqNameWhenAvailable
                when (fq) {
                    lazyValueAwaitFqName -> {
                        val recv = (element.dispatchReceiver as? IrGetValue)?.symbol
                        if (recv != null) {
                            LeanProg.AwaitNode(nodeIds.getOrPut(recv) { nodeIds.size })
                        } else {
                            LeanProg.Noop
                        }
                    }

                    valueGateOpenFqName -> {
                        val recv = (element.dispatchReceiver as? IrGetValue)?.symbol
                        val mapped = recv?.let { gateMap[it] }
                        if (mapped != null) LeanProg.AwaitNode(mapped) else LeanProg.Noop
                    }

                    else -> {
                        var acc: LeanProg = LeanProg.Noop
                        element.acceptChildrenVoid(object : IrVisitorVoid() {
                            override fun visitElement(element: IrElement) {
                                acc = combineSeq(acc, extractProg(element, nodeIds, varIds, condAliases, gateMap))
                            }
                        })
                        acc
                    }
                }
            }

            else -> {
                var acc: LeanProg = LeanProg.Noop
                element.acceptChildrenVoid(object : IrVisitorVoid() {
                    override fun visitElement(element: IrElement) {
                        acc = combineSeq(acc, extractProg(element, nodeIds, varIds, condAliases, gateMap))
                    }
                })
                acc
            }
        }
    }

    private fun combineSeq(a: LeanProg, b: LeanProg): LeanProg = when {
        a == LeanProg.Noop -> b
        b == LeanProg.Noop -> a
        else -> LeanProg.Seq(a, b)
    }

    private fun extractBExpr(
        expr: IrExpression,
        varIds: MutableMap<String, Int>,
        condAliases: Map<IrValueSymbol, LeanBExpr>,
    ): LeanBExpr {
        return when (expr) {
            is IrConst -> LeanBExpr.Const(expr.value == true)

            is IrGetValue -> {
                condAliases[expr.symbol]?.let { return it }
                val key = "sym:${System.identityHashCode(expr.symbol)}:${expr.symbol.owner.name.asString()}"
                LeanBExpr.Var(varIds.getOrPut(key) { varIds.size })
            }

            is IrCall -> {
                if (expr.symbol.owner.name.asString() == "not" && expr.dispatchReceiver != null) {
                    LeanBExpr.Not(extractBExpr(expr.dispatchReceiver!!, varIds, condAliases))
                } else {
                    val key = "call:${expr.symbol.owner.name.asString()}"
                    LeanBExpr.Var(varIds.getOrPut(key) { varIds.size })
                }
            }

            is IrWhen -> {
                if (expr.origin == IrStatementOrigin.ANDAND && expr.branches.size == 2) {
                    LeanBExpr.And(
                        extractBExpr(expr.branches[0].condition, varIds, condAliases),
                        extractBExpr(expr.branches[0].result, varIds, condAliases),
                    )
                } else if (expr.origin == IrStatementOrigin.OROR && expr.branches.size == 2) {
                    LeanBExpr.Or(
                        extractBExpr(expr.branches[0].condition, varIds, condAliases),
                        extractBExpr(expr.branches[1].result, varIds, condAliases),
                    )
                } else {
                    val key = "when:${expr.startOffset}"
                    LeanBExpr.Var(varIds.getOrPut(key) { varIds.size })
                }
            }

            else -> {
                val key = "expr:${expr.startOffset}"
                LeanBExpr.Var(varIds.getOrPut(key) { varIds.size })
            }
        }
    }

    internal fun emitCertificate(
        fnName: String,
        numVars: Int,
        beforeProg: LeanProg,
        phase1: List<LeanPrefetch>,
        afterProg: LeanProg,
        latchGuards: List<LeanBExpr>,
        gateObligations: List<LeanGateProtocol> = emptyList(),
        phase1ReadVars: List<Int> = emptyList(),
        phase2MutatedVars: List<Int> = emptyList(),
        dynamicNodesAfterSuspend: List<Int> = emptyList(),
        dynamicCascadeCalls: List<Int> = emptyList(),
        allDemandsAccounted: Boolean = true,
        acyclicCallGraph: Boolean = true,
    ): String {
        val safeName = fnName.replace(Regex("[^A-Za-z0-9_]"), "_")
        val phase1List = phase1.joinToString(", ") { it.toLean() }
        val latchList = latchGuards.joinToString(", ") { it.toLean() }
        val gateList = gateObligations.joinToString(", ") { it.toLean() }
        val readVarsList = phase1ReadVars.joinToString(", ")
        val mutatedVarsList = phase2MutatedVars.joinToString(", ")
        return """
            import CascadeProof
            open CascadeProof

            def obl_$safeName : LoweringObligation := {
              numVars := $numVars,
              beforeProg := ${beforeProg.toLean()},
              phase1 := [$phase1List],
              afterProg := ${afterProg.toLean()},
              latchGuards := [$latchList],
              gateObligations := [$gateList],
              phase1ReadVars := [$readVarsList],
              phase2MutatedVars := [$mutatedVarsList],
              dynamicNodesAfterSuspend := [${dynamicNodesAfterSuspend.joinToString(", ")}],
              dynamicCascadeCalls := [${dynamicCascadeCalls.joinToString(", ")}],
              allDemandsAccounted := $allDemandsAccounted,
              acyclicCallGraph := $acyclicCallGraph
            }

            theorem verify_$safeName : SemanticallyEquivalent obl_$safeName := by
              cascade_verify
        """.trimIndent() + "\n"
    }

    internal fun runLeanCheck(fnName: String, leanSource: String) {
        val leanExe = leanBinary ?: "lean"
        val proofDir = leanProofDir ?: "."
        val tempFile = Files.createTempFile("cascade_verify_${fnName}_", ".lean").toFile()
        try {
            tempFile.writeText(leanSource)
            val pb = ProcessBuilder(leanExe, tempFile.absolutePath)
            pb.environment()["LEAN_PATH"] = proofDir
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val output = proc.inputStream.bufferedReader().readText()
            val exitCode = proc.waitFor()
            if (exitCode != 0) {
                throw IllegalStateException(
                    "Lean 4 verifyIr failed for @Cascade function '$fnName' (exit=$exitCode):\n$output\n--- Generated Certificate ---\n$leanSource",
                )
            }
        } finally {
            tempFile.delete()
        }
    }
}
