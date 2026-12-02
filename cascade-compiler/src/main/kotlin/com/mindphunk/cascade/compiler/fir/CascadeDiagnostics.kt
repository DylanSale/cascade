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

import org.jetbrains.kotlin.diagnostics.KtDiagnosticFactoryToRendererMap
import org.jetbrains.kotlin.diagnostics.KtDiagnosticsContainer
import org.jetbrains.kotlin.diagnostics.SourceElementPositioningStrategies
import org.jetbrains.kotlin.diagnostics.error0
import org.jetbrains.kotlin.diagnostics.rendering.BaseDiagnosticRendererFactory
import org.jetbrains.kotlin.psi.KtElement

internal object CascadeDiagnostics : KtDiagnosticsContainer() {
    val CASCADE_CALL_OUTSIDE_CONTEXT by error0<KtElement>(
        SourceElementPositioningStrategies.DEFAULT,
    )
    val CASCADE_CANNOT_BE_SUSPEND by error0<KtElement>(
        SourceElementPositioningStrategies.DEFAULT,
    )
    val CANCELLATION_SWALLOWED_IN_CASCADE by error0<KtElement>(
        SourceElementPositioningStrategies.DEFAULT,
    )
    val RAW_WITH_TIMEOUT_IN_CASCADE by error0<KtElement>(
        SourceElementPositioningStrategies.DEFAULT,
    )
    val BLOCKING_TO_LIST_IN_CASCADE by error0<KtElement>(
        SourceElementPositioningStrategies.DEFAULT,
    )
    val RECURSIVE_CASCADE_CALL by error0<KtElement>(
        SourceElementPositioningStrategies.DEFAULT,
    )
    val CASCADE_CALLABLE_REFERENCE_UNSUPPORTED by error0<KtElement>(
        SourceElementPositioningStrategies.DEFAULT,
    )
    val CASCADE_LEAF_MUST_BE_EXPRESSION_BODY by error0<KtElement>(
        SourceElementPositioningStrategies.DEFAULT,
    )
    val PUBLIC_CASCADE_LEAF_REQUIRES_ANNOTATION by error0<KtElement>(
        SourceElementPositioningStrategies.DEFAULT,
    )
    val CASCADE_MUTABLE_VAR_UNSUPPORTED by error0<KtElement>(
        SourceElementPositioningStrategies.DEFAULT,
    )
    val CASCADE_LAMBDA_LITERAL_REQUIRED by error0<KtElement>(
        SourceElementPositioningStrategies.DEFAULT,
    )
    val CASCADE_OVERRIDE_MISMATCH by error0<KtElement>(
        SourceElementPositioningStrategies.DEFAULT,
    )
    val CASCADE_VARARG_UNSUPPORTED by error0<KtElement>(
        SourceElementPositioningStrategies.DEFAULT,
    )
    val CASCADE_INLINE_UNSUPPORTED by error0<KtElement>(
        SourceElementPositioningStrategies.DEFAULT,
    )

    override fun getRendererFactory(): BaseDiagnosticRendererFactory = CascadeDiagnosticMessages
}

internal object CascadeDiagnosticMessages : BaseDiagnosticRendererFactory() {
    override val MAP: KtDiagnosticFactoryToRendererMap by KtDiagnosticFactoryToRendererMap("Cascade") { map ->
        map.put(
            CascadeDiagnostics.CASCADE_CALL_OUTSIDE_CONTEXT,
            "@Cascade functions can only be invoked from another @Cascade function or inside a cascade { ... } block.",
        )
        map.put(
            CascadeDiagnostics.CASCADE_CANNOT_BE_SUSPEND,
            "@Cascade functions cannot be 'suspend': @Cascade defines a pure non-suspending DAG; use '= cascadeLeaf { ... }' for async I/O leaves.",
        )
        map.put(
            CascadeDiagnostics.CANCELLATION_SWALLOWED_IN_CASCADE,
            "Catching Exception, Throwable, RuntimeException, or IllegalStateException inside @Cascade without rethrowing CancellationException can swallow coroutine cancellation.",
        )
        map.put(
            CascadeDiagnostics.RAW_WITH_TIMEOUT_IN_CASCADE,
            "Use withTimeoutOrNull instead of raw withTimeout inside @Cascade to avoid outer/inner timeout cancellation ambiguity.",
        )
        map.put(
            CascadeDiagnostics.BLOCKING_TO_LIST_IN_CASCADE,
            "Use collectToList() instead of Flow.toList() inside @Cascade.",
        )
        map.put(
            CascadeDiagnostics.RECURSIVE_CASCADE_CALL,
            "Recursive or mutually recursive @Cascade calls are not allowed: Cascade requires a finite acyclic call graph.",
        )
        map.put(
            CascadeDiagnostics.CASCADE_CALLABLE_REFERENCE_UNSUPPORTED,
            "Callable references (::fn) to @Cascade functions are not supported; invoke the @Cascade function directly inside a Cascade context.",
        )
        map.put(
            CascadeDiagnostics.CASCADE_LEAF_MUST_BE_EXPRESSION_BODY,
            "cascadeLeaf { ... } can only be used as the single top-level expression body of a non-suspending function (e.g., 'fun load(): T = cascadeLeaf { ... }').",
        )
        map.put(
            CascadeDiagnostics.PUBLIC_CASCADE_LEAF_REQUIRES_ANNOTATION,
            "Public, protected, or internal functions defined with '= cascadeLeaf { ... }' must be explicitly annotated with @Cascade.",
        )
        map.put(
            CascadeDiagnostics.CASCADE_MUTABLE_VAR_UNSUPPORTED,
            "Mutable 'var' reassignment is not supported inside pure @Cascade DAG functions; use immutable 'val' bindings or move imperative logic into a cascadeLeaf { ... }.",
        )
        map.put(
            CascadeDiagnostics.CASCADE_LAMBDA_LITERAL_REQUIRED,
            "cascade { ... }, cascadeProfiled { ... }, cascadeMap { ... }, and randomAccessStream { ... } require a direct lambda literal argument so the Cascade compiler plugin can lower the DAG.",
        )
        map.put(
            CascadeDiagnostics.CASCADE_OVERRIDE_MISMATCH,
            "@Cascade cannot be added to an override whose base declaration is not annotated with @Cascade.",
        )
        map.put(
            CascadeDiagnostics.CASCADE_VARARG_UNSUPPORTED,
            "vararg parameters are not supported on @Cascade functions; pass a List instead.",
        )
        map.put(
            CascadeDiagnostics.CASCADE_INLINE_UNSUPPORTED,
            "'inline' functions cannot be annotated with @Cascade.",
        )
    }
}
