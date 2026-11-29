package io.cascade.compiler

import io.cascade.compiler.fir.CascadeDiagnostics
import io.cascade.compiler.ir.DemandTier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CascadeCompilerTest {

    @Test
    fun `fir call checker diagnostic names are properly registered`() {
        assertEquals(
            "CASCADE_CALL_OUTSIDE_CONTEXT",
            CascadeDiagnostics.CASCADE_CALL_OUTSIDE_CONTEXT.name,
        )
        assertEquals(
            "CANCELLATION_SWALLOWED_IN_CASCADE",
            CascadeDiagnostics.CANCELLATION_SWALLOWED_IN_CASCADE.name,
        )
        assertEquals(
            "RAW_WITH_TIMEOUT_IN_CASCADE",
            CascadeDiagnostics.RAW_WITH_TIMEOUT_IN_CASCADE.name,
        )
        assertEquals(
            "BLOCKING_TO_LIST_IN_CASCADE",
            CascadeDiagnostics.BLOCKING_TO_LIST_IN_CASCADE.name,
        )
    }

    @Test
    fun `compiler plugin registrar supports K2`() {
        val registrar = CascadePluginRegistrar()
        assertTrue(registrar.supportsK2, "Cascade compiler plugin must target Kotlin K2")
    }

    @Test
    fun `demand tier classification distinguishes unconditional, loop-invariant, and data-dependent guards`() {
        assertEquals(DemandTier.TIER_1_UNCONDITIONAL, DemandTier.fromConditionFlags(hasEnclosingWhen = false, referencesMutableOrPostSuspend = false))
        assertEquals(DemandTier.TIER_2_LOOP_INVARIANT, DemandTier.fromConditionFlags(hasEnclosingWhen = true, referencesMutableOrPostSuspend = false))
        assertEquals(DemandTier.TIER_3_DATA_DEPENDENT, DemandTier.fromConditionFlags(hasEnclosingWhen = true, referencesMutableOrPostSuspend = true))
    }
}
