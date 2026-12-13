package dev.aiharness.device

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.engine.LocalContentSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class ToolAuditStorePrivacyTest {
    @Test fun recordsOnlyConsentMetadata() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.deleteDatabase("tool-audit.db")
        ToolAuditStore(context).use { store ->
            store.recordLocalContentDecision("fixture-id", "https://model.example.test · fixture", setOf(LocalContentSource.MAIL), "denied")
            val entry = Json.parseToJsonElement(store.query()).jsonArray.single().jsonObject
            assertEquals("local_content_cloud", entry.getValue("tool").jsonPrimitive.content)
            assertEquals("denied", entry.getValue("result").jsonPrimitive.content)
            val metadata = Json.parseToJsonElement(entry.getValue("args").jsonPrimitive.content).jsonObject
            assertEquals(setOf("session_id", "destination", "sources"), metadata.keys)
            assertEquals("MAIL", metadata.getValue("sources").jsonArray.single().jsonPrimitive.content)
            assertEquals("false", entry.getValue("undo_available").jsonPrimitive.content)
        }
    }
}
