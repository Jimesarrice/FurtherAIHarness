package dev.aiharness.toolchain.embedded

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeDiagnosticsTest {
    @Test fun detectsGuardRejectionAndAllocatorAbort() {
        assertTrue(RuntimeDiagnostics.isEnvironmentFailure(ToolRuntime.Result(78, "AIH_RUNTIME_INCOMPATIBLE: unsupported allocator")))
        assertTrue(RuntimeDiagnostics.isEnvironmentFailure(ToolRuntime.Result(134, "Pointer tag for 0x123 was truncated")))
    }

    @Test fun doesNotConfuseBuildErrorsOrTimeoutWithRuntimeIncompatibility() {
        assertFalse(RuntimeDiagnostics.isEnvironmentFailure(ToolRuntime.Result(1, "AIH_RUNTIME_INCOMPATIBLE:")))
        assertFalse(RuntimeDiagnostics.isEnvironmentFailure(ToolRuntime.Result(134, "assertion failed")))
        assertFalse(RuntimeDiagnostics.isEnvironmentFailure(ToolRuntime.Result(124, "timed out", timedOut = true)))
    }
}
