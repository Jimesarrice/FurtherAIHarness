package dev.aiharness.device
import org.junit.Test
import kotlin.test.*
class ParsePolicyTest {
    @Test fun sensitiveAutoAlwaysLocalAndExplicitCloudIsSeparate(){
        assertFalse(ParsePolicy.usesCloud("auto","cloud_allowed",true))
        assertTrue(ParsePolicy.usesCloud("auto","cloud_allowed",false))
        assertFalse(ParsePolicy.usesCloud("auto","ask_each_time",false))
        assertFalse(ParsePolicy.usesCloud("local","cloud_allowed",false))
        assertTrue(ParsePolicy.usesCloud("cloud","local_only",true))
    }
}
