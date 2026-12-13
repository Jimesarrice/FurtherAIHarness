package dev.aiharness.device

import dev.aiharness.agent.ToolResult
import kotlinx.serialization.json.*
import org.junit.Test
import kotlin.test.*

class ApkRuntimeCompatibilityTest {
    private fun result(exit:Int,output:String,phase:String="javac")=buildJsonObject {
        put("ok",false);put("log",output);put("stages",buildJsonArray{add(buildJsonObject{put("name",phase);put("exit",exit)})})
    }
    @Test fun android11PointerTagAbortIsAnEnvironmentFailureAndPreservesDiagnostics() {
        val original=result(134,"Pointer tag for 0x123456 was truncated.")
        val classified=ApkRuntimeCompatibility.classify(original)!!
        assertEquals(ApkRuntimeCompatibility.ERROR,classified["error_code"]!!.jsonPrimitive.content)
        assertFalse(classified["retryable"]!!.jsonPrimitive.boolean);assertTrue(classified["stop_development"]!!.jsonPrimitive.boolean)
        assertEquals(original["log"],classified["log"])
        val tool=ApkRuntimeCompatibility.asToolResult(classified);assertTrue(tool.isError);assertNotNull(tool.terminalMessage)
        assertTrue(tool.terminalMessage!!.contains("不要卸载"));assertTrue(tool.terminalMessage!!.contains("不能说明游戏代码已编译通过"))
    }
    @Test fun checkedNativeGuardFailureStopsBeforeJvmLoad() {
        val classified=ApkRuntimeCompatibility.classify(result(78,"AIH_RUNTIME_INCOMPATIBLE: HEAP_POINTER_TAGGING api=30 control_applied=0"))!!
        assertEquals("HEAP_POINTER_TAGGING",classified["reason"]!!.jsonPrimitive.content)
    }
    @Test fun oldCompanionProbeIsRecognizedWithRealExitLine() {
        val probe=buildJsonObject{put("probe","javac exit=134\nPointer tag for 0x123 was truncated.\nD8 exit=134\n")}
        assertNotNull(ApkRuntimeCompatibility.classify(probe))
    }
    @Test fun ordinaryCompileErrorsAndAssertionsStayRecoverable() {
        assertNull(ApkRuntimeCompatibility.classify(result(1,"error: cannot find symbol")))
        assertNull(ApkRuntimeCompatibility.classify(result(1,"java.lang.AssertionError: expected 42","logic_tests")))
        assertNull(ApkRuntimeCompatibility.classify(result(134,"unrelated native abort")))
        assertNull(ApkRuntimeCompatibility.classify(result(0,"Pointer tag for 0x123 was truncated. exit=134 AIH_RUNTIME_INCOMPATIBLE: exit=78")))
        assertNull(ApkRuntimeCompatibility.classify(result(1,"Pointer tag for 0x123 was truncated. exit=78 AIH_RUNTIME_INCOMPATIBLE:")))
    }
    @Test fun installationRequestDoesNotClaimRuntimeCompatibility() {
        assertNull(ApkRuntimeCompatibility.classify(buildJsonObject{put("state","INITIALIZATION_REQUESTED")}))
        assertNotNull(ApkRuntimeCompatibility.asToolResult(ApkRuntimeCompatibility.updateRequired("1.0.0")).terminalMessage)
    }
}
