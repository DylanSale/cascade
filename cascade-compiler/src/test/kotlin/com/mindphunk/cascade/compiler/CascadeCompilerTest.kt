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

package com.mindphunk.cascade.compiler

import com.mindphunk.cascade.compiler.fir.CascadeDiagnostics
import com.mindphunk.cascade.compiler.ir.DemandTier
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
