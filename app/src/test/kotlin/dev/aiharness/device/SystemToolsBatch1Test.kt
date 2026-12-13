package dev.aiharness.device

import android.Manifest
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.BuildConfig
import dev.aiharness.agent.SafeFileSystem
import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

class SystemToolsBatch1ValidationTest {
    @Test fun verificationCodesMatchChineseAndEnglishKeywords() {
        listOf(
            "【银行】验证码123456，切勿泄露。",
            "校验码：4567；五分钟内有效",
            "动态码 4321",
            "确认码是１２３４５６７８。",
            "动态密码：384729",
            "短信码12345仅供本人使用",
            "Your Verification Code is 765432.",
            "Enter CODE: (9876)",
            "OTP 0000",
            "Your passcode is 000123",
            "验证码 3456，咨询 400-555-0180",
        ).forEach { assertTrue(it, SmsCodeFilter.isVerificationCode(it)) }
    }

    @Test fun ordersPickupCodesPhoneNumbersAndAmountsAreNotVerificationCodes() {
        listOf(
            "订单号 123456 已付款。",
            "快递已到驿站，取件码 1234。",
            "【银行】尾号1234消费人民币1234.56元。",
            "【银行】请勿提供验证码。当前交易金额1234.56元。",
            "【银行】请勿提供验证码。当前交易金额￥12,345.67。",
            "验证码帮助请拨打13800138000。",
            "For a code question call 400-555-0123.",
            "For OTP help call +86 138 0013 8000.",
            "Your barcode 123456 was scanned.",
            "Verification code is ABC123456XYZ",
            "OTP 123 or 123456789",
        ).forEach { assertFalse(it, SmsCodeFilter.isVerificationCode(it)) }
    }

    @Test fun englishVerificationKeywordsRequireWordBoundaries() {
        val wordChars = listOf("x", "é", "7", "٢", "_")
        for (keyword in listOf("verification code", "code", "otp", "passcode")) {
            listOf("Your $keyword is 1234", "[$keyword]：(1234)").forEach {
                assertTrue(it, SmsCodeFilter.isVerificationCode(it))
            }
            wordChars.forEach { adjacent ->
                val body = "$keyword$adjacent: 1234"
                assertFalse(body, SmsCodeFilter.isVerificationCode(body))
            }
        }
        // For the two-word phrase a prefixed first word still leaves the standalone `code` keyword.
        for (keyword in listOf("code", "otp", "passcode")) {
            wordChars.forEach { adjacent ->
                val body = "$adjacent$keyword: 1234"
                assertFalse(body, SmsCodeFilter.isVerificationCode(body))
            }
        }
        assertTrue(SmsCodeFilter.isVerificationCode("xverification code: 1234"))
    }

    @Test fun verificationDigitsMustBeFourToEightAndStandalone() {
        for (length in 4..8) {
            val digits = "1".repeat(length)
            for (body in listOf("OTP $digits", "OTP: ($digits)", "验证码是${digits.replace('1', '１')}。")) {
                assertTrue(body, SmsCodeFilter.isVerificationCode(body))
            }
        }
        listOf("123", "123456789", "١٢٣٤", "x1234", "1234x", "é1234", "1234é", "٢1234", "1234٢", "_1234", "1234_")
            .forEach {
                val body = "OTP: $it."
                assertFalse(body, SmsCodeFilter.isVerificationCode(body))
            }
    }

    @Test fun phoneValidationRejectsInjectionAndEmptyRecipients() {
        listOf("10086", "+86 138-0013-8000", "*#06#", "1".repeat(32)).forEach {
            assertTrue(it, SystemPhoneNumbers.valid(it))
        }
        listOf("", "   ", "+-#", "1".repeat(33), "10086\n", "10086\t", "10086,10010", "123?body=hi", "tel:123", "123%23").forEach {
            assertFalse(it, SystemPhoneNumbers.valid(it))
        }
        assertEquals("+8613800138000;10086;10010", SystemPhoneNumbers.smsRecipients("+8613800138000, 10086;10010"))
        listOf("1;", ",2", "1,,2", "1; ;2", "1,abc", "1\n,2").forEach {
            assertNull(it, SystemPhoneNumbers.smsRecipients(it))
        }
    }

