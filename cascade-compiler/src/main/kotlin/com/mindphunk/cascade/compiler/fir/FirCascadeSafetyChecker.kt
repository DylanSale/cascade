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

package com.mindphunk.cascade.compiler.fir

import org.jetbrains.kotlin.descriptors.Visibilities
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirFileChecker
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirNamedFunctionChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirBlockChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirCallableReferenceAccessChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirTryExpressionChecker
import org.jetbrains.kotlin.fir.declarations.FirFile
import org.jetbrains.kotlin.fir.declarations.FirFunction
import org.jetbrains.kotlin.fir.declarations.FirNamedFunction
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.declarations.hasAnnotation
import org.jetbrains.kotlin.fir.declarations.utils.isSuspend
import org.jetbrains.kotlin.fir.declarations.utils.visibility
import org.jetbrains.kotlin.fir.expressions.FirBlock
import org.jetbrains.kotlin.fir.expressions.FirCallableReferenceAccess
import org.jetbrains.kotlin.fir.expressions.FirDoWhileLoop
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLoop
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirThrowExpression
import org.jetbrains.kotlin.fir.expressions.FirTryExpression
import org.jetbrains.kotlin.fir.expressions.FirTypeOperatorCall
import org.jetbrains.kotlin.fir.expressions.FirWhenExpression
import org.jetbrains.kotlin.fir.expressions.FirWhileLoop
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.references.toResolvedVariableSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirVariableSymbol
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.coneType
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid
import org.jetbrains.kotlin.name.StandardClassIds

/**
 * Coroutine footgun, signature, and applicative-DAG guardrails inside @Cascade functions
 * and `cascade { ... }` lambdas:
 * - Bans catching Exception/Throwable/RuntimeException/IllegalStateException without rethrowing CancellationException
 * - Bans raw withTimeout in favor of withTimeoutOrNull
 * - Bans Flow.toList() in favor of collectToList()
 * - Requires `@Cascade` functions to be `suspend`
 * - Requires `@BatchGroup` functions to have `@Cascade` and shape `suspend fun(List<K>): Map<K, V>`
 * - Enforces static Tier-1/2 node/stream declarations: rejects monadic `cascadeValue`/`cascadeStream`
 *   creation after `.await()`/`.collect()` demands, inside data-dependent branches, or inside loops.
 */
internal object FirCascadeSafetyChecker {
    private val dangerousCatchTypes = setOf(
        "kotlin.Throwable",
        "kotlin.Exception",
        "java.lang.Throwable",
        "java.lang.Exception",
        "java.lang.RuntimeException",
        "java.lang.IllegalStateException",
        "kotlin.IllegalStateException",
        "kotlin.RuntimeException",
    )

    private val cancellationExceptionNames = setOf(
        "kotlin.coroutines.cancellation.CancellationException",
        "kotlinx.coroutines.CancellationException",
        "java.util.concurrent.CancellationException",
    )

    private val nodeBuilderFqNames = setOf(
        "com.mindphunk.cascade.runtime.cascadeValue",
        "com.mindphunk.cascade.runtime.cascadeStream",
        "com.mindphunk.cascade.runtime.cascadeRandomAccessStream",
    )

    private val demandCallFqNames = setOf(
        "com.mindphunk.cascade.runtime.LazyValue.await",
        "com.mindphunk.cascade.runtime.collectToList",
        "com.mindphunk.cascade.runtime.awaitCollectToList",
        "com.mindphunk.cascade.runtime.awaitAll",
        "com.mindphunk.cascade.runtime.ValueGate.openAndAwait",
    )

