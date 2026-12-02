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

import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.directOverriddenFunctionsSafe
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
import org.jetbrains.kotlin.fir.declarations.FirAnonymousFunction
import org.jetbrains.kotlin.fir.declarations.FirNamedFunction
import org.jetbrains.kotlin.fir.declarations.InlineStatus
import org.jetbrains.kotlin.fir.declarations.hasAnnotation
import org.jetbrains.kotlin.fir.declarations.utils.isSuspend
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirNamedArgumentExpression
import org.jetbrains.kotlin.fir.expressions.FirReturnExpression
import org.jetbrains.kotlin.fir.expressions.resolvedArgumentMapping
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirAnonymousFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirClassLikeSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.coneType
import org.jetbrains.kotlin.fir.types.customAnnotations
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName

internal val CASCADE_ANNOTATION_CLASS_ID = ClassId.topLevel(FqName("com.mindphunk.cascade.runtime.Cascade"))
internal val CASCADE_LEAF_FQ_NAME = FqName("com.mindphunk.cascade.runtime.cascadeLeaf")
internal val CASCADE_MAP_FQ_NAME = FqName("com.mindphunk.cascade.runtime.cascadeMap")
internal val RANDOM_ACCESS_STREAM_FQ_NAME = FqName("com.mindphunk.cascade.runtime.randomAccessStream")
internal val CASCADE_ENTRY_FQ_NAMES = setOf(
    FqName("com.mindphunk.cascade.runtime.cascade"),
    FqName("com.mindphunk.cascade.runtime.cascadeProfiled"),
)

internal fun FirNamedFunction.cascadeLeafBodyCall(): FirFunctionCall? {
    if (isSuspend) return null
    val block = body ?: return null
    if (block.statements.size != 1) return null
    val ret = block.statements.single() as? FirReturnExpression ?: return null
    val call = ret.result as? FirFunctionCall ?: return null
    val fq = call.calleeReference.toResolvedCallableSymbol()?.callableId?.asSingleFqName()
    return if (fq == CASCADE_LEAF_FQ_NAME) call else null
}

internal fun FirNamedFunction.isCascadeLeafFunction(): Boolean = cascadeLeafBodyCall() != null

@OptIn(SymbolInternals::class)
internal fun FirFunctionSymbol<*>.isImplicitCascadeLeaf(): Boolean {
    val fn = fir as? FirNamedFunction ?: return false
    return fn.isCascadeLeafFunction()
}

@OptIn(SymbolInternals::class)
internal fun FirFunctionSymbol<*>.hasTransitiveCascadeAnnotation(
    context: CheckerContext,
    visited: MutableSet<FirFunctionSymbol<*>> = mutableSetOf(),
): Boolean {
    if (!visited.add(this)) return false
    if (hasAnnotation(CASCADE_ANNOTATION_CLASS_ID, context.session)) return true
    if (this is FirNamedFunctionSymbol) {
        val overridden = with(context) { directOverriddenFunctionsSafe() }
        if (overridden.any { it.hasTransitiveCascadeAnnotation(context, visited) }) return true
    }
    return false
}

@OptIn(SymbolInternals::class)
internal fun isLambdaPassedToCascadeLeaf(
    anonFn: FirAnonymousFunction,
    context: CheckerContext,
    currentCall: FirFunctionCall? = null,
): Boolean {
    for (call in context.callsOrAssignments) {
        val fnCall = call as? FirFunctionCall ?: continue
        if (fnCall === currentCall) continue
        val callee = fnCall.calleeReference.toResolvedCallableSymbol() ?: continue
        val calleeFq = callee.callableId?.asSingleFqName()
        if (calleeFq != CASCADE_LEAF_FQ_NAME) continue
        val mapping = fnCall.resolvedArgumentMapping ?: continue
        for ((argExpr, param) in mapping) {
            val unwrapped = (argExpr as? FirNamedArgumentExpression)?.expression ?: argExpr
            val argAnon = (unwrapped as? FirAnonymousFunctionExpression)?.anonymousFunction
            if (argAnon === anonFn && param.name.asString() == "block") {
                return true
            }
        }
    }
    return false
}

