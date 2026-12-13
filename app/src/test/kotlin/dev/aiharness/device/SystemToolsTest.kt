package dev.aiharness.device

import android.Manifest
import android.app.Application
import android.app.Activity
import kotlinx.coroutines.async
import android.content.*
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.agent.SafeFileSystem
import dev.aiharness.agent.ToolResult
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class SystemToolsTest {
    class CalendarProvider:ContentProvider(){
        val row=ContentValues().apply{put("_id",1L)}
        var exists=false
        override fun onCreate()=true
        override fun getType(uri:Uri)="vnd.android.cursor.item/event"
        override fun query(uri:Uri,projection:Array<out String>?,selection:String?,selectionArgs:Array<out String>?,sortOrder:String?):Cursor = MatrixCursor(projection!!).also{if(exists)it.addRow(projection.map{key->row.get(key)}.toTypedArray())}
        override fun insert(uri:Uri,values:ContentValues?):Uri {row.putAll(values);exists=true;return Uri.parse("content://com.android.calendar/events/1")}
        override fun update(uri:Uri,values:ContentValues?,selection:String?,selectionArgs:Array<out String>?):Int{if(!exists)return 0;row.putAll(values);return 1}
        override fun delete(uri:Uri,selection:String?,selectionArgs:Array<out String>?):Int{if(!exists)return 0;exists=false;return 1}
    }
    @Test fun screenCaptureRequiresForegroundAndFreshConsent()=kotlinx.coroutines.test.runTest{
        val app=ApplicationProvider.getApplicationContext<Application>();val permissions=CapabilityBroker(app)
        val broker=ScreenCaptureBroker(app,permissions);val target=File(app.cacheDir,"capture-${System.nanoTime()}.png")
        assertTrue(runCatching{broker.capture(target)}.isFailure)
        permissions.foreground=true
        val denied=async(start=kotlinx.coroutines.CoroutineStart.UNDISPATCHED){broker.capture(target)}
        val first=broker.request.value!!;broker.consent(first.id,Activity.RESULT_CANCELED,null)
        assertTrue(denied.await().startsWith("ERROR"));assertNull(broker.request.value);assertFalse(target.exists())
        val timeout=async(start=kotlinx.coroutines.CoroutineStart.UNDISPATCHED){runCatching{broker.capture(target)}}
        broker.consent(first.id,Activity.RESULT_OK,Intent()) // A stale consent cannot authorize another capture.
        testScheduler.advanceTimeBy(120_001)
        assertTrue(timeout.await().isFailure);assertNull(broker.request.value);assertFalse(target.exists())
    }
    @Test fun calendarUndoRejectsLaterEditsAndKeepsTokenForRetry()=runBlocking{
        val app=ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.READ_CALENDAR,Manifest.permission.WRITE_CALENDAR)
        val provider=CalendarProvider();provider.attachInfo(app,android.content.pm.ProviderInfo().apply{authority="com.android.calendar"})
        ShadowContentResolver.registerProviderInternal("com.android.calendar",provider)
        val tools=SystemTools(app,CapabilityBroker(app)).definitions(SafeFileSystem(File(app.filesDir,"agent-files")))
        suspend fun call(name:String,args:String):ToolResult=tools.first{it.name==name}.executor.execute(args)
        fun token(r:ToolResult)=Regex("undo_token=([a-f0-9-]{36})").find(r.content)!!.groupValues[1]
        val inserted=call("calendar_insert","""{"calendar_id":1,"title":"original","start":1000,"end":2000}""")
        assertFalse(inserted.isError)
        val updated=call("calendar_update","""{"id":1,"title":"updated"}""")
        provider.row.put("title","later edit")
        assertTrue(runCatching{call("system_undo","""{"undo_token":"${token(updated)}"}""")}.isFailure)
        assertEquals("later edit",provider.row.getAsString("title"))
        provider.row.put("title","updated")
        call("system_undo","""{"undo_token":"${token(updated)}"}""")
        assertEquals("original",provider.row.getAsString("title"))
        call("system_undo","""{"undo_token":"${token(inserted)}"}""")
        assertFalse(provider.exists)
    }
}