    private fun blockRethrowsCancellationException(block: FirBlock): Boolean {
        var checksCancellation = false
        var hasThrow = false
        block.accept(object : FirVisitorVoid() {
            override fun visitElement(element: FirElement) {
                element.acceptChildren(this)
            }

            override fun visitTypeOperatorCall(typeOperatorCall: FirTypeOperatorCall) {
                val fq = typeOperatorCall.conversionTypeRef.coneType.classId?.asFqNameString()
                if (fq in cancellationExceptionNames) {
                    checksCancellation = true
                }
                super.visitTypeOperatorCall(typeOperatorCall)
            }

            override fun visitThrowExpression(throwExpression: FirThrowExpression) {
                hasThrow = true
                super.visitThrowExpression(throwExpression)
            }
        })
        return checksCancellation && hasThrow
    }

    object TryChecker : FirTryExpressionChecker(MppCheckerKind.Common) {
        context(context: CheckerContext, reporter: DiagnosticReporter)
        override fun check(expression: FirTryExpression) {
            if (!isInsideCascadeContext(context)) return

            for (catchClause in expression.catches) {
                val caughtFqName = catchClause.parameter.returnTypeRef.coneType.classId?.asFqNameString()
                if (caughtFqName in dangerousCatchTypes && !blockRethrowsCancellationException(catchClause.block)) {
                    reporter.reportOn(catchClause.source, CascadeDiagnostics.CANCELLATION_SWALLOWED_IN_CASCADE)
                }
            }
        }
    }

    @OptIn(org.jetbrains.kotlin.fir.symbols.SymbolInternals::class)
    object CallChecker : FirFunctionCallChecker(MppCheckerKind.Common) {
        context(context: CheckerContext, reporter: DiagnosticReporter)
        override fun check(expression: FirFunctionCall) {
            val callableId = expression.calleeReference.toResolvedCallableSymbol()?.callableId ?: return
            val fqName = callableId.asSingleFqName().asString()

            if (fqName == CASCADE_LEAF_FQ_NAME.asString()) {
                val nearestFn = context.containingDeclarations.lastOrNull()
                val enclosingNamed = (nearestFn as? org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol)?.fir
                val isTopLevelExpressionBody = enclosingNamed != null && enclosingNamed.cascadeLeafBodyCall() === expression
                if (!isTopLevelExpressionBody) {
                    reporter.reportOn(expression.source, CascadeDiagnostics.CASCADE_LEAF_MUST_BE_EXPRESSION_BODY)
                }
                return
            }

            if (!isInsideCascadeContext(context)) return

            when (fqName) {
                "kotlinx.coroutines.withTimeout" -> {
                    reporter.reportOn(expression.source, CascadeDiagnostics.RAW_WITH_TIMEOUT_IN_CASCADE)
                }

                "kotlinx.coroutines.flow.toList" -> {
                    reporter.reportOn(expression.source, CascadeDiagnostics.BLOCKING_TO_LIST_IN_CASCADE)
                }
            }
        }
    }

    object FunctionChecker : FirNamedFunctionChecker(MppCheckerKind.Common) {
        context(context: CheckerContext, reporter: DiagnosticReporter)
        override fun check(declaration: FirNamedFunction) {
            val hasCascade = declaration.hasAnnotation(CASCADE_ANNOTATION_CLASS_ID, context.session)
            val hasBatchGroup = declaration.hasAnnotation(BATCH_GROUP_ANNOTATION_CLASS_ID, context.session)

            if (declaration.isCascadeLeafFunction() && !hasCascade) {
                val vis = declaration.visibility
                if (vis == Visibilities.Public || vis == Visibilities.Protected) {
                    reporter.reportOn(declaration.source, CascadeDiagnostics.PUBLIC_CASCADE_LEAF_REQUIRES_ANNOTATION)
                }
            }

            if (hasBatchGroup) {
                val singleListParam = declaration.valueParameters.size == 1 &&
                    declaration.valueParameters[0].returnTypeRef.coneType.classId == StandardClassIds.List
                val returnsMap = declaration.returnTypeRef.coneType.classId == StandardClassIds.Map
                if (!hasCascade || !declaration.isSuspend || !singleListParam || !returnsMap) {
                    reporter.reportOn(declaration.source, CascadeDiagnostics.INVALID_BATCH_GROUP_SIGNATURE)
                }
            }
        }
    }

