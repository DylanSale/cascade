package io.cascade.compiler.fir

import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirNamedFunctionChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirTryExpressionChecker
import org.jetbrains.kotlin.fir.declarations.FirNamedFunction
import org.jetbrains.kotlin.fir.declarations.hasAnnotation
import org.jetbrains.kotlin.fir.declarations.utils.isSuspend
import org.jetbrains.kotlin.fir.expressions.FirBlock
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirThrowExpression
import org.jetbrains.kotlin.fir.expressions.FirTryExpression
import org.jetbrains.kotlin.fir.expressions.FirTypeOperatorCall
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.coneType
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid
import org.jetbrains.kotlin.name.StandardClassIds

/**
 * Coroutine footgun & signature guardrails inside @Cascade functions and `cascade { ... }` lambdas:
 * - Bans catching Exception/Throwable/RuntimeException/IllegalStateException without rethrowing CancellationException
 * - Bans raw withTimeout in favor of withTimeoutOrNull
 * - Bans Flow.toList() in favor of collectToList()
 * - Requires `@Cascade` functions to be `suspend`
 * - Requires `@BatchGroup` functions to have `@Cascade` and shape `suspend fun(List<K>): Map<K, V>`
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
        "kotlin.RuntimeException"
    )

    private val cancellationExceptionNames = setOf(
        "kotlin.coroutines.cancellation.CancellationException",
        "kotlinx.coroutines.CancellationException",
        "java.util.concurrent.CancellationException"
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

    object CallChecker : FirFunctionCallChecker(MppCheckerKind.Common) {
        context(context: CheckerContext, reporter: DiagnosticReporter)
        override fun check(expression: FirFunctionCall) {
            if (!isInsideCascadeContext(context)) return

            val callableId = expression.calleeReference.toResolvedCallableSymbol()?.callableId ?: return
            val fqName = callableId.asSingleFqName().asString()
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

            if (hasCascade && !declaration.isSuspend) {
                reporter.reportOn(declaration.source, CascadeDiagnostics.CASCADE_MUST_BE_SUSPEND)
            }

            if (hasBatchGroup) {
                val singleListParam = declaration.valueParameters.size == 1 &&
                    declaration.valueParameters[0].returnTypeRef.coneType.classId == StandardClassIds.List
                val returnsMap = declaration.returnTypeRef.coneType.classId == StandardClassIds.Map
                if (!hasCascade || !singleListParam || !returnsMap) {
                    reporter.reportOn(declaration.source, CascadeDiagnostics.INVALID_BATCH_GROUP_SIGNATURE)
                }
            }
        }
    }
}