@OptIn(SymbolInternals::class)
private fun isLambdaPassedToCascadeOrLeafParam(
    anonFn: FirAnonymousFunction,
    context: CheckerContext,
    currentCall: FirFunctionCall?,
): Boolean {
    if (isLambdaPassedToCascadeLeaf(anonFn, context, currentCall)) return true
    for (call in context.callsOrAssignments) {
        val fnCall = call as? FirFunctionCall ?: continue
        if (fnCall === currentCall) continue
        val callee = fnCall.calleeReference.toResolvedCallableSymbol() ?: continue
        val calleeFq = callee.callableId?.asSingleFqName()
        val mapping = fnCall.resolvedArgumentMapping
        if (mapping != null) {
            for ((argExpr, param) in mapping) {
                val unwrapped = (argExpr as? FirNamedArgumentExpression)?.expression ?: argExpr
                val argAnon = (unwrapped as? FirAnonymousFunctionExpression)?.anonymousFunction
                if (argAnon === anonFn) {
                    if (calleeFq in CASCADE_ENTRY_FQ_NAMES && param.name.asString() == "block") return true
                    val hasCascadeParamAnnotation = param.returnTypeRef.coneType.customAnnotations.any {
                        it.annotationTypeRef.coneType.classId == CASCADE_ANNOTATION_CLASS_ID
                    }
                    if (hasCascadeParamAnnotation) return true
                    return false
                }
            }
        }
    }
    return false
}

/**
 * Returns true if the current FIR checker position is inside:
 * - a `@Cascade` function (or transitive override / implicit `= cascadeLeaf { ... }` function),
 * - an anonymous lambda whose parameter/function type is annotated with `@Cascade`
 *   (including `cascade { ... }`, `cascadeProfiled { ... }`, `cascadeMap { ... }`), or
 * - a `cascadeLeaf { ... }` lambda,
 * walking innermost-outward and only stepping through `InlineStatus.Inline` lambdas (never crossing
 * local classes, non-`@Cascade` named functions, or non-inline / non-`@Cascade` lambdas).
 */
@OptIn(SymbolInternals::class)
internal fun isInsideCascadeContext(context: CheckerContext, currentCall: FirFunctionCall? = null): Boolean {
    val decls = context.containingDeclarations
    for (i in decls.lastIndex downTo 0) {
        when (val decl = decls[i]) {
            is FirAnonymousFunctionSymbol -> {
                val anonFn = decl.fir
                val isDirectCascadeLambda =
                    decl.hasAnnotation(CASCADE_ANNOTATION_CLASS_ID, context.session) ||
                        anonFn.typeRef.coneType.customAnnotations.any {
                            it.annotationTypeRef.coneType.classId == CASCADE_ANNOTATION_CLASS_ID
                        } ||
                        isLambdaPassedToCascadeOrLeafParam(anonFn, context, currentCall)
                if (isDirectCascadeLambda) return true
                if (anonFn.inlineStatus == InlineStatus.Inline) {
                    continue
                }
                return false
            }

            is FirNamedFunctionSymbol -> {
                return decl.hasTransitiveCascadeAnnotation(context) || decl.isImplicitCascadeLeaf()
            }

            is FirClassLikeSymbol<*> -> {
                return false
            }

            else -> {
                // Local property / initializer inside enclosing scope: continue walking outward.
            }
        }
    }
    return false
}

/**
 * Enforces that @Cascade functions can only be invoked from other @Cascade functions,
 * inside a `cascade { ... }` / `cascadeProfiled { ... }` root entry block, or inside a
 * custom `@Cascade` lambda helper.
 */
internal object FirCascadeCallChecker : FirFunctionCallChecker(MppCheckerKind.Common) {
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirFunctionCall) {
        val calleeSymbol = expression.calleeReference.toResolvedCallableSymbol() ?: return
        val isCascadeTarget = calleeSymbol.hasAnnotation(CASCADE_ANNOTATION_CLASS_ID, context.session) ||
            (calleeSymbol is FirFunctionSymbol<*> && (calleeSymbol.hasTransitiveCascadeAnnotation(context) || calleeSymbol.isImplicitCascadeLeaf()))
        if (!isCascadeTarget) return

        if (!isInsideCascadeContext(context, expression)) {
            reporter.reportOn(expression.source, CascadeDiagnostics.CASCADE_CALL_OUTSIDE_CONTEXT)
        }
    }
}
