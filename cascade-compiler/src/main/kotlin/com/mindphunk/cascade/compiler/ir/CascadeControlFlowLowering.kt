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
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.declarations.impl.IrVariableImpl
import org.jetbrains.kotlin.ir.expressions.IrBlock
import org.jetbrains.kotlin.ir.expressions.IrBranch
import org.jetbrains.kotlin.ir.expressions.IrCatch
import org.jetbrains.kotlin.ir.expressions.IrComposite
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrThrow
import org.jetbrains.kotlin.ir.expressions.IrTry
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.expressions.impl.IrBlockImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrBranchImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrCatchImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrElseBranchImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrReturnImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrThrowImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrTryImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrTypeOperatorCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrWhenImpl
import org.jetbrains.kotlin.ir.symbols.IrFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.symbols.impl.IrVariableSymbolImpl
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.makeNullable
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.patchDeclarationParents
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.name.Name

@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class CascadeControlFlowLowering(
    private val symbols: CascadeIrSymbols,
    private val builders: CascadeIrBuilders,
    private val lowering: CascadePureDagLowering,
) {
    private val pluginContext get() = symbols.pluginContext

    fun containsReturnFor(element: IrElement, target: IrFunctionSymbol): Boolean {
        if (element is IrReturn && element.returnTargetSymbol == target) return true
        var found = false
        element.acceptChildrenVoid(object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                if (!found) element.acceptChildrenVoid(this)
            }

            override fun visitReturn(expression: IrReturn) {
                if (expression.returnTargetSymbol == target) {
                    found = true
                    return
                }
                super.visitReturn(expression)
            }
        })
        return found
    }

    private fun unconditionallyReturns(element: IrElement, target: IrFunctionSymbol): Boolean = when (element) {
        is IrReturn -> element.returnTargetSymbol == target

        is IrThrow -> true

        is IrBlock -> element.statements.any { unconditionallyReturns(it, target) }

        is IrComposite -> element.statements.any { unconditionallyReturns(it, target) }

        is IrWhen -> {
            val hasElse = element.branches.any { b -> b.condition is IrConst && (b.condition as IrConst).value == true }
            hasElse && element.branches.all { unconditionallyReturns(it.result, target) }
        }

        is IrTry -> unconditionallyReturns(element.tryResult, target) &&
            element.catches.all { unconditionallyReturns(it.result, target) }

        else -> false
    }

    private fun buildTailExpr(
        restStmts: List<IrStatement>,
        enclosingFunction: IrFunction,
        expectedReturnInnerType: IrType,
    ): IrExpression {
        val copied = restStmts.map { it.deepCopyWithSymbols(enclosingFunction) }
        return convertStatementListWithTail(
            stmts = copied,
            restStmts = emptyList(),
            enclosingFunction = enclosingFunction,
            expectedReturnInnerType = expectedReturnInnerType,
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            origin = null,
        )
    }

    private fun unwrapUnitCoercionControlFlow(st: IrStatement): IrStatement = if (st is org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall &&
        st.operator == IrTypeOperator.IMPLICIT_COERCION_TO_UNIT &&
        (st.argument is IrWhen || st.argument is IrTry)
    ) {
        st.argument
    } else {
        st
    }

    private fun convertStatementListWithTail(
        stmts: List<IrStatement>,
        restStmts: List<IrStatement>,
        enclosingFunction: IrFunction,
        expectedReturnInnerType: IrType,
        startOffset: Int,
        endOffset: Int,
        origin: org.jetbrains.kotlin.ir.expressions.IrStatementOrigin?,
    ): IrExpression {
        val targetSym = enclosingFunction.symbol
        val prefix = mutableListOf<IrStatement>()
        for (i in stmts.indices) {
            val st = unwrapUnitCoercionControlFlow(stmts[i])
            val remaining = stmts.subList(i + 1, stmts.size) + restStmts
            when {
                st is IrReturn && st.returnTargetSymbol == targetSym -> {
                    return if (prefix.isEmpty()) {
                        st.value
                    } else {
                        IrBlockImpl(startOffset, endOffset, expectedReturnInnerType, origin, prefix + st.value)
                    }
                }

                st is IrWhen && containsReturnFor(st, targetSym) -> {
                    val converted = convertEarlyReturnWhenToExpression(st, remaining, enclosingFunction, expectedReturnInnerType)
                    return if (prefix.isEmpty()) {
                        converted
                    } else {
                        IrBlockImpl(startOffset, endOffset, expectedReturnInnerType, origin, prefix + converted)
                    }
                }

                st is IrTry && containsReturnFor(st, targetSym) -> {
                    val converted = convertReturnTryToExpression(st, remaining, enclosingFunction, expectedReturnInnerType)
                    return if (prefix.isEmpty()) {
                        converted
                    } else {
                        IrBlockImpl(startOffset, endOffset, expectedReturnInnerType, origin, prefix + converted)
                    }
                }

                else -> prefix.add(st)
            }
        }
        if (restStmts.isNotEmpty() && prefix.none { unconditionallyReturns(it, targetSym) }) {
            val tailExpr = buildTailExpr(restStmts, enclosingFunction, expectedReturnInnerType)
            return IrBlockImpl(startOffset, endOffset, expectedReturnInnerType, origin, prefix + tailExpr)
        }
        return if (prefix.size == 1 && prefix[0] is IrExpression) {
            prefix[0] as IrExpression
        } else {
            IrBlockImpl(startOffset, endOffset, expectedReturnInnerType, origin, prefix)
        }
    }

    private fun convertBranchWithTail(
        branchResult: IrExpression,
        restStmts: List<IrStatement>,
        enclosingFunction: IrFunction,
        expectedReturnInnerType: IrType,
    ): IrExpression {
        val targetSym = enclosingFunction.symbol
        val unwrapped = unwrapUnitCoercionControlFlow(branchResult) as IrExpression
        return when {
            unwrapped is IrReturn && unwrapped.returnTargetSymbol == targetSym -> unwrapped.value

            unwrapped is IrWhen && containsReturnFor(unwrapped, targetSym) ->
                convertEarlyReturnWhenToExpression(unwrapped, restStmts, enclosingFunction, expectedReturnInnerType)

            unwrapped is IrTry && containsReturnFor(unwrapped, targetSym) ->
                convertReturnTryToExpression(unwrapped, restStmts, enclosingFunction, expectedReturnInnerType)

            unwrapped is IrBlock ->
                convertStatementListWithTail(
                    stmts = unwrapped.statements,
                    restStmts = restStmts,
                    enclosingFunction = enclosingFunction,
                    expectedReturnInnerType = expectedReturnInnerType,
                    startOffset = unwrapped.startOffset,
                    endOffset = unwrapped.endOffset,
                    origin = unwrapped.origin,
                )

            !unconditionallyReturns(unwrapped, targetSym) && restStmts.isNotEmpty() -> {
                val tailExpr = buildTailExpr(restStmts, enclosingFunction, expectedReturnInnerType)
                IrBlockImpl(
                    unwrapped.startOffset,
                    unwrapped.endOffset,
                    expectedReturnInnerType,
                    null,
                    listOf(unwrapped, tailExpr),
                )
            }

            else -> unwrapped
        }
    }

    fun convertReturnTryToExpression(
        tryStmt: IrTry,
        restStmts: List<IrStatement>,
        enclosingFunction: IrFunction,
        expectedReturnInnerType: IrType,
    ): IrTry {
        val newTryResult = convertBranchWithTail(tryStmt.tryResult, restStmts, enclosingFunction, expectedReturnInnerType)
        val newCatches = tryStmt.catches.map { c ->
            val newCatchResult = convertBranchWithTail(c.result, restStmts, enclosingFunction, expectedReturnInnerType)
            IrCatchImpl(c.startOffset, c.endOffset, c.catchParameter, newCatchResult)
        }
        return IrTryImpl(
            startOffset = tryStmt.startOffset,
            endOffset = tryStmt.endOffset,
            type = expectedReturnInnerType,
            tryResult = newTryResult,
            catches = newCatches,
            finallyExpression = tryStmt.finallyExpression,
        )
    }

    fun convertEarlyReturnWhenToExpression(
        whenStmt: IrWhen,
        restStmts: List<IrStatement>,
        enclosingFunction: IrFunction,
        expectedReturnInnerType: IrType,
    ): IrWhen {
        val branches = mutableListOf<IrBranch>()
        var hasElse = false
        for (b in whenStmt.branches) {
            val isElse = b.condition is IrConst && (b.condition as IrConst).value == true
            if (isElse) hasElse = true
            val exprResult = convertBranchWithTail(b.result, restStmts, enclosingFunction, expectedReturnInnerType)
            if (isElse) {
                branches.add(IrElseBranchImpl(b.startOffset, b.endOffset, b.condition, exprResult))
            } else {
                branches.add(IrBranchImpl(b.startOffset, b.endOffset, b.condition, exprResult))
            }
        }
        if (!hasElse && restStmts.isNotEmpty()) {
            val elseBlock = buildTailExpr(restStmts, enclosingFunction, expectedReturnInnerType)
            branches.add(
                IrElseBranchImpl(
                    UNDEFINED_OFFSET,
                    UNDEFINED_OFFSET,
                    IrConstImpl.boolean(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.booleanType, true),
                    elseBlock,
                ),
            )
        }
        return IrWhenImpl(
            startOffset = whenStmt.startOffset,
            endOffset = whenStmt.endOffset,
            type = expectedReturnInnerType,
            origin = whenStmt.origin,
            branches = branches,
        )
    }

    fun lowerLazyWhen(
        whenExpr: IrWhen,
        expectedInnerType: IrType,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        locationHint: String,
        isDynamic: Boolean = false,
    ): IrExpression {
        // Collect ONLY lazyVars referenced in the FIRST branch condition to preserve short-circuit
        // `when` / `else if` semantics and never speculatively prefetch later conditions or untaken branches!
        val condLazyVars = linkedSetOf<IrValueSymbol>()
        whenExpr.branches.firstOrNull()?.let { firstBranch ->
            condLazyVars.addAll(lowering.lazyReadRewriter.collectReferencedLazyVars(firstBranch.condition, lazyVars))
        }

        val nodeFn = symbols.graphNodeSymbol ?: return whenExpr
        val lazyCls = symbols.lazyValueClassSymbol ?: return whenExpr
        val computeFn = builders.buildSuspendComputeFn(enclosingFunction, expectedInnerType)

        val newBranches = mutableListOf<IrBranch>()
        for (branch in whenExpr.branches) {
            val newCond = lowering.lazyReadRewriter.rewriteExprLazyReads(
                expr = branch.condition,
                enclosingFunction = computeFn,
                contextParam = contextParam,
                lazyVars = lazyVars,
                isDynamic = isDynamic,
            )
            val finalBranchExpr = lowerNestedBranchExpr(
                rawResult = branch.result,
                expectedInnerType = expectedInnerType,
                computeFn = computeFn,
                contextParam = contextParam,
                lazyVars = lazyVars,
                locationHint = "$locationHint#branch",
                isDynamic = isDynamic,
            )
            val isElse = branch.condition is IrConst && (branch.condition as IrConst).value == true
            if (isElse) {
                newBranches.add(IrElseBranchImpl(branch.startOffset, branch.endOffset, newCond, finalBranchExpr))
            } else {
                newBranches.add(IrBranchImpl(branch.startOffset, branch.endOffset, newCond, finalBranchExpr))
            }
        }

        val rewrittenWhen = IrWhenImpl(
            startOffset = whenExpr.startOffset,
            endOffset = whenExpr.endOffset,
            type = expectedInnerType,
            origin = whenExpr.origin,
            branches = newBranches,
        )

        computeFn.body = pluginContext.irFactory.createBlockBody(UNDEFINED_OFFSET, UNDEFINED_OFFSET).apply {
            statements.add(
                IrReturnImpl(
                    UNDEFINED_OFFSET,
                    UNDEFINED_OFFSET,
                    pluginContext.irBuiltIns.nothingType,
                    computeFn.symbol,
                    rewrittenWhen,
                ),
            )
        }
        computeFn.body?.patchDeclarationParents(computeFn)

        return builders.buildGraphNodeCall(
            contextParam = contextParam,
            innerType = expectedInnerType,
            lazyReturnType = lazyCls.typeWith(expectedInnerType),
            location = locationHint,
            prefetchVars = condLazyVars.toList(),
            computeFn = computeFn,
            enclosingFunction = enclosingFunction,
            nodeFn = nodeFn,
            isDynamic = isDynamic,
        )
    }

    fun lowerNestedBranchExpr(
        rawResult: IrExpression,
        expectedInnerType: IrType,
        computeFn: IrSimpleFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        locationHint: String,
        isDynamic: Boolean = false,
    ): IrExpression {
        val branchStmts = mutableListOf<IrStatement>()
        val branchLazyVars = lazyVars.toMutableMap()
        val pendingEffects = mutableListOf<Pair<IrValueSymbol, IrType>>()
        val liftedBranchResult = if (rawResult is IrBlock && rawResult.statements.isNotEmpty()) {
            val leadStmts = rawResult.statements.dropLast(1).toMutableList()
            leadStmts.forEach { it.patchDeclarationParents(computeFn) }
            if (leadStmts.isNotEmpty()) {
                lowering.lowerBlockStatements(
                    statements = leadStmts,
                    enclosingFunction = computeFn,
                    contextParam = contextParam,
                    lazyVars = branchLazyVars,
                    expectedReturnInnerType = expectedInnerType,
                    isDynamic = isDynamic,
                    outPendingEffects = pendingEffects,
                )
                branchStmts.addAll(leadStmts)
            }
            val tailExpr = rawResult.statements.last() as? IrExpression ?: rawResult
            tailExpr.patchDeclarationParents(computeFn)
            lowering.liftExpressionToLazy(
                expr = tailExpr,
                expectedInnerType = expectedInnerType,
                enclosingFunction = computeFn,
                contextParam = contextParam,
                lazyVars = branchLazyVars,
                preStatements = branchStmts,
                locationHint = locationHint,
                isDynamic = isDynamic,
            )
        } else {
            rawResult.patchDeclarationParents(computeFn)
            lowering.liftExpressionToLazy(
                expr = rawResult,
                expectedInnerType = expectedInnerType,
                enclosingFunction = computeFn,
                contextParam = contextParam,
                lazyVars = branchLazyVars,
                preStatements = branchStmts,
                locationHint = locationHint,
                isDynamic = isDynamic,
            )
        }
        val lazyCls = symbols.lazyValueClassSymbol!!
        for ((effSym, effInnerType) in pendingEffects) {
            val effGet = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, lazyCls.typeWith(effInnerType), effSym)
            branchStmts.add(builders.buildLazyAwaitCall(effGet, effInnerType))
        }
        val awaitedBranchResult = builders.buildLazyAwaitCall(liftedBranchResult, expectedInnerType)
        return if (branchStmts.isEmpty()) {
            awaitedBranchResult
        } else {
            IrBlockImpl(
                startOffset = rawResult.startOffset,
                endOffset = rawResult.endOffset,
                type = expectedInnerType,
                origin = null,
                statements = branchStmts + awaitedBranchResult,
            )
        }
    }

    /**
     * Lowers `try/catch/finally` into a lazy node whose catch dispatcher transparently unwraps
     * `CascadeExecutionException.cause` for domain exception catches (`catch (e: IllegalArgumentException)`)
     * while still supporting explicit `catch (e: CascadeExecutionException)` and preserving full
     * `CascadeExecutionException` traces on unmatched rethrows.
     */
    fun lowerLazyTry(
        tryExpr: IrTry,
        expectedInnerType: IrType,
        enclosingFunction: IrFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        locationHint: String,
        isDynamic: Boolean = false,
    ): IrExpression {
        val nodeFn = symbols.graphNodeSymbol ?: return tryExpr
        val lazyCls = symbols.lazyValueClassSymbol ?: return tryExpr
        val computeFn = builders.buildSuspendComputeFn(enclosingFunction, expectedInnerType)

        val loweredTryBody = lowerNestedBranchExpr(
            rawResult = tryExpr.tryResult,
            expectedInnerType = expectedInnerType,
            computeFn = computeFn,
            contextParam = contextParam,
            lazyVars = lazyVars,
            locationHint = "$locationHint#tryBody",
            isDynamic = isDynamic,
        )

        val loweredCatches: List<IrCatch> = if (tryExpr.catches.isEmpty()) {
            emptyList()
        } else {
            listOf(
                buildUnwrappingCatch(
                    originalCatches = tryExpr.catches,
                    expectedInnerType = expectedInnerType,
                    computeFn = computeFn,
                    contextParam = contextParam,
                    lazyVars = lazyVars,
                    locationHint = locationHint,
                    isDynamic = isDynamic,
                ),
            )
        }

        val loweredFinally = tryExpr.finallyExpression?.let { fin ->
            lowerNestedBranchExpr(
                rawResult = fin,
                expectedInnerType = symbols.unwrapLazyType(fin.type),
                computeFn = computeFn,
                contextParam = contextParam,
                lazyVars = lazyVars,
                locationHint = "$locationHint#finally",
                isDynamic = isDynamic,
            )
        }

        val rewrittenTry = IrTryImpl(
            startOffset = tryExpr.startOffset,
            endOffset = tryExpr.endOffset,
            type = expectedInnerType,
            tryResult = loweredTryBody,
            catches = loweredCatches,
            finallyExpression = loweredFinally,
        )

        computeFn.body = pluginContext.irFactory.createBlockBody(UNDEFINED_OFFSET, UNDEFINED_OFFSET).apply {
            statements.add(
                IrReturnImpl(
                    UNDEFINED_OFFSET,
                    UNDEFINED_OFFSET,
                    pluginContext.irBuiltIns.nothingType,
                    computeFn.symbol,
                    rewrittenTry,
                ),
            )
        }
        computeFn.body?.patchDeclarationParents(computeFn)

        return builders.buildGraphNodeCall(
            contextParam = contextParam,
            innerType = expectedInnerType,
            lazyReturnType = lazyCls.typeWith(expectedInnerType),
            location = locationHint,
            prefetchVars = emptyList(),
            computeFn = computeFn,
            enclosingFunction = enclosingFunction,
            nodeFn = nodeFn,
            isDynamic = isDynamic,
        )
    }

    private fun buildUnwrappingCatch(
        originalCatches: List<IrCatch>,
        expectedInnerType: IrType,
        computeFn: IrSimpleFunction,
        contextParam: IrValueParameter,
        lazyVars: MutableMap<IrValueSymbol, IrType>,
        locationHint: String,
        isDynamic: Boolean,
    ): IrCatch {
        val throwableType = pluginContext.irBuiltIns.throwableType
        val booleanType = pluginContext.irBuiltIns.booleanType
        val nothingType = pluginContext.irBuiltIns.nothingType

        val exSym = IrVariableSymbolImpl()
        val exParam = IrVariableImpl(
            startOffset = UNDEFINED_OFFSET,
            endOffset = UNDEFINED_OFFSET,
            origin = IrDeclarationOrigin.CATCH_PARAMETER,
            symbol = exSym,
            name = Name.identifier("_cascadeEx_${++symbols.projVarSeq}"),
            type = throwableType,
            isVar = false,
            isConst = false,
            isLateinit = false,
        ).apply {
            parent = computeFn
        }

        val cascadeExecCls = symbols.cascadeExecutionExceptionClassSymbol
        val causeGetter = symbols.throwableCauseGetterSymbol
        val catchStmts = mutableListOf<IrStatement>()

        // val _cascadeCause: Throwable = if (_cascadeEx is CascadeExecutionException) (_cascadeEx.cause ?: _cascadeEx) else _cascadeEx
        val causeSym: IrValueSymbol = if (cascadeExecCls != null && causeGetter != null) {
            val cascadeExecType = cascadeExecCls.typeWith()
            val nullableThrowable = throwableType.makeNullable()
            val rawCauseCall = IrCallImpl(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                nullableThrowable,
                causeGetter,
                typeArgumentsCount = 0,
            ).apply {
                dispatchReceiver = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, throwableType, exSym)
            }
            val rawCauseVar = builders.buildTempVariable(
                namePrefix = "_cascadeRawCause",
                type = nullableThrowable,
                initializer = rawCauseCall,
                parent = computeFn,
            )
            val isCauseNull = IrCallImpl(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                booleanType,
                pluginContext.irBuiltIns.eqeqSymbol,
                typeArgumentsCount = 0,
            ).apply {
                arguments[0] = IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, nullableThrowable, rawCauseVar.symbol)
                arguments[1] = IrConstImpl.constNull(UNDEFINED_OFFSET, UNDEFINED_OFFSET, pluginContext.irBuiltIns.nothingNType)
            }
            val nonNullCause = IrWhenImpl(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                throwableType,
                null,
                listOf(
                    IrBranchImpl(
                        UNDEFINED_OFFSET,
                        UNDEFINED_OFFSET,
                        isCauseNull,
                        IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, throwableType, exSym),
                    ),
                    IrElseBranchImpl(
                        UNDEFINED_OFFSET,
                        UNDEFINED_OFFSET,
                        IrConstImpl.boolean(UNDEFINED_OFFSET, UNDEFINED_OFFSET, booleanType, true),
                        IrTypeOperatorCallImpl(
                            UNDEFINED_OFFSET,
                            UNDEFINED_OFFSET,
                            throwableType,
                            IrTypeOperator.CAST,
                            throwableType,
                            IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, nullableThrowable, rawCauseVar.symbol),
                        ),
                    ),
                ),
            )
            val unwrapBlock = IrBlockImpl(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                throwableType,
                null,
                listOf(rawCauseVar, nonNullCause),
            )
            val isCascadeExec = IrTypeOperatorCallImpl(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                booleanType,
                IrTypeOperator.INSTANCEOF,
                cascadeExecType,
                IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, throwableType, exSym),
            )
            val unwrappedExpr = IrWhenImpl(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                throwableType,
                null,
                listOf(
                    IrBranchImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, isCascadeExec, unwrapBlock),
                    IrElseBranchImpl(
                        UNDEFINED_OFFSET,
                        UNDEFINED_OFFSET,
                        IrConstImpl.boolean(UNDEFINED_OFFSET, UNDEFINED_OFFSET, booleanType, true),
                        IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, throwableType, exSym),
                    ),
                ),
            )
            val causeVar = builders.buildTempVariable(
                namePrefix = "_cascadeCause",
                type = throwableType,
                initializer = unwrappedExpr,
                parent = computeFn,
            )
            catchStmts.add(causeVar)
            causeVar.symbol
        } else {
            exSym
        }

        val cascadeExecFq = symbols.cascadeExecutionExceptionClassId.asSingleFqName()
        val dispatchBranches = mutableListOf<IrBranch>()
        for (c in originalCatches) {
            val targetType = c.catchParameter.type
            val matchSym = if (targetType.classFqName == cascadeExecFq) exSym else causeSym
            val cond = IrTypeOperatorCallImpl(
                c.startOffset,
                c.endOffset,
                booleanType,
                IrTypeOperator.INSTANCEOF,
                targetType,
                IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, throwableType, matchSym),
            )
            c.catchParameter.parent = computeFn
            c.catchParameter.origin = IrDeclarationOrigin.DEFINED
            c.catchParameter.initializer = IrTypeOperatorCallImpl(
                c.startOffset,
                c.endOffset,
                targetType,
                IrTypeOperator.CAST,
                targetType,
                IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, throwableType, matchSym),
            )
            val loweredCatchBody = lowerNestedBranchExpr(
                rawResult = c.result,
                expectedInnerType = expectedInnerType,
                computeFn = computeFn,
                contextParam = contextParam,
                lazyVars = lazyVars,
                locationHint = "$locationHint#catch",
                isDynamic = isDynamic,
            )
            val branchBlock = IrBlockImpl(
                c.startOffset,
                c.endOffset,
                expectedInnerType,
                null,
                listOf(c.catchParameter, loweredCatchBody),
            )
            dispatchBranches.add(IrBranchImpl(c.startOffset, c.endOffset, cond, branchBlock))
        }

        // Unmatched exception -> rethrow original _cascadeEx preserving full CascadeExecutionException trace
        dispatchBranches.add(
            IrElseBranchImpl(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                IrConstImpl.boolean(UNDEFINED_OFFSET, UNDEFINED_OFFSET, booleanType, true),
                IrThrowImpl(
                    UNDEFINED_OFFSET,
                    UNDEFINED_OFFSET,
                    nothingType,
                    IrGetValueImpl(UNDEFINED_OFFSET, UNDEFINED_OFFSET, throwableType, exSym),
                ),
            ),
        )

        val dispatchWhen = IrWhenImpl(
            originalCatches.first().startOffset,
            originalCatches.last().endOffset,
            expectedInnerType,
            null,
            dispatchBranches,
        )
        catchStmts.add(dispatchWhen)
        val catchBlock = IrBlockImpl(
            originalCatches.first().startOffset,
            originalCatches.last().endOffset,
            expectedInnerType,
            null,
            catchStmts,
        )
        return IrCatchImpl(
            originalCatches.first().startOffset,
            originalCatches.last().endOffset,
            exParam,
            catchBlock,
        )
    }
}
