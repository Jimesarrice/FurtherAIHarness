package dev.aiharness.device

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import dev.aiharness.feature.workspace.FileTextExtractor
import java.io.File
import kotlinx.coroutines.ensureActive
import java.util.zip.ZipFile
import javax.inject.Inject
import javax.inject.Singleton
import dagger.hilt.android.qualifiers.ApplicationContext

internal class DocumentNotIndexable(val reason: String, message: String) : IllegalArgumentException(message)

@Singleton
class LocalDocumentParser @Inject constructor(@ApplicationContext private val context:Context){
    private val ocrService by lazy { LocalOcr(context, SpeechAssets(context)) }

    // Legacy callers keep their explicit ML Kit behavior.
    suspend fun ocr(file: File, pages: String? = null): String =
        routedOcr(file, pages, "mlkit", ocrService) { _, _ -> }

    internal suspend fun routedOcr(file: File, pages: String?, engine: String, service: LocalOcr,
        onPage: (Int?, OcrRecognition) -> Unit): String {
        require(file.length() <= 20L * 1024 * 1024) { "OCR单文件上限20MiB" }
        if (!file.extension.equals("pdf", true)) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            require(bounds.outWidth > 0 && bounds.outHeight > 0 && bounds.outWidth.toLong() * bounds.outHeight <= 16_000_000) { "图片无效或超过1600万像素" }
            require(pages.isNullOrBlank()) { "pages仅适用于PDF" }
            val result = service.documentImage(file, engine)
            onPage(null, result)
            return result.text.also { require(it.isNotBlank()) { "OCR_NO_TEXT：未识别到文字；请检查图像清晰度与方向" } }
        }
        return android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
            android.graphics.pdf.PdfRenderer(descriptor).use { pdf ->
                val selected = PdfPages.select(pages, pdf.pageCount, 50)
                val result = StringBuilder("PDF OCR · 总页数=${pdf.pageCount} · 本次页码=${selected.joinToString(",")} · 未处理页数=${pdf.pageCount - selected.size}\n")
                var recognized = false
                for (number in selected) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    pdf.openPage(number - 1).use { page ->
                        val scale = minOf(2.0, 2000.0 / maxOf(page.width, page.height))
                        val w = (page.width * scale).toInt().coerceAtLeast(1); val h = (page.height * scale).toInt().coerceAtLeast(1)
                        val bitmap = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
                        try {
                            bitmap.eraseColor(android.graphics.Color.WHITE)
                            page.render(bitmap, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            val ocr = service.bitmap(bitmap, engine)
                            onPage(number, ocr)
                            val text = ocr.text.trim()
                            if (text.isNotBlank()) recognized = true
                            result.append("\n--- 第 $number 页 ---\n").append(text.ifBlank { "[OCR_NO_TEXT：本页未识别到文字]" })
                        } finally { bitmap.recycle() }
                    }
                }
                require(recognized) { "OCR_NO_TEXT：所选${selected.size}页未识别到文字；请检查页码、清晰度和方向" }
                result.toString().trim()
            }
        }
    }
    fun parse(file:File,pages:String?=null):String {
        if(file.length()>20L*1024*1024)throw DocumentNotIndexable("too_large","本地解析单文件上限20MB；大文件请分块")
        require(pages.isNullOrBlank() || file.extension.equals("pdf",true)){"pages仅适用于PDF"}
        return when(file.extension.lowercase()){
            "pdf" -> pdfText(file,pages)
            "docx","xlsx","pptx","epub" -> office(file)
            "html","htm" -> android.text.Html.fromHtml(file.readText(),android.text.Html.FROM_HTML_MODE_LEGACY).toString()
            "txt","md","csv","json","xml","kt","java","py","js","ts","log","yaml","yml","ini" -> file.readText()
            else -> throw DocumentNotIndexable("unsupported_format","该格式需OCR或不支持；不会自动上传云端")
        }
    }
    private fun pdfText(file:File,pages:String?):String {
        com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(context)
        return com.tom_roush.pdfbox.pdmodel.PDDocument.load(file,com.tom_roush.pdfbox.io.MemoryUsageSetting.setupTempFileOnly()).use{doc->
            if(doc.isEncrypted)throw DocumentNotIndexable("encrypted_pdf","PDF_ENCRYPTED：不处理加密PDF")
            val selected=PdfPages.select(pages,doc.numberOfPages,200)
            val stripper=com.tom_roush.pdfbox.text.PDFTextStripper();var nonBlank=false
            val result=StringBuilder("PDF文本 · 总页数=${doc.numberOfPages} · 本次页码=${selected.joinToString(",")} · 未处理页数=${doc.numberOfPages-selected.size}\n")
            for(page in selected){stripper.startPage=page;stripper.endPage=page
                val text=stripper.getText(doc).trim();if(text.isNotBlank())nonBlank=true
                result.append("\n--- 第 $page 页 ---\n").append(text.ifBlank{"[本页无可抽取文本层，可用ocr=true并指定pages]"})
            }
            if(!nonBlank)throw DocumentNotIndexable("no_text","PDF_NO_TEXT_LAYER：所选${selected.size}页未抽取到有效文本，可能为扫描件；请使用ocr=true和pages，例如pages=\"${selected.take(2).joinToString(",")}\"，无需先拆分整本书。源PDF共${doc.numberOfPages}页")
            result.toString().trim()
        }
    }
    private fun office(file:File):String=ZipFile(file).use { zip ->
        var total=0;val out=StringBuilder();val shared=mutableListOf<String>()
        zip.entries().asSequence().filter{e->!e.isDirectory && when(file.extension.lowercase()){
            "docx"->e.name=="word/document.xml"
            "xlsx"->e.name=="xl/sharedStrings.xml" || Regex("xl/worksheets/sheet[0-9]+.xml").matches(e.name)
            "pptx"->Regex("ppt/slides/slide[0-9]+.xml").matches(e.name)
            else ->e.name.endsWith(".xhtml") || e.name.endsWith(".html") || e.name.endsWith(".htm")
        }}.sortedBy{it.name}.forEach{e->
            val text=zip.getInputStream(e).use { input ->
                val outBytes=java.io.ByteArrayOutputStream();val buffer=ByteArray(8192)
                while(true){val n=input.read(buffer);if(n<0)break;require(outBytes.size()+n<=4*1024*1024);total+=n;require(total<=20*1024*1024);outBytes.write(buffer,0,n)}
                outBytes.toString("UTF-8")
            }
            // Android XmlPullParser does not resolve external entities; only text nodes are collected.
            if(file.extension.equals("epub",true))out.append(android.text.Html.fromHtml(text,android.text.Html.FROM_HTML_MODE_LEGACY)).append('\n')
            else {
                val parser=android.util.Xml.newPullParser();parser.setInput(text.reader())
                var event=parser.eventType
                var cellType="";var capture=false;val textValue=StringBuilder()
                val isShared=e.name=="xl/sharedStrings.xml"
                val isSheet=e.name.startsWith("xl/worksheets/")
                while(event!=org.xmlpull.v1.XmlPullParser.END_DOCUMENT){
                    when(event){
                        org.xmlpull.v1.XmlPullParser.START_TAG -> when(parser.name){
                            "c"->{cellType=parser.getAttributeValue(null,"t").orEmpty()}
                            "si"->textValue.clear()
                            "t","v"->{capture=true;if(isSheet)textValue.clear()}
                            "tab"->out.append('\t')
                            "br"->out.append('\n')
                        }
                        org.xmlpull.v1.XmlPullParser.TEXT -> if(capture){
                            if(isShared || isSheet)textValue.append(parser.text) else out.append(parser.text)
                        }
                        org.xmlpull.v1.XmlPullParser.END_TAG -> when(parser.name){
                            "t","v"->{capture=false;if(isSheet){val v=textValue.toString();out.append(if(cellType=="s")shared.getOrNull(v.toIntOrNull()?:-1)?:"[无效共享字符串]" else v).append('\t')}}
                            "si"->shared.add(textValue.toString())
                            "row","p"->out.append('\n')
                        }
                    }
                    event=parser.next()
                }
            }
        }
        out.toString().trim().also{if(it.isBlank())throw DocumentNotIndexable("no_text","归档没有可抽取文本")}
    }
    fun imageMeta(file:File):String {
        val options=BitmapFactory.Options().apply{inJustDecodeBounds=true};BitmapFactory.decodeFile(file.path,options)
        require(options.outWidth>0);return "width=${options.outWidth} height=${options.outHeight} mime=${options.outMimeType} bytes=${file.length()}"
    }
    fun mediaProbe(file:File):String=MediaMetadataRetriever().let { r ->
        try{r.setDataSource(file.path);listOf("duration_ms" to MediaMetadataRetriever.METADATA_KEY_DURATION,"width" to MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH,"height" to MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT,"mime" to MediaMetadataRetriever.METADATA_KEY_MIMETYPE).joinToString("\n"){(n,k)->"$n=${r.extractMetadata(k)}"}}finally{r.release()}
    }
}
