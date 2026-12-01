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
import org.jetbrains.kotlin.fir.declarations.FirNamedFunction
import org.jetbrains.kotlin.fir.declarations.hasAnnotation
import org.jetbrains.kotlin.fir.declarations.utils.isSuspend
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirReturnExpression
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirAnonymousFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirFunctionSymbol
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.coneType
import org.jetbrains.kotlin.fir.types.customAnnotations
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName

internal val CASCADE_ANNOTATION_CLASS_ID = ClassId.topLevel(FqName("com.mindphunk.cascade.runtime.Cascade"))
internal val CASCADE_LEAF_FQ_NAME = FqName("com.mindphunk.cascade.runtime.cascadeLeaf")
internal val CASCADE_MAP_FQ_NAME = FqName("com.mindphunk.cascade.runtime.cascadeMap")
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
    if (this is org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol) {
        val overridden = with(context) { directOverriddenFunctionsSafe() }
        if (overridden.any { it.hasTransitiveCascadeAnnotation(context, visited) }) return true
    }
    return false
}

/**
 * Returns true if the current FIR checker position is inside:
 * - a `@Cascade` function (or transitive override / implicit `= cascadeLeaf { ... }` function),
 * - an anonymous lambda whose parameter/function type is annotated with `@Cascade`
 *   (including `cascade { ... }`, `cascadeProfiled { ... }`, and `cascadeMap { ... }`).
 *
 * Non-lambda arguments of `cascade(...)` (such as `stallThresholdMs = ...`) are NOT inside
 * Cascade context.
 */
@OptIn(SymbolInternals::class)
internal fun isInsideCascadeContext(context: CheckerContext, currentCall: FirFunctionCall? = null): Boolean {
    val inAnnotatedDecl = context.containingDeclarations.any { decl ->
        when (decl) {
            is FirAnonymousFunctionSymbol -> {
                decl.hasAnnotation(CASCADE_ANNOTATION_CLASS_ID, context.session) ||
                    decl.fir.typeRef.coneType.customAnnotations.any {
                        it.annotationTypeRef.coneType.classId == CASCADE_ANNOTATION_CLASS_ID
                    }
            }

            is FirFunctionSymbol<*> -> decl.hasTransitiveCascadeAnnotation(context) || decl.isImplicitCascadeLeaf()

            else -> false
        }
    }
    if (inAnnotatedDecl) return true

    // Fallback: check whether an enclosing anonymous lambda is passed as a @Cascade-typed parameter
    // (never treat non-lambda arguments like `stallThresholdMs = ...` as Cascade context).
    val enclosingLambdas = context.containingDeclarations
        .filterIsInstance<FirAnonymousFunctionSymbol>()
        .map { it.fir }
        .toSet()
    if (enclosingLambdas.isEmpty()) return false

    return context.callsOrAssignments.any { call ->
        val fnCall = call as? FirFunctionCall ?: return@any false
        if (fnCall === currentCall) return@any false
        val callee = fnCall.calleeReference.toResolvedCallableSymbol() ?: return@any false
        val isEntry = callee.callableId?.asSingleFqName() in CASCADE_ENTRY_FQ_NAMES
        val hasCascadeLambdaParam = isEntry || (callee as? FirFunctionSymbol<*>)?.valueParameterSymbols?.any { param ->
            param.resolvedReturnTypeRef.coneType.customAnnotations.any {
                it.annotationTypeRef.coneType.classId == CASCADE_ANNOTATION_CLASS_ID
            }
        } == true
        if (!hasCascadeLambdaParam) return@any false
        fnCall.argumentList.arguments.any { arg ->
            val unwrapped = (arg as? org.jetbrains.kotlin.fir.expressions.FirNamedArgumentExpression)?.expression ?: arg
            val anon = (unwrapped as? org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression)?.anonymousFunction
            anon != null && anon in enclosingLambdas
        }
    }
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
