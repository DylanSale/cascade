package io.cascade.compiler.fir

import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
import org.jetbrains.kotlin.fir.declarations.hasAnnotation
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirFunctionSymbol
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName

internal val CASCADE_ANNOTATION_CLASS_ID = ClassId.topLevel(FqName("io.cascade.runtime.Cascade"))
internal val CASCADE_ENTRY_FQ_NAMES = setOf(
    FqName("io.cascade.runtime.cascade"),
    FqName("io.cascade.runtime.cascadeWithContext")
)

/**
 * Enforces that @Cascade functions can only be invoked from other @Cascade functions
 * or inside a `cascade { ... }` root entry block.
 */
internal object FirCascadeCallChecker : FirFunctionCallChecker(MppCheckerKind.Common) {
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirFunctionCall) {
        val calleeSymbol = expression.calleeReference.toResolvedCallableSymbol() ?: return
        if (!calleeSymbol.hasAnnotation(CASCADE_ANNOTATION_CLASS_ID, context.session)) return

        val isInsideCascade = context.containingDeclarations.any { decl ->
            decl is FirFunctionSymbol<*> && decl.hasAnnotation(CASCADE_ANNOTATION_CLASS_ID, context.session)
        } || context.callsOrAssignments.any { call ->
            (call as? FirFunctionCall)
                ?.calleeReference
                ?.toResolvedCallableSymbol()
                ?.callableId
                ?.asSingleFqName() in CASCADE_ENTRY_FQ_NAMES
        }

        if (!isInsideCascade) {
            reporter.reportOn(expression.source, CascadeDiagnostics.CASCADE_CALL_OUTSIDE_CONTEXT)
        }
    }
}