    /**
     * Enforces static applicative DAG construction (Tier 1 & Tier 2):
     * - `cascadeValue` / `cascadeStream` / `cascadeRandomAccessStream` must be declared in the
     *   static header before any `.await()` / `.collect()` / `@Cascade` demand call.
     * - Conditional declarations are allowed ONLY inside Tier-2 branches whose conditions depend
     *   solely on immutable pre-suspension values (never mutable `var`s or post-demand results).
     * - Loop-body declarations inside `while`/`do-while` loops are rejected as monadic.
     */
    object BlockChecker : FirBlockChecker(MppCheckerKind.Common) {
        context(context: CheckerContext, reporter: DiagnosticReporter)
        override fun check(expression: FirBlock) {
            if (!isInsideCascadeContext(context)) return
            // Only analyze top-level function/lambda body blocks to avoid duplicate diagnostics on nested blocks
            val parent = context.containingElements.dropLast(1).lastOrNull()
            if (parent !is FirFunction) return

            var seenDemand = false
            val mutableVars = mutableSetOf<FirVariableSymbol<*>>()
            val postDemandVars = mutableSetOf<FirVariableSymbol<*>>()

            for (stmt in expression.statements) {
                if (stmt is FirProperty && stmt.isVar) {
                    mutableVars.add(stmt.symbol)
                }

                // 1. Check any builder or dynamic @Cascade calls inside this statement
                reportMonadicBuilders(
                    element = stmt,
                    seenDemand = seenDemand,
                    mutableVars = mutableVars,
                    postDemandVars = postDemandVars,
                    inDynamicControlFlow = false,
                    inLoop = false,
                    context = context,
                    reporter = reporter,
                )

                // 2. Check if this statement introduces a demand / suspension point
                if (containsDemandCall(stmt, context)) {
                    seenDemand = true
                    if (stmt is FirProperty) {
                        postDemandVars.add(stmt.symbol)
                    }
                }
            }
        }

        private fun reportMonadicBuilders(
            element: FirElement,
            seenDemand: Boolean,
            mutableVars: Set<FirVariableSymbol<*>>,
            postDemandVars: Set<FirVariableSymbol<*>>,
            inDynamicControlFlow: Boolean,
            inLoop: Boolean,
            context: CheckerContext,
            reporter: DiagnosticReporter,
        ) {
            element.accept(object : FirVisitorVoid() {
                override fun visitElement(element: FirElement) {
                    element.acceptChildren(this)
                }

                override fun visitWhileLoop(whileLoop: FirWhileLoop) {
                    reportMonadicBuilders(
                        whileLoop.block,
                        seenDemand = true,
                        mutableVars = mutableVars,
                        postDemandVars = postDemandVars,
                        inDynamicControlFlow = true,
                        inLoop = true,
                        context = context,
                        reporter = reporter,
                    )
                }

                override fun visitDoWhileLoop(doWhileLoop: FirDoWhileLoop) {
                    reportMonadicBuilders(
                        doWhileLoop.block,
                        seenDemand = true,
                        mutableVars = mutableVars,
                        postDemandVars = postDemandVars,
                        inDynamicControlFlow = true,
                        inLoop = true,
                        context = context,
                        reporter = reporter,
                    )
                }

                override fun visitWhenExpression(whenExpression: FirWhenExpression) {
                    val subjectDynamic = whenExpression.subjectVariable?.initializer?.let {
                        isDataDependentExpr(it, mutableVars, postDemandVars, context)
                    } ?: false
                    var anyPriorBranchDynamic = subjectDynamic
                    for (branch in whenExpression.branches) {
                        val condDynamic = anyPriorBranchDynamic ||
                            isDataDependentExpr(branch.condition, mutableVars, postDemandVars, context)
                        if (condDynamic) {
                            anyPriorBranchDynamic = true
                        }
                        reportMonadicBuilders(
                            branch.result,
                            seenDemand = seenDemand,
                            mutableVars = mutableVars,
                            postDemandVars = postDemandVars,
                            inDynamicControlFlow = inDynamicControlFlow || condDynamic,
                            inLoop = inLoop,
                            context = context,
                            reporter = reporter,
                        )
                    }
                }

                override fun visitFunctionCall(functionCall: FirFunctionCall) {
                    val sym = functionCall.calleeReference.toResolvedCallableSymbol()
                    val fq = sym?.callableId?.asSingleFqName()?.asString()
                    if (fq in nodeBuilderFqNames) {
                        val capturesDynamic = isDataDependentExpr(
                            functionCall,
                            mutableVars,
                            postDemandVars,
                            context,
                        )
                        if (inLoop || ((seenDemand || inDynamicControlFlow) && capturesDynamic)) {
                            context(context, reporter) {
                                reporter.reportOn(
                                    functionCall.source,
                                    CascadeDiagnostics.MONADIC_NODE_DECLARATION_IN_CASCADE,
                                )
                            }
                        }
                        // Do not descend into the lazy lambda body passed to cascadeValue { ... }
                        return
                    }
                    if (inDynamicControlFlow &&
                        sym != null &&
                        sym.hasAnnotation(CASCADE_ANNOTATION_CLASS_ID, context.session) &&
                        fq !in demandCallFqNames
                    ) {
                        context(context, reporter) {
                            reporter.reportOn(
                                functionCall.source,
                                CascadeDiagnostics.DYNAMIC_CASCADE_CALL_IN_TIER3,
                            )
                        }
                    }
                    super.visitFunctionCall(functionCall)
                }
            })
        }

