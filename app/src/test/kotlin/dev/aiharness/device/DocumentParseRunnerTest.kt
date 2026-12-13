package dev.aiharness.device

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class DocumentParseRunnerTest {
    @get:Rule val temp=TemporaryFolder()
    @Test fun sensitiveAutoBypassesCloudAndQuotaAndExposesReason()=runBlocking{
        val file=temp.newFile("银行-测试.txt").apply{writeText("银行 密码 仅本地")}
        var clouds=0;var checks=0
        val runner=DocumentParseRunner({f,_,_->f.readText()},{true},{checks++},{_,_->clouds++;"unexpected"},temp.root)
        val result=runner.run(file,"auto","cloud_allowed",false,null,"parse")
        assertFalse(result.isError);assertTrue(result.content.contains("SENSITIVE_AUTO_LOCAL"));assertTrue(result.content.contains("not_requested"))
        assertEquals(0,checks);assertEquals(0,clouds)
    }
    @Test fun explicitCloudShowsSensitiveSelectionAndQuotaBlockWithoutAttemptingUpload()=runBlocking{
        val file=temp.newFile("bank.txt").apply{writeText("fixture")};var clouds=0
        val runner=DocumentParseRunner({f,_,_->f.readText()},{true},{throw CloudQuotaException("CLOUD_QUOTA_DISABLED","disabled fixture")},{_,_->clouds++;"unexpected"},temp.root)
        val result=runner.run(file,"cloud","local_only",false,null,"parse")
        assertFalse(result.isError);assertTrue(result.content.contains("EXPLICIT_CLOUD_SENSITIVE"));assertTrue(result.content.contains("CLOUD_QUOTA_DISABLED"));assertTrue(result.content.contains("blocked_before_upload"));assertEquals(0,clouds)
        assertTrue(result.content.contains("\"risk_level\":3"))
        assertTrue(result.content.contains("approval_policy -> quota_preflight -> outbound_privacy -> quota_reservation -> upload"))
        assertEquals(listOf(file),temp.root.listFiles()!!.toList())
    }
    @Test fun providerFailuresAndActualNetworkFailuresRemainDistinguishable()=runBlocking{
        val file=temp.newFile("normal.txt").apply{writeText("ordinary text")}
        val provider=DocumentParseRunner({f,_,_->f.readText()},{false},{},{_,_->throw CloudProviderUnavailable("missing provider")},temp.root).run(file,"cloud","cloud_allowed",false,null,"q")
        assertTrue(provider.content.contains("CLOUD_PROVIDER_UNAVAILABLE"));assertTrue(provider.content.contains("blocked_before_upload"))
        val network=DocumentParseRunner({f,_,_->f.readText()},{false},{},{_,_->throw java.io.IOException("offline fixture")},temp.root).run(file,"cloud","cloud_allowed",false,null,"q")
        assertTrue(network.content.contains("CLOUD_SERVICE_FAILED"));assertTrue(network.content.contains("\"cloud_status\":\"attempted\""));assertTrue(network.content.contains("可能已产生请求"))
    }
    @Test fun blankLocalIsErrorAndLocalPageSelectionCannotUploadWholeDocument()=runBlocking{
        val file=temp.newFile("scan.pdf").apply{writeText("fixture")};var clouds=0
        val runner=DocumentParseRunner({_,_,_->"\n\n"},{false},{},{_,_->clouds++;"unexpected"},temp.root)
        assertTrue(runner.run(file,"local","local_only",false,"1-2","q").isError)
        val selected=runner.run(file,"cloud","cloud_allowed",true,"1-2","q")
        assertTrue(selected.isError);assertTrue(selected.content.contains("CLOUD_SELECTION_NO_TEXT"));assertEquals(0,clouds)
    }
    @Test fun ocrMetadataOnlyAppearsWhenRequestedAndOcrFailureNeverUploadsSource()=runBlocking {
        val file = temp.newFile("image.pdf")
        val routes = DocumentOcrRoutes("paddle")
        var checks = 0; var uploads = 0
        val runner = DocumentParseRunner({ _, useOcr, _ ->
            if (useOcr) {
                routes.error = "OCR_MODEL_NOT_READY"
                throw OcrEngineException("OCR_MODEL_NOT_READY")
            }
            "plain"
        }, { false }, { checks++ }, { _, _ -> uploads++; "unexpected" }, temp.root,
            ocrRoute = routes::route, ocrMetadata = routes::metadata)
        val local = runner.run(file, "local", "cloud_allowed", false, null, "q")
        assertFalse(local.isError)
        assertFalse("ocr_route" in local.content)
        val failed = runner.run(file, "cloud", "local_only", true, "2", "q")
        assertTrue(failed.isError)
        assertTrue("\"ocr_route\":\"none\"" in failed.content)
        assertTrue("\"ocr_requested_engine\":\"paddle\"" in failed.content)
        assertTrue("OCR_MODEL_NOT_READY" in failed.content)
        assertEquals(0, checks)
        assertEquals(0, uploads)
    }

    @Test fun selectedCloudUploadsOnlyExtractedSelectedTextAndAutoLocalPolicyIsSuccessful()=runBlocking{
        val file=temp.newFile("normal.pdf").apply{writeText("whole confidential source must not upload")}
        var uploaded="";var selected=""
        val runner=DocumentParseRunner({_,ocr,pages->selected=pages.orEmpty();if(ocr)"OCR page 3" else "selected page 3"},{false},{},{f,_->uploaded=f.readText();"cloud result"},temp.root)
        val result=runner.run(file,"cloud","local_only",false,"3","q")
        assertFalse(result.isError);assertEquals("3",selected);assertEquals("selected page 3",uploaded);assertTrue(result.content.contains("completed"))
        uploaded="";val local=runner.run(file,"auto","local_only",false,"3","q")
        assertFalse(local.isError);assertEquals("",uploaded);assertTrue(local.content.contains("action_hint"))
    }

}
