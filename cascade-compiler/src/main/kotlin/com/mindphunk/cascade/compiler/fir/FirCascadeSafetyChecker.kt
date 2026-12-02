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
import org.jetbrains.kotlin.fir.analysis.checkers.directOverriddenFunctionsSafe
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirCallableReferenceAccessChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirTryExpressionChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirVariableAssignmentChecker
import org.jetbrains.kotlin.fir.declarations.FirAnonymousFunction
import org.jetbrains.kotlin.fir.declarations.FirClass
import org.jetbrains.kotlin.fir.declarations.FirFile
import org.jetbrains.kotlin.fir.declarations.FirNamedFunction
import org.jetbrains.kotlin.fir.declarations.hasAnnotation
import org.jetbrains.kotlin.fir.declarations.utils.isInline
import org.jetbrains.kotlin.fir.declarations.utils.isOverride
import org.jetbrains.kotlin.fir.declarations.utils.isSuspend
import org.jetbrains.kotlin.fir.declarations.utils.visibility
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirCallableReferenceAccess
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.FirNamedArgumentExpression
import org.jetbrains.kotlin.fir.expressions.FirThrowExpression
import org.jetbrains.kotlin.fir.expressions.FirTryExpression
import org.jetbrains.kotlin.fir.expressions.FirVariableAssignment
import org.jetbrains.kotlin.fir.expressions.FirWhenExpression
import org.jetbrains.kotlin.fir.expressions.arguments
import org.jetbrains.kotlin.fir.expressions.resolvedArgumentMapping
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.resolve.fullyExpandedType
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirAnonymousFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.coneType
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid

