package io.cascade.compiler.fir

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
    val CANCELLATION_SWALLOWED_IN_CASCADE by error0<KtElement>(
        SourceElementPositioningStrategies.DEFAULT,
    )
    val RAW_WITH_TIMEOUT_IN_CASCADE by error0<KtElement>(
        SourceElementPositioningStrategies.DEFAULT,
    )
    val BLOCKING_TO_LIST_IN_CASCADE by error0<KtElement>(
        SourceElementPositioningStrategies.DEFAULT,
    )
    val CASCADE_MUST_BE_SUSPEND by error0<KtElement>(
        SourceElementPositioningStrategies.DEFAULT,
    )
    val INVALID_BATCH_GROUP_SIGNATURE by error0<KtElement>(
        SourceElementPositioningStrategies.DEFAULT,
    )
    val MONADIC_NODE_DECLARATION_IN_CASCADE by error0<KtElement>(
        SourceElementPositioningStrategies.DEFAULT,
    )
    val DYNAMIC_CASCADE_CALL_IN_TIER3 by error0<KtElement>(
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
            CascadeDiagnostics.CASCADE_MUST_BE_SUSPEND,
            "@Cascade functions must be declared as 'suspend'.",
        )
        map.put(
            CascadeDiagnostics.INVALID_BATCH_GROUP_SIGNATURE,
            "@BatchGroup functions must be annotated with @Cascade and have shape 'suspend fun(List<K>): Map<K, V>'.",
        )
        map.put(
            CascadeDiagnostics.MONADIC_NODE_DECLARATION_IN_CASCADE,
            "Monadic node/stream creation is not allowed: declare cascadeValue/cascadeStream in the static Tier-1/2 header before any .await() or data-dependent branch.",
        )
        map.put(
            CascadeDiagnostics.DYNAMIC_CASCADE_CALL_IN_TIER3,
            "Dynamic @Cascade calls are not allowed inside data-dependent branches or loops: keep the @Cascade call graph static (Tier 1/2) or pre-declare a LazyValue for Tier-3 ValueGate.",
        )
    }
}
