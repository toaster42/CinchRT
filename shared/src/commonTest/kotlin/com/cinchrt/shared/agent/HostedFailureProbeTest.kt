package com.cinchrt.shared.agent

import kotlin.test.Test
import kotlin.test.fail

class HostedFailureProbeTest {
    @Test
    fun hostedFailureMustBlockTheCheck() {
        fail("SPEC-014 intentional failure to validate PR check propagation")
    }
}