    @Test fun undoSnapshotsRoundTripAndDetectFieldParentAndIdentityChanges() {
        val saved = """{"id":7,"event_id":"42","attendeeName":null,"attendeeEmail":"invite@example.test"}"""
        val snapshot = Json.parseToJsonElement(saved).jsonObject
        assertTrue(CalendarRowSnapshot.matches(snapshot.toString(), snapshot))
        assertTrue(CalendarRowSnapshot.matches(saved, Json.parseToJsonElement("""{"event_id":"42","attendeeName":null,"attendeeEmail":"invite@example.test","id":7}""").jsonObject))
        for ((old, new) in listOf("42" to "43", "7" to "8", "null" to "\"\"", "invite" to "other")) {
            assertFalse(CalendarRowSnapshot.matches(saved, Json.parseToJsonElement(saved.replace(old, new)).jsonObject))
        }
        assertFalse(CalendarRowSnapshot.matches(saved, null))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SystemToolsBatch1DefinitionsTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()

    @Test fun definitionsHaveUniqueNamesDescriptionsOwnSchemasAndCorrectFlavor() {
        val tools = SystemTools(app, CapabilityBroker(app)).definitions(SafeFileSystem(File(app.cacheDir, "system-test")))
        assertEquals(tools.size, tools.map { it.name }.toSet().size)
        assertTrue(tools.all { Regex("^[a-z]+(_[a-z]+)+$").matches(it.name) && it.schema.description.isNotBlank() })
        val expected = mapOf(
            "calendar_delete" to setOf("id"),
            "calendar_reminder" to setOf("action", "event_id", "minutes", "method", "reminder_id"),
            "calendar_attendees" to setOf("action", "event_id", "name", "email", "attendee_id"),
            "phone_dial" to setOf("number"),
            "sms_compose" to setOf("number", "text"),
            "contacts_insert" to setOf("name", "phone", "email", "contact_id"),
        ) + if (BuildConfig.SIDELOAD) mapOf(
            "calllog_query" to setOf("query", "since", "limit"),
            "sms_query" to setOf("box", "query", "since", "limit", "include_codes"),
        ) else emptyMap()
        for ((name, keys) in expected) {
            val tool = tools.single { it.name == name }
            assertEquals(name, name in setOf("calllog_query", "sms_query"), tool.isReadOnly)
            val schema = Json.parseToJsonElement(tool.schema.parametersJson).jsonObject
            assertEquals(name, keys, schema.getValue("properties").jsonObject.keys)
        }
        assertEquals(BuildConfig.SIDELOAD, tools.any { it.name == "calllog_query" })
        assertEquals(BuildConfig.SIDELOAD, tools.any { it.name == "sms_query" })
    }

    @Test fun restrictedPermissionRequestsOnlyWorkInSideload() = runTest {
        val broker = CapabilityBroker(app).apply { foreground = true }
        for ((id, permission) in listOf("call_log" to Manifest.permission.READ_CALL_LOG, "sms" to Manifest.permission.READ_SMS)) {
            shadowOf(app).denyPermissions(permission)
            assertFalse(broker.granted(id))
            if (BuildConfig.SIDELOAD) {
                assertArrayEquals(arrayOf(permission), broker.permissions(id))
                val result = async(start = CoroutineStart.UNDISPATCHED) { broker.ask(id) }
                assertEquals(id, broker.request.value?.capability)
                shadowOf(app).grantPermissions(permission)
                broker.complete()
                assertTrue(result.await())
            } else {
                shadowOf(app).grantPermissions(permission)
                assertFalse(broker.granted(id))
                assertTrue(broker.permissions(id).isEmpty())
                assertFalse(broker.ask(id))
            }
            assertNull(broker.request.value)
        }
    }
}
