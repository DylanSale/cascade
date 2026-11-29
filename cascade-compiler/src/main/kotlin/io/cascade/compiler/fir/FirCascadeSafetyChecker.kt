package io.cascade.compiler.fir

import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirTryExpressionChecker
import org.jetbrains.kotlin.fir.declarations.hasAnnotation
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirTryExpression
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirFunctionSymbol
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.coneType

/**
 * Coroutine footgun guardrails inside @Cascade functions:
 * - Bans catching Exception/Throwable/RuntimeException/IllegalStateException without rethrowing CancellationException
 * - Bans raw withTimeout in favor of withTimeoutOrNull
 * - Bans Flow.toList() in favor of awaitCollectToList()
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

    private fun isInsideCascadeFunction(context: CheckerContext): Boolean =
        context.containingDeclarations.any { decl ->
            decl is FirFunctionSymbol<*> && decl.hasAnnotation(CASCADE_ANNOTATION_CLASS_ID, context.session)
        }

    object TryChecker : FirTryExpressionChecker(MppCheckerKind.Common) {
        context(context: CheckerContext, reporter: DiagnosticReporter)
        override fun check(expression: FirTryExpression) {
            if (!isInsideCascadeFunction(context)) return

            for (catchClause in expression.catches) {
                val caughtFqName = catchClause.parameter.returnTypeRef.coneType.classId?.asFqNameString()
                if (caughtFqName in dangerousCatchTypes) {
                    reporter.reportOn(catchClause.source, CascadeDiagnostics.CANCELLATION_SWALLOWED_IN_CASCADE)
                }
            }
        }
    }

    object CallChecker : FirFunctionCallChecker(MppCheckerKind.Common) {
        context(context: CheckerContext, reporter: DiagnosticReporter)
        override fun check(expression: FirFunctionCall) {
            if (!isInsideCascadeFunction(context)) return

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
}
