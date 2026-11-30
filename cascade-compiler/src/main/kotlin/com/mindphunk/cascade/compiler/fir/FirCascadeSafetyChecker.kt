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
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirCallableReferenceAccessChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirTryExpressionChecker
import org.jetbrains.kotlin.fir.declarations.FirFile
import org.jetbrains.kotlin.fir.declarations.FirNamedFunction
import org.jetbrains.kotlin.fir.declarations.hasAnnotation
import org.jetbrains.kotlin.fir.declarations.utils.isSuspend
import org.jetbrains.kotlin.fir.declarations.utils.visibility
import org.jetbrains.kotlin.fir.expressions.FirCallableReferenceAccess
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirThrowExpression
import org.jetbrains.kotlin.fir.expressions.FirTryExpression
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.coneType
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid

/**
 * Compile-time safety checkers for pure non-suspending `@Cascade` DAGs:
 * - Forbids `suspend` on `@Cascade` functions (`CASCADE_CANNOT_BE_SUSPEND`).
 * - Enforces expression-body-only `= cascadeLeaf { ... }` and explicit `@Cascade` on public leaves.
 * - Forbids direct and mutual recursion among `@Cascade` functions (acyclic DAG invariant).
 * - Forbids callable references (`::fn`) to `@Cascade` functions.
 * - Preserves structured-concurrency lints (cancellation swallowing, raw `withTimeout`, `Flow.toList`)
 *   inside `cascadeLeaf { ... }` suspend lambdas.
 */
internal object FirCascadeSafetyChecker {

    private val broadCatchFqNames = setOf(
        "kotlin.Throwable",
        "kotlin.Exception",
        "kotlin.RuntimeException",
        "kotlin.IllegalStateException",
        "java.lang.Throwable",
        "java.lang.Exception",
        "java.lang.RuntimeException",
        "java.lang.IllegalStateException",
    )

    private val cancellationFqNames = setOf(
        "kotlinx.coroutines.CancellationException",
        "kotlin.coroutines.cancellation.CancellationException",
        "java.util.concurrent.CancellationException",
    )

    object TryChecker : FirTryExpressionChecker(MppCheckerKind.Common) {
        context(context: CheckerContext, reporter: DiagnosticReporter)
        override fun check(expression: FirTryExpression) {
            if (!isInsideCascadeContext(context)) return

            var handledCancellationBefore = false
            for (catchClause in expression.catches) {
                val caughtFqName = catchClause.parameter.returnTypeRef.coneType.classId?.asSingleFqName()?.asString()
                if (caughtFqName in cancellationFqNames) {
                    handledCancellationBefore = true
                    continue
                }
                if (caughtFqName in broadCatchFqNames && !handledCancellationBefore) {
                    if (!containsRethrowOfCancellation(catchClause.block)) {
                        reporter.reportOn(catchClause.source, CascadeDiagnostics.CANCELLATION_SWALLOWED_IN_CASCADE)
                    }
                }
            }
        }

        private fun containsRethrowOfCancellation(element: FirElement): Boolean {
            var hasThrow = false
            element.accept(object : FirVisitorVoid() {
                override fun visitElement(element: FirElement) {
                    if (!hasThrow) element.acceptChildren(this)
                }

                override fun visitThrowExpression(throwExpression: FirThrowExpression) {
                    hasThrow = true
                }
            })
            return hasThrow
        }
    }

    @OptIn(SymbolInternals::class)
    object CallChecker : FirFunctionCallChecker(MppCheckerKind.Common) {
        context(context: CheckerContext, reporter: DiagnosticReporter)
        override fun check(expression: FirFunctionCall) {
            val callableId = expression.calleeReference.toResolvedCallableSymbol()?.callableId ?: return
            val fqName = callableId.asSingleFqName().asString()

            if (fqName == CASCADE_LEAF_FQ_NAME.asString()) {
                val nearestFn = context.containingDeclarations.lastOrNull()
                val enclosingNamed = (nearestFn as? FirNamedFunctionSymbol)?.fir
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

            if (hasCascade && declaration.isSuspend) {
                reporter.reportOn(declaration.source, CascadeDiagnostics.CASCADE_CANNOT_BE_SUSPEND)
            }

            if (declaration.isCascadeLeafFunction() && !hasCascade) {
                val vis = declaration.visibility
                if (vis == Visibilities.Public || vis == Visibilities.Protected) {
                    reporter.reportOn(declaration.source, CascadeDiagnostics.PUBLIC_CASCADE_LEAF_REQUIRES_ANNOTATION)
                }
            }
        }
    }

    /**
     * Detects direct (`f -> f`) and same-file mutual (`f -> g -> f`) recursion among
     * `@Cascade` and implicit `= cascadeLeaf { ... }` functions via 3-color DFS.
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
                    if (namedFunction.hasAnnotation(CASCADE_ANNOTATION_CLASS_ID, context.session) ||
                        namedFunction.isCascadeLeafFunction()
                    ) {
                        cascadeFns[namedFunction.symbol] = namedFunction
                    }
                    super.visitNamedFunction(namedFunction)
                }
            })
            if (cascadeFns.isEmpty()) return

            val edges = mutableMapOf<FirNamedFunctionSymbol, MutableList<Pair<FirNamedFunctionSymbol, FirFunctionCall>>>()
            for ((sym, fn) in cascadeFns) {
                val calls = mutableListOf<Pair<FirNamedFunctionSymbol, FirFunctionCall>>()
                fn.body?.accept(object : FirVisitorVoid() {
                    override fun visitElement(element: FirElement) {
                        element.acceptChildren(this)
                    }

                    override fun visitNamedFunction(namedFunction: FirNamedFunction) {
                        // Local nested functions are analyzed as separate nodes
                    }

                    override fun visitFunctionCall(functionCall: FirFunctionCall) {
                        val target = functionCall.calleeReference.toResolvedCallableSymbol() as? FirNamedFunctionSymbol
                        if (target != null && target in cascadeFns) {
                            calls.add(target to functionCall)
                        }
                        super.visitFunctionCall(functionCall)
                    }
                })
                edges[sym] = calls
            }

            val color = mutableMapOf<FirNamedFunctionSymbol, Int>()
            val reportedCalls = mutableSetOf<FirFunctionCall>()

            fun dfs(node: FirNamedFunctionSymbol) {
                color[node] = 1
                for ((target, call) in edges[node].orEmpty()) {
                    when (color[target] ?: 0) {
                        1 -> {
                            if (reportedCalls.add(call)) {
                                reporter.reportOn(call.source, CascadeDiagnostics.RECURSIVE_CASCADE_CALL)
                            }
                        }

                        0 -> dfs(target)
                    }
                }
                color[node] = 2
            }

            for (sym in cascadeFns.keys) {
                if ((color[sym] ?: 0) == 0) {
                    dfs(sym)
                }
            }
        }
    }

    object CallableReferenceChecker : FirCallableReferenceAccessChecker(MppCheckerKind.Common) {
        context(context: CheckerContext, reporter: DiagnosticReporter)
        override fun check(expression: FirCallableReferenceAccess) {
            val target = expression.calleeReference.toResolvedCallableSymbol() ?: return
            val isCascadeTarget = target.hasAnnotation(CASCADE_ANNOTATION_CLASS_ID, context.session) ||
                (target is FirFunctionSymbol<*> && target.isImplicitCascadeLeaf())
            if (isCascadeTarget) {
                reporter.reportOn(expression.source, CascadeDiagnostics.CASCADE_CALLABLE_REFERENCE_UNSUPPORTED)
            }
        }
    }
}
