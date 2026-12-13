package dev.aiharness.device

import java.io.File
import android.app.Application
import android.content.*
import android.content.pm.*
import android.net.Uri
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class TermuxBridgeTest {
    private fun setup():Triple<Application,DevelopmentAccess,TermuxBridge>{
        val c=ApplicationProvider.getApplicationContext<Application>();c.getSharedPreferences("development-access",0).edit().clear().commit()
        val access=DevelopmentAccess(c);val broker=CapabilityBroker(c).apply{foreground=true};return Triple(c,access,TermuxBridge(c,access,broker))
    }
    @Test fun disabledBridgeCannotBeEnabledByToolsAndDiagnosticsAreHonest()=runTest{
        val(_,access,bridge)=setup();assertFalse(access.termuxAuthorized)
        assertEquals(listOf("termux_status"),bridge.definitions().map{it.name})
        val diagnostic=bridge.definitions().single().executor.execute("{}")
        assertTrue(diagnostic.content.contains("\"authorized\":false"));assertTrue(diagnostic.content.contains("unknown_until_command_result"))
        access.authorizeTermux();assertEquals(3,bridge.definitions().first{it.name=="termux_run"}.approvalLevel!!.invoke("{}"))
        access.revokeTermux();assertFalse(access.termuxAuthorized)
    }
    @Test fun missingPackageAndRevocationFailBeforeDispatch()=runTest{
        val(_,access,bridge)=setup();access.authorizeTermux();val run=bridge.definitions().first{it.name=="termux_run"}
        val error=run.executor.execute("""{"executable":"/data/data/com.termux/files/usr/bin/true"}""")
        assertTrue(error.isError);assertEquals("TERMUX_NOT_INSTALLED",Json.parseToJsonElement(error.content).jsonObject.s("code"))
        access.revokeTermux();val revoked=run.executor.execute("{}");assertEquals("TERMUX_NOT_AUTHORIZED",Json.parseToJsonElement(revoked.content).jsonObject.s("code"))
    }
    @Test fun commandIntentCallbackLimitsAndOneTimeResultAreDurable()=runTest{
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try{
            val(c,access,bridge)=setup();access.authorizeTermux()
            val info=PackageInfo().apply{packageName="com.termux";versionName="0.118.3";applicationInfo=ApplicationInfo().apply{packageName="com.termux";enabled=true}}
            shadowOf(c.packageManager).installPackage(info);shadowOf(c).grantPermissions(TermuxBridge.PERMISSION)
            val result=bridge.definitions().first{it.name=="termux_run"}.executor.execute("""{"executable":"/data/data/com.termux/files/usr/bin/printf","arguments":["%s","literal ; no shell interpolation"],"timeout_seconds":5}""")
            assertFalse(result.isError,result.content);val id=result.content.substringAfter("run_id=").substringBefore('\n')
            val intent=shadowOf(c).nextStartedService
            assertEquals("com.termux.RUN_COMMAND",intent.action);assertEquals("com.termux.app.RunCommandService",intent.component!!.className)
            assertTrue(intent.getBooleanExtra("com.termux.RUN_COMMAND_BACKGROUND",false))
            val args=intent.getStringArrayExtra("com.termux.RUN_COMMAND_ARGUMENTS")!!;assertTrue(args.contains("literal ; no shell interpolation"));assertTrue(args[1].contains("timeout"));assertTrue(args[1].contains("5s"))
            fun callback(stdout:String)=Intent().setData(Uri.parse("aiharness-termux://result/$id")).putExtra("result",Bundle().apply{putInt("err",-1);putInt("exitCode",0);putString("stdout",stdout);putString("stderr","")})
            assertEquals("stored",bridge.receive(callback("x".repeat(40000))));val saved=Json.parseToJsonElement(bridge.status(id)).jsonObject
            assertEquals("completed",saved["state"]!!.jsonPrimitive.content,"journal=$saved; files="+File(c.filesDir,"development/termux-runs").listFiles()?.filter{it.name.startsWith(id)}?.joinToString{it.name+":"+it.readText()});assertEquals(32768,saved["stdout"]!!.jsonPrimitive.content.length)
            bridge.receive(callback("duplicate forged overwrite"));assertEquals(saved,Json.parseToJsonElement(bridge.status(id)).jsonObject)
            val reloaded=TermuxBridge(c,DevelopmentAccess(c),CapabilityBroker(c));assertEquals(bridge.status(id),reloaded.status(id))
        }finally{Dispatchers.resetMain()}
    }
    @Test fun executableAndWorkingDirectoryPathsCannotEscapeThroughTraversal(){
        listOf("relative","/data/data/com.termux/files/usr/bin/../bin/bash","/system/bin/sh","/data/data/com.termux/files/usr/bin/bash\n").forEach{assertFailsWith<IllegalArgumentException>{TermuxBridge.validatePath(it,true)}}
        TermuxBridge.validatePath("/data/data/com.termux/files/usr/bin/bash",true);TermuxBridge.validatePath("/storage/emulated/0/Projects",false)
    }
}