        private fun isDataDependentExpr(
            expr: FirElement,
            mutableVars: Set<FirVariableSymbol<*>>,
            postDemandVars: Set<FirVariableSymbol<*>>,
            context: CheckerContext,
        ): Boolean {
            var dynamic = false
            expr.accept(object : FirVisitorVoid() {
                override fun visitElement(element: FirElement) {
                    if (!dynamic) element.acceptChildren(this)
                }

                override fun visitPropertyAccessExpression(propertyAccessExpression: FirPropertyAccessExpression) {
                    val sym = propertyAccessExpression.calleeReference.toResolvedVariableSymbol()
                    if (sym != null && (sym in mutableVars || sym in postDemandVars)) {
                        dynamic = true
                    }
                    super.visitPropertyAccessExpression(propertyAccessExpression)
                }

                override fun visitFunctionCall(functionCall: FirFunctionCall) {
                    if (isDemandCall(functionCall, context)) {
                        dynamic = true
                    }
                    super.visitFunctionCall(functionCall)
                }
            })
            return dynamic
        }

        private fun containsDemandCall(element: FirElement, context: CheckerContext): Boolean {
            var found = false
            element.accept(object : FirVisitorVoid() {
                override fun visitElement(element: FirElement) {
                    if (!found) element.acceptChildren(this)
                }

                override fun visitFunctionCall(functionCall: FirFunctionCall) {
                    val fq = functionCall.calleeReference.toResolvedCallableSymbol()
                        ?.callableId?.asSingleFqName()?.asString()
                    if (fq in nodeBuilderFqNames) {
                        // Static node/stream builder registration is NOT a demand suspension
                        return
                    }
                    if (isDemandCall(functionCall, context)) {
                        found = true
                        return
                    }
                    super.visitFunctionCall(functionCall)
                }
            })
            return found
        }

        private fun isDemandCall(functionCall: FirFunctionCall, context: CheckerContext): Boolean {
            val sym = functionCall.calleeReference.toResolvedCallableSymbol() ?: return false
            val fq = sym.callableId?.asSingleFqName()?.asString() ?: return false
            if (fq in nodeBuilderFqNames) return false
            if (fq in demandCallFqNames) return true
            if (sym.callableId?.callableName?.asString() == "collect") return true
            if (sym.hasAnnotation(CASCADE_ANNOTATION_CLASS_ID, context.session)) return true
            return false
        }
    }

