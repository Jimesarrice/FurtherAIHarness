package dev.aiharness.device

import com.tom_roush.pdfbox.pdmodel.PDDocument
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.serialization.json.*

/** Exact legacy self-test data only; modified/unknown files and meeting data are retained. */
object LegacyFixtureCleanup {
    private val v04=mapOf("delete-中文.txt" to "v04indexfixture 原文恢复验收".toByteArray(),"银行-测试.txt" to "银行 密码 仅本地".toByteArray(),"folder/nested.txt" to "v04indexfixture 原文恢复验收".toByteArray())
    private val archive=mapOf("inbox/meeting.txt" to "本地归档验收：测试文件。\n".toByteArray(),"inbox/receipt.csv" to "date,amount\n2026-11-15,12.5\n".toByteArray(),"inbox/images/sample.bin" to ByteArray(4096){(it%251).toByte()})
    private val utilities=mapOf("names/照片一.txt" to "duplicate fixture".toByteArray(),"names/照片二.txt" to "duplicate fixture".toByteArray(),"before.txt" to "same\nold\n".toByteArray(),"after.txt" to "same\nnew\n".toByteArray())
    private val prefixes=listOf("v04-","acceptance-","utilities-")
    fun clean(workspace:File):String {
        val base=workspace.canonicalFile
        val candidates=base.listFiles().orEmpty().mapNotNull{file->prefixes.firstOrNull{prefix->file.name.startsWith(prefix) && runCatching{UUID.fromString(file.name.removePrefix(prefix))}.isSuccess}?.let{file to it}}
        var removed=0;var bytes=0L;var preserved=0
        val removedKinds=mutableMapOf<String,Int>()
        candidates.forEach{(candidate,prefix)->
            val safe=runCatching{
                require(!Files.isSymbolicLink(candidate.toPath()) && candidate.canonicalFile.parentFile==base)
                val nodes=candidate.walkTopDown().onEnter{dir->require(!Files.isSymbolicLink(dir.toPath()));true}.take(64).toList()
                require(nodes.size<64 && nodes.none{Files.isSymbolicLink(it.toPath())})
                val expected=when(prefix){"v04-"->v04;"acceptance-"->archive;else->utilities}
                val fileNames=expected.keys+if(prefix=="utilities-")setOf("source.pdf") else emptySet()
                val dirs=when(prefix){"v04-"->setOf("","folder");"acceptance-"->setOf("","inbox","inbox/images");else->setOf("","names")}
                require(nodes.filter{it.isFile}.map{it.relativeTo(candidate).invariantSeparatorsPath}.toSet()==fileNames)
                require(nodes.filter{it.isDirectory}.map{it.relativeTo(candidate).invariantSeparatorsPath}.toSet()==dirs)
                require(expected.all{(path,data)->val file=File(candidate,path);file.length()==data.size.toLong() && file.readBytes().contentEquals(data)})
                prefix!="utilities-" || exactBlankPdf(File(candidate,"source.pdf"))
            }.getOrDefault(false)
            if(safe){val size=candidate.walkTopDown().filter{it.isFile}.sumOf{it.length()};check(candidate.deleteRecursively()){"已核对的自检夹具清理失败：${candidate.name}"};removed++;bytes+=size;removedKinds[prefix]=(removedKinds[prefix]?:0)+1}else preserved++
        }
        return buildJsonObject{put("removed_fixture_directories",removed);put("removed_logical_bytes",bytes);put("removed_by_prefix",buildJsonObject{removedKinds.forEach{put(it.key,it.value)}});put("preserved_modified_or_unknown",preserved);put("scope","exact_v04_acceptance_utilities_fixture_contents_only");put("meetings_preserved",true);put("trash_untouched",true)}.toString()
    }
    private val fixturePdf by lazy {
        val output=java.io.ByteArrayOutputStream()
        PDDocument().use{doc->repeat(3){i->doc.addPage(com.tom_roush.pdfbox.pdmodel.PDPage().apply{rotation=i*90})};doc.save(output)}
        normalizedPdf(output.toByteArray())
    }
    private fun normalizedPdf(bytes:ByteArray):String = bytes.toString(Charsets.ISO_8859_1).replace(Regex("/ID\\s*\\[\\s*<[A-Fa-f0-9]{32}>\\s*<[A-Fa-f0-9]{32}>\\s*]"),"/ID [<fixture><fixture>]")
    private fun exactBlankPdf(file:File):Boolean = file.length() in 1..16_384 && normalizedPdf(file.readBytes())==fixturePdf
    fun removeOwnedFixture(workspace:File,root:File,prefix:String){
        val base=workspace.canonicalFile;val target=root.canonicalFile
        check(target.parentFile==base && root.name.startsWith(prefix) && runCatching{UUID.fromString(root.name.removePrefix(prefix))}.isSuccess){"自检目录路径不匹配"}
        check(!Files.isSymbolicLink(root.toPath()))
        check(!root.exists() || root.deleteRecursively()){"自检目录清理失败"}
    }
}