/**
 * Compile-time safety checkers for pure non-suspending `@Cascade` DAGs:
 * - Forbids `suspend` on `@Cascade` functions and overrides (`CASCADE_CANNOT_BE_SUSPEND`).
 * - Enforces expression-body-only `= cascadeLeaf { ... }` and explicit `@Cascade` on public/protected/internal leaves.
 * - Requires direct lambda literals for `cascade { ... }`, `cascadeProfiled { ... }`, and `cascadeMap { ... }`.
 * - Forbids mutable `var` reassignment inside pure `@Cascade` DAG wiring (allowed inside `cascadeLeaf { ... }`).
 * - Forbids direct and mutual recursion among `@Cascade` functions (acyclic DAG invariant).
 * - Forbids callable references (`::fn`) to `@Cascade` functions (including transitive overrides).
 * - Forbids `@Cascade` override of non-`@Cascade` base methods, `vararg`, and `inline` `@Cascade` functions.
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
                val expandedType = catchClause.parameter.returnTypeRef.coneType.fullyExpandedType()
                val caughtFqName = expandedType.classId?.asSingleFqName()?.asString()
                if (caughtFqName in cancellationFqNames) {
                    if (containsRethrowOfCancellation(catchClause.block, catchClause.parameter.symbol)) {
                        handledCancellationBefore = true
                    } else {
                        reporter.reportOn(catchClause.source, CascadeDiagnostics.CANCELLATION_SWALLOWED_IN_CASCADE)
                    }
                    continue
                }
                if (caughtFqName in broadCatchFqNames && !handledCancellationBefore) {
                    if (!containsRethrowOfCancellation(catchClause.block, catchClause.parameter.symbol)) {
                        reporter.reportOn(catchClause.source, CascadeDiagnostics.CANCELLATION_SWALLOWED_IN_CASCADE)
                    }
                }
            }
        }

        private fun containsRethrowOfCancellation(
            element: FirElement,
            caughtParamSymbol: org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol,
        ): Boolean {
            var rethrowsCaughtParam = false
            element.accept(object : FirVisitorVoid() {
                override fun visitElement(element: FirElement) {
                    if (!rethrowsCaughtParam) element.acceptChildren(this)
                }

                override fun visitAnonymousFunction(anonymousFunction: FirAnonymousFunction) {
                    // Do not treat `throw e` inside a nested lambda as rethrowing from the catch block.
                }

                override fun visitNamedFunction(namedFunction: FirNamedFunction) {
                    // Do not descend into local functions.
                }

                override fun visitClass(klass: FirClass) {
                    // Do not descend into local classes/objects.
                }

                override fun visitWhenExpression(whenExpression: FirWhenExpression) {
                    if (rethrowsCaughtParam) return
                    whenExpression.subjectVariable?.accept(this)
                    for (branch in whenExpression.branches) {
                        val cond = branch.condition
                        if (cond is FirLiteralExpression && cond.value == false) {
                            continue
                        }
                        branch.accept(this)
                        if (rethrowsCaughtParam) return
                    }
                }

                override fun visitThrowExpression(throwExpression: FirThrowExpression) {
                    val rawThrown = throwExpression.exception
                    val thrown = (rawThrown as? org.jetbrains.kotlin.fir.expressions.FirSmartCastExpression)
                        ?.originalExpression ?: rawThrown
                    val thrownRef = (thrown as? org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression)
                        ?.calleeReference
                        ?.toResolvedCallableSymbol()
                    if (thrownRef == caughtParamSymbol) {
                        rethrowsCaughtParam = true
                    }
                    if (!rethrowsCaughtParam) {
                        super.visitThrowExpression(throwExpression)
                    }
                }
            })
            return rethrowsCaughtParam
        }
    }

    @OptIn(SymbolInternals::class)
    object CallChecker : FirFunctionCallChecker(MppCheckerKind.Common) {
        context(context: CheckerContext, reporter: DiagnosticReporter)
        override fun check(expression: FirFunctionCall) {
            val callableId = expression.calleeReference.toResolvedCallableSymbol()?.callableId ?: return
            val fq = callableId.asSingleFqName()
            val fqName = fq.asString()

            if (fq == CASCADE_LEAF_FQ_NAME) {
                val nearestFn = context.containingDeclarations.lastOrNull()
                val enclosingNamed = (nearestFn as? FirNamedFunctionSymbol)?.fir
                val isTopLevelExpressionBody = enclosingNamed != null && enclosingNamed.cascadeLeafBodyCall() === expression
                if (!isTopLevelExpressionBody) {
                    reporter.reportOn(expression.source, CascadeDiagnostics.CASCADE_LEAF_MUST_BE_EXPRESSION_BODY)
                }
                return
            }

            if (fq in CASCADE_ENTRY_FQ_NAMES || fq == CASCADE_MAP_FQ_NAME || fq == RANDOM_ACCESS_STREAM_FQ_NAME) {
                val expectedParamName = when (fq) {
                    CASCADE_MAP_FQ_NAME -> "transform"
                    RANDOM_ACCESS_STREAM_FQ_NAME -> "fetch"
                    else -> "block"
                }
                val mappedTarget = expression.resolvedArgumentMapping?.entries?.firstOrNull { (_, param) ->
                    param.name.asString() == expectedParamName
                }?.key
                val namedTarget = expression.argumentList.arguments.firstOrNull { arg ->
                    (arg as? FirNamedArgumentExpression)?.name?.asString() == expectedParamName
                }
                val targetArg = mappedTarget ?: namedTarget ?: expression.arguments.lastOrNull()
                val unwrappedArg = (targetArg as? FirNamedArgumentExpression)?.expression ?: targetArg
                if (unwrappedArg !is FirAnonymousFunctionExpression) {
                    reporter.reportOn(expression.source, CascadeDiagnostics.CASCADE_LAMBDA_LITERAL_REQUIRED)
                }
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
            val hasDirectCascade = declaration.hasAnnotation(CASCADE_ANNOTATION_CLASS_ID, context.session)
            val overridesCascade = declaration.symbol.hasTransitiveCascadeAnnotation(context)
            val isCascadeFn = hasDirectCascade || overridesCascade || declaration.isCascadeLeafFunction()

            if ((hasDirectCascade || overridesCascade) && declaration.isSuspend) {
                reporter.reportOn(declaration.source, CascadeDiagnostics.CASCADE_CANNOT_BE_SUSPEND)
            }

            if (hasDirectCascade && declaration.isOverride) {
                val overridden = with(context) { declaration.symbol.directOverriddenFunctionsSafe() }
                if (overridden.isNotEmpty() && overridden.none { it.hasTransitiveCascadeAnnotation(context) }) {
                    reporter.reportOn(declaration.source, CascadeDiagnostics.CASCADE_OVERRIDE_MISMATCH)
                }
            }

            if (isCascadeFn && declaration.valueParameters.any { it.isVararg }) {
                reporter.reportOn(declaration.source, CascadeDiagnostics.CASCADE_VARARG_UNSUPPORTED)
            }

            if (isCascadeFn && declaration.isInline) {
                reporter.reportOn(declaration.source, CascadeDiagnostics.CASCADE_INLINE_UNSUPPORTED)
            }

            if (declaration.isCascadeLeafFunction() && !hasDirectCascade) {
                val vis = declaration.visibility
                if (vis == Visibilities.Public || vis == Visibilities.Protected || vis == Visibilities.Internal) {
                    reporter.reportOn(declaration.source, CascadeDiagnostics.PUBLIC_CASCADE_LEAF_REQUIRES_ANNOTATION)
                }
            }
        }
    }

    /**
     * Forbids mutable `var` reassignment inside pure `@Cascade` DAG wiring (allowed inside
     * `cascadeLeaf { ... }` suspend lambdas where imperative I/O lives).
     */
    @OptIn(SymbolInternals::class)
    object AssignmentChecker : FirVariableAssignmentChecker(MppCheckerKind.Common) {
        context(context: CheckerContext, reporter: DiagnosticReporter)
        override fun check(expression: FirVariableAssignment) {
            if (!isInsideCascadeContext(context)) return
            // Allow imperative local `var` mutation inside `cascadeLeaf { ... }` suspend lambdas
            val inSuspendLeafLambda = context.containingDeclarations.any { decl ->
                decl is FirAnonymousFunctionSymbol &&
                    (decl.fir.isSuspend || isLambdaPassedToCascadeLeaf(decl.fir, context))
            }
            if (inSuspendLeafLambda) return
            reporter.reportOn(expression.source, CascadeDiagnostics.CASCADE_MUTABLE_VAR_UNSUPPORTED)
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
                (target is FirFunctionSymbol<*> && (target.hasTransitiveCascadeAnnotation(context) || target.isImplicitCascadeLeaf()))
            if (isCascadeTarget) {
                reporter.reportOn(expression.source, CascadeDiagnostics.CASCADE_CALLABLE_REFERENCE_UNSUPPORTED)
            }
        }
    }
}
