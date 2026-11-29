package io.cascade.compiler.fir

import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.DeclarationCheckers
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirFileChecker
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirNamedFunctionChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.ExpressionCheckers
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirBlockChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirCallableReferenceAccessChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirTryExpressionChecker
import org.jetbrains.kotlin.fir.analysis.extensions.FirAdditionalCheckersExtension
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrar

internal class CascadeFirExtensionRegistrar : FirExtensionRegistrar() {
    override fun ExtensionRegistrarContext.configurePlugin() {
        +::CascadeFirCheckersExtension
    }
}

internal class CascadeFirCheckersExtension(session: FirSession) : FirAdditionalCheckersExtension(session) {
    override val expressionCheckers: ExpressionCheckers = object : ExpressionCheckers() {
        override val functionCallCheckers: Set<FirFunctionCallChecker> = setOf(
            FirCascadeCallChecker,
            FirCascadeSafetyChecker.CallChecker,
        )
        override val tryExpressionCheckers: Set<FirTryExpressionChecker> = setOf(
            FirCascadeSafetyChecker.TryChecker,
        )
        override val blockCheckers: Set<FirBlockChecker> = setOf(
            FirCascadeSafetyChecker.BlockChecker,
        )
        override val callableReferenceAccessCheckers: Set<FirCallableReferenceAccessChecker> = setOf(
            FirCascadeSafetyChecker.CallableReferenceChecker,
        )
    }

    override val declarationCheckers: DeclarationCheckers = object : DeclarationCheckers() {
        override val namedFunctionCheckers: Set<FirNamedFunctionChecker> = setOf(
            FirCascadeSafetyChecker.FunctionChecker,
        )
        override val fileCheckers: Set<FirFileChecker> = setOf(
            FirCascadeSafetyChecker.FileChecker,
        )
    }
}