    /**
     * Detects direct (`f -> f`) and same-file mutual (`f -> g -> f`) recursion among
     * `@Cascade` functions via 3-color DFS over the file's call graph.
     */
    object FileChecker : FirFileChecker(MppCheckerKind.Common) {
        context(context: CheckerContext, reporter: DiagnosticReporter)
        override fun check(declaration: FirFile) {
            val cascadeFns = mutableMapOf<FirNamedFunctionSymbol, FirNamedFunction>()
            declaration.accept(object : FirVisitorVoid() {
                override fun visitElement(element: FirElement) {
                    element.acceptChildren(this)
                }

                override fun visitNamedFunction(namedFunction: FirNamedFunction) {
                    if (namedFunction.hasAnnotation(CASCADE_ANNOTATION_CLASS_ID, context.session)) {
                        cascadeFns[namedFunction.symbol] = namedFunction
                    }
                    super.visitNamedFunction(namedFunction)
                }
            })
            if (cascadeFns.isEmpty()) return

            // Build adjacency list: caller -> list of (callee, callExpression)
            val edges = mutableMapOf<FirNamedFunctionSymbol, MutableList<Pair<FirNamedFunctionSymbol, FirFunctionCall>>>()
            for ((callerSym, callerFn) in cascadeFns) {
                val out = mutableListOf<Pair<FirNamedFunctionSymbol, FirFunctionCall>>()
                callerFn.body?.accept(object : FirVisitorVoid() {
                    override fun visitElement(element: FirElement) {
                        element.acceptChildren(this)
                    }

                    override fun visitNamedFunction(namedFunction: FirNamedFunction) {
                        // Local named functions are checked separately if annotated
                    }

                    override fun visitFunctionCall(functionCall: FirFunctionCall) {
                        val callee = functionCall.calleeReference.toResolvedCallableSymbol() as? FirNamedFunctionSymbol
                        if (callee != null && callee in cascadeFns) {
                            out.add(callee to functionCall)
                        }
                        super.visitFunctionCall(functionCall)
                    }
                })
                edges[callerSym] = out
            }

            // 3-color DFS: 0 = unvisited, 1 = visiting (on stack), 2 = done
            val color = mutableMapOf<FirNamedFunctionSymbol, Int>()
            val reportedCalls = mutableSetOf<FirFunctionCall>()

            fun dfs(node: FirNamedFunctionSymbol) {
                color[node] = 1
                for ((callee, callExpr) in edges[node].orEmpty()) {
                    when (color[callee] ?: 0) {
                        1 -> {
                            if (reportedCalls.add(callExpr)) {
                                reporter.reportOn(callExpr.source, CascadeDiagnostics.RECURSIVE_CASCADE_CALL)
                            }
                        }

                        0 -> dfs(callee)
                    }
                }
                color[node] = 2
            }

            for (fnSym in cascadeFns.keys) {
                if ((color[fnSym] ?: 0) == 0) {
                    dfs(fnSym)
                }
            }
        }
    }

    /**
     * Bans `::fn` callable references to `@Cascade` functions, which would otherwise
     * bypass call-graph coloring, acyclicity checks, and `$context`/`$key` lowering.
     */
    object CallableReferenceChecker : FirCallableReferenceAccessChecker(MppCheckerKind.Common) {
        context(context: CheckerContext, reporter: DiagnosticReporter)
        override fun check(expression: FirCallableReferenceAccess) {
            val target = expression.calleeReference.toResolvedCallableSymbol() ?: return
            if (target.hasAnnotation(CASCADE_ANNOTATION_CLASS_ID, context.session)) {
                reporter.reportOn(expression.source, CascadeDiagnostics.CASCADE_CALLABLE_REFERENCE_UNSUPPORTED)
            }
        }
    }
}
