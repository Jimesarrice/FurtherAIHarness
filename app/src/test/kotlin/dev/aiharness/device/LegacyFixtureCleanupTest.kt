package dev.aiharness.device

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class) @Config(sdk=[34])
class LegacyFixtureCleanupTest {
 @get:Rule val temp=TemporaryFolder()
 private fun archive(workspace:File)=File(workspace,"acceptance-${UUID.randomUUID()}").apply{
  File(this,"inbox/images").mkdirs();File(this,"inbox/meeting.txt").writeText("本地归档验收：测试文件。\n");File(this,"inbox/receipt.csv").writeText("date,amount\n2026-11-15,12.5\n");File(this,"inbox/images/sample.bin").writeBytes(ByteArray(4096){(it%251).toByte()})
 }
 private fun utilities(workspace:File)=File(workspace,"utilities-${UUID.randomUUID()}").apply{
  File(this,"names").mkdirs();File(this,"names/照片一.txt").writeText("duplicate fixture");File(this,"names/照片二.txt").writeText("duplicate fixture");File(this,"before.txt").writeText("same\nold\n");File(this,"after.txt").writeText("same\nnew\n")
  PDDocument().use{doc->repeat(3){i->doc.addPage(PDPage().apply{rotation=i*90})};doc.save(File(this,"source.pdf"))}
 }
 @Test fun exactOldArchiveAndUtilityFixturesAreRemovedButModifiedPdfAndMeetingsArePreserved(){
  PDFBoxResourceLoader.init(ApplicationProvider.getApplicationContext<Context>())
  val base=temp.newFolder();val a=archive(base);val u=utilities(base)
  val changed=utilities(base).apply{File(this,"source.pdf").appendText("USER_ADDED_PRIVATE_METADATA")}
  val unknown=archive(base).apply{File(this,"personal.txt").writeText("preserve private text")}
  val meetings=File(base,"meetings/my-real-session/transcript.md").apply{parentFile!!.mkdirs();writeText("actual meeting")}
  val result=Json.parseToJsonElement(LegacyFixtureCleanup.clean(base)).jsonObject
  assertEquals(2,result["removed_fixture_directories"]!!.jsonPrimitive.int);assertEquals(2,result["preserved_modified_or_unknown"]!!.jsonPrimitive.int)
  assertFalse(a.exists());assertFalse(u.exists());assertTrue(changed.exists());assertTrue(unknown.exists());assertEquals("actual meeting",meetings.readText())
  assertTrue(File(changed,"source.pdf").readText(Charsets.ISO_8859_1).contains("USER_ADDED_PRIVATE_METADATA"))
  assertEquals(0,Json.parseToJsonElement(LegacyFixtureCleanup.clean(base)).jsonObject["removed_fixture_directories"]!!.jsonPrimitive.int)
 }
 @Test fun quotaAcceptanceUsesSeparatePreferencesAndCannotSelectProductionStore(){
  val context=ApplicationProvider.getApplicationContext<Context>();val production=CloudParseQuota(context);val before=production.status();val name="acceptance-quota-${UUID.randomUUID()}"
  try{
   val isolated=CloudParseQuota.isolatedForAcceptance(context,name);isolated.configureBudget(100,1);isolated.enabled=true;isolated.reserve(100)
   assertEquals(1,Json.parseToJsonElement(isolated.status()).jsonObject["used_calls"]!!.jsonPrimitive.int);assertEquals(before,production.status())
   assertFails{CloudParseQuota.isolatedForAcceptance(context,"cloud-parse-quota")}
  }finally{context.deleteSharedPreferences(name)}
 }
}
