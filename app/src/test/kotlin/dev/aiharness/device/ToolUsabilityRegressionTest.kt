package dev.aiharness.device

import android.Manifest
import android.app.Application
import android.content.*
import android.database.*
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.agent.SafeFileSystem
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowContentResolver
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class ToolUsabilityRegressionTest {
    class MediaProvider:ContentProvider(){
        override fun onCreate()=true
        override fun getType(uri:Uri)="image/jpeg"
        override fun query(uri:Uri,projection:Array<out String>?,selection:String?,selectionArgs:Array<out String>?,sortOrder:String?):Cursor=MatrixCursor(projection!!).apply{
            repeat(60){i->addRow(projection.map{when(it){"_id"->i.toLong();"_display_name"->"private-photo-$i.jpg";"_size"->100L;"mime_type"->"image/jpeg";else->null}})}
        }
        override fun insert(uri:Uri,values:ContentValues?):Uri?=null
        override fun delete(uri:Uri,selection:String?,selectionArgs:Array<out String>?)=0
        override fun update(uri:Uri,values:ContentValues?,selection:String?,selectionArgs:Array<out String>?)=0
    }
    @Test fun mediaDefaultsToSummaryAndDetailsArePaged()=runTest{
        val app=ApplicationProvider.getApplicationContext<Application>();shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        val provider=MediaProvider();provider.attachInfo(app,android.content.pm.ProviderInfo().apply{authority="media"});ShadowContentResolver.registerProviderInternal("media",provider)
        val tool=SystemTools(app,CapabilityBroker(app)).definitions(SafeFileSystem(File(app.filesDir,"agent-files"))).first{it.name=="media_query"}
        val summary=tool.executor.execute("{}");assertFalse(summary.content.contains("private-photo"));assertTrue(summary.content.contains("total_authorized"))
        val details=tool.executor.execute("""{"details":true,"offset":20,"limit":5}""");val json=Json.parseToJsonElement(details.content.substringBefore('\n')).jsonObject
        assertEquals(5,json["items"]!!.jsonArray.size);assertEquals(25,json["next_offset"]!!.jsonPrimitive.int);assertEquals("private-photo-20.jpg",json["items"]!!.jsonArray.first().jsonObject["name"]!!.jsonPrimitive.content)
    }
    @Test fun appLaunchValidatesPackageBeforeForegroundAndForegroundRecoveryCanResume()=runTest{
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try{
            val app=ApplicationProvider.getApplicationContext<Application>();val broker=CapabilityBroker(app)
            val tool=SystemTools(app,broker).definitions(SafeFileSystem(File(app.filesDir,"agent-files"))).first{it.name=="app_launch"}
            assertTrue(assertFailsWith<IllegalStateException>{tool.executor.execute("""{"package":"com.missing.launcher"}""")}.message!!.contains("APP_NOT_FOUND_OR_NOT_VISIBLE"))
            val restore=async{broker.ensureForeground()};yield();broker.foreground=true;advanceTimeBy(100);assertEquals(Unit,restore.await())
            broker.foreground=false;val denied=async{runCatching{broker.ensureForeground()}};advanceTimeBy(2600);assertTrue(denied.await().exceptionOrNull()!!.message!!.contains("FOREGROUND_REQUIRED"))
        }finally{Dispatchers.resetMain()}
    }
}
