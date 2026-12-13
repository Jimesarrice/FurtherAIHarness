package dev.aiharness.device

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.agent.SafeFileSystem
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class LocalCapabilitiesTest {
    @get:Rule val temp=TemporaryFolder()
    private val context get()=ApplicationProvider.getApplicationContext<Context>()
    private fun zip(name:String,entries:Map<String,String>):File=File(temp.root,name).also{f->ZipOutputStream(f.outputStream()).use{z->entries.forEach{(path,text)->z.putNextEntry(ZipEntry(path));z.write(text.toByteArray());z.closeEntry()}}}
    @Test fun officeFormatsExtractTextAndResolveSpreadsheetSharedStrings(){
        val parser=LocalDocumentParser(context)
        val docx=zip("test.docx",mapOf("word/document.xml" to """<w:document xmlns:w="urn:w"><w:p><w:r><w:t>中文文档</w:t></w:r></w:p></w:document>"""))
        assertEquals("中文文档",parser.parse(docx).trim())
        val xlsx=zip("test.xlsx",mapOf("xl/sharedStrings.xml" to "<sst><si><t>名称</t></si><si><t>测试数据</t></si></sst>","xl/worksheets/sheet1.xml" to """<worksheet><row><c t="s"><v>1</v></c><c><v>42</v></c></row></worksheet>"""))
        val sheet=parser.parse(xlsx);assertTrue(sheet.contains("测试数据"),sheet);assertTrue(sheet.contains("42"),sheet);assertFalse(sheet.contains("[无效"),sheet)
        val ppt=zip("test.pptx",mapOf("ppt/slides/slide1.xml" to """<p:sld xmlns:p="urn:p" xmlns:a="urn:a"><a:p><a:r><a:t>演示文字</a:t></a:r></a:p></p:sld>"""))
        assertTrue(parser.parse(ppt).contains("演示文字"))
        val epub=zip("test.epub",mapOf("content/page.xhtml" to "<html><body><p>电子书文本</p></body></html>"))
        assertTrue(parser.parse(epub).contains("电子书文本"))
    }
    @Test fun indexIsIncrementalAndChecksRevokedAccessAtQueryTime(){
        val root=temp.newFolder("index");val external=temp.newFolder("external");val f=File(external,"note.txt").apply{writeText("uniqueindexword")}
        var grant=true;val fs=SafeFileSystem(root,{if(grant)listOf(external) else emptyList()})
        LocalFileIndex(context).use{index->
            val parser=LocalDocumentParser(context)
            assertTrue(index.build(fs,external,parser).contains("updated=1"))
            assertTrue(index.build(fs,external,parser).contains("updated=0"))
            assertTrue(index.search(fs,"uniqueindexword").contains(f.path))
            grant=false;assertFalse(index.search(fs,"uniqueindexword").contains(f.path))
        }
    }
    @Test fun indexSearchTagsRecordingHitPathsRatherThanSearchTermsOrSnippets() {
        val root = temp.newFolder("provenance")
        val recording = File(root, "meetings/demo/transcript.txt").apply {
            parentFile.mkdirs()
            writeText("meetinguniquefixture")
        }
        File(root, "ordinary.txt").writeText("ordinaryfixture contains meetings/demo as literal text")
        val fs = SafeFileSystem(root)
        LocalFileIndex(context).use { index ->
            index.buildWithParser(fs, root) { it.readText() }
            val result = index.searchToolResult(fs, "meetinguniquefixture")
            assertContains(result.content, recording.canonicalPath)
            assertEquals(setOf(dev.aiharness.core.engine.LocalContentSource.RECORDING), result.localSources)
            assertTrue(index.searchToolResult(fs, "ordinaryfixture").localSources.isEmpty())
            assertTrue(index.searchToolResult(fs, "doesnotexist").localSources.isEmpty())
        }
    }

    @Test fun realScaleIndexChineseQueriesExclusionsAndStaleCleanup(){
        val root=temp.newFolder("scale");val fs=SafeFileSystem(root)
        repeat(240){i->val dir=File(root,"batch-${i/20}").apply{mkdirs()};File(dir,"note-$i.txt").writeText("讨论中文全文检索与发布计划 第${i}份")}
        File(root,"Android/data/forbidden.txt").apply{parentFile.mkdirs();writeText("forbiddenprivateword")}
        File(root,".hidden/note.txt").apply{parentFile.mkdirs();writeText("hiddenprivateword")}
        LocalFileIndex(context).use{index->
            val parser=LocalDocumentParser(context)
            assertTrue(index.build(fs,root,parser).contains("updated=240"))
            assertTrue(index.search(fs,"中文全文检索").contains("note-"))
            assertFalse(index.search(fs,"forbiddenprivateword").contains("forbidden.txt"))
            assertFalse(index.search(fs,"hiddenprivateword").contains(".hidden"))
            assertTrue(index.status().contains("complete=true"));assertTrue(index.status().contains(root.path))
            assertTrue(index.build(fs,root,parser).contains("updated=0"))
            File(root,"batch-0/note-0.txt").delete()
            assertTrue(index.build(fs,root,parser).contains("removed=1"))
            assertTrue(index.status().contains("indexed_files=239"))
        }
    }
    @Test fun indexFindsPrefixesSubstringsAndChineseInBodyAndCentersTheSnippet(){
        val root=temp.newFolder("substring");val fs=SafeFileSystem(root)
        File(root,"inside.txt").writeText("中".repeat(360)+" jdtest JDTEST 字串可验证 ")
        File(root,"prefix.txt").writeText("testing only")
        File(root,"other.txt").writeText("different 字串可验证")
        File(root,"jdtest-filename.txt").writeText("path-only fixture")
        File(root,"minutes.txt").writeText("归档会议纪要以及会议a记录")
        LocalFileIndex(context).use{index->
            index.build(fs,root,LocalDocumentParser(context))
            val all=index.search(fs,"test")
            assertContains(all,"inside.txt");assertContains(all,"prefix.txt");assertContains(all,"jdtest-filename.txt")
            assertFalse(all.contains("other.txt"))
            assertContains(index.search(fs,"TEST"),"inside.txt")
            assertContains(index.search(fs,"纪要"),"minutes.txt")
            assertContains(index.search(fs,"会议纪"),"minutes.txt")
            assertContains(index.search(fs,"会议A记"),"minutes.txt")
            val mixed=index.search(fs,"TEST 串可验")
            assertContains(mixed,"inside.txt");assertContains(mixed,"jdtest");assertFalse(mixed.contains("prefix.txt"))
            assertFalse(mixed.contains("other.txt"));assertFalse(mixed.contains("jdtest-filename.txt"))
            assertContains(index.search(fs,"tEsTi"),"prefix.txt")
            assertFalse(index.search(fs,"test missing").contains("inside.txt"))
        }
    }
    @Test fun indexStatusBreaksDownSkippedAndExcludedEntries(){
        val root=temp.newFolder("diagnostics");val fs=SafeFileSystem(root)
        File(root,".hidden.txt").writeText("private")
        File(root,"Android/data").mkdirs()
        File(root,"unsupported.jpg").writeText("unsupported")
        File(root,"blank.txt").writeText(" \n")
        File(root,"invalid.docx").writeText("invalid archive")
        java.io.RandomAccessFile(File(root,"oversize.txt"),"rw").use{it.setLength(21L*1024*1024)}
        LocalFileIndex(context).use{index->
            val report=index.build(fs,root,LocalDocumentParser(context))
            assertContains(report,"skipped=4");assertContains(report,"excluded=2")
            assertContains(report,"skipped_reasons=no_text:1,parse_failed:1,too_large:1,unsupported_format:1")
            assertContains(index.status(),"excluded_reasons=hidden:1,path_policy:1")
            assertFalse(report.contains("unsupported.jpg"))
        }
    }
    @Test fun v1IndexUpgradePreservesBothTablesAndStartsWithNoBuildLog(){
        val root=temp.newFolder("v1");val fs=SafeFileSystem(root)
        val legacy=File(root,"legacy.txt").apply{writeText("upgradeword jdtest")}
        context.openOrCreateDatabase("file-index.db",Context.MODE_PRIVATE,null).use{db->
            db.execSQL("CREATE TABLE files(path TEXT PRIMARY KEY,modified INTEGER,size INTEGER)")
            db.execSQL("CREATE VIRTUAL TABLE content USING fts4(path,body)")
            db.execSQL("INSERT INTO files(path,modified,size) VALUES(?,?,?)",arrayOf(legacy.path,legacy.lastModified(),legacy.length()))
            db.execSQL("INSERT INTO content(path,body) VALUES(?,?)",arrayOf(legacy.path,legacy.readText()))
            db.version=1
        }
        LocalFileIndex(context).use{index->
            assertEquals(2,index.readableDatabase.version)
            assertContains(index.status(),"indexed_files=1")
            assertContains(index.search(fs,"upgradeword"),legacy.path)
            assertContains(index.search(fs,"TEST"),legacy.path)
            assertContains(index.explain(null,10),"尚无索引构建记录")
        }
    }

    @Test fun indexExplainPersistsCountsAndSamplePathsAndReplacesTheLastLog(){
        val root=temp.newFolder("explain");val fs=SafeFileSystem(root)
        val hidden=File(root,".hidden.txt").apply{writeText("private")}
        val unsupported=File(root,"unsupported.jpg").apply{writeText("unsupported")}
        val blank=File(root,"blank.txt").apply{writeText(" \n")}
        LocalFileIndex(context).use{index->
            assertContains(index.explain(null,10),"尚无索引构建记录")
            assertContains(index.status(),"index_explain")
            index.build(fs,root,LocalDocumentParser(context))
        }
        LocalFileIndex(context).use{index->
            val report=index.explain(" ",10)
            listOf("excluded=1","inaccessible=0","skipped=2","excluded/hidden=1","skipped/unsupported_format=1","skipped/no_text=1",hidden.path,unsupported.path,blank.path).forEach{assertContains(report,it)}
            val filtered=index.explain("no_text",10)
            assertContains(filtered,blank.path)
            assertFalse(filtered.contains(unsupported.name))
            assertFalse(filtered.contains(hidden.name))
            listOf(hidden,unsupported,blank).forEach{assertTrue(it.delete())}
            index.build(fs,root,LocalDocumentParser(context))
            assertContains(index.explain(null,10),"skipped=0")
            assertContains(index.explain("no_text",10),"没有该原因")
        }
    }

    @Test fun indexExplainClampsSamplesWithoutClampingCounts(){
        val root=temp.newFolder("sample-cap");val fs=SafeFileSystem(root)
        repeat(52){File(root,".sample-$it.txt").writeText("hidden")}
        LocalFileIndex(context).use{index->
            index.build(fs,root,LocalDocumentParser(context))
            val max=index.explain("hidden",100)
            assertContains(max,"excluded/hidden=52")
            assertEquals(50,max.lineSequence().count{it.contains(".sample-")})
            assertEquals(1,index.explain("hidden",0).lineSequence().count{it.contains(".sample-")})
        }
    }

    @Test fun indexExplainStoresPartialBuildWithAnInaccessibleSubtree(){
        val root=temp.newFolder("inaccessible");val fs=SafeFileSystem(root)
        val directories=listOf("a","b").map{name->File(root,name).apply{
            assertTrue(mkdir());File(this,"entry.txt").writeText("available")
        }}
        var missing:File?=null
        LocalFileIndex(context).use{index->
            val result=index.buildWithParser(fs,root){file->
                missing=directories.single{it.canonicalFile!=file.parentFile?.canonicalFile}
                assertTrue(missing!!.deleteRecursively())
                file.readText()
            }
            assertContains(result,"部分完成")
        }
        LocalFileIndex(context).use{index->
            val report=index.explain("directory_unreadable",10)
            assertContains(report,"inaccessible/directory_unreadable=1")
            assertContains(report,checkNotNull(missing).canonicalPath)
        }
    }

    @Test fun parserFailureDoesNotRollBackOtherSuccessfullyIndexedFiles(){
        val root=temp.newFolder("partial");File(root,"good.txt").writeText("successfulpartialindex")
        File(root,"bad.txt").writeText("unparseable");val fs=SafeFileSystem(root)
        LocalFileIndex(context).use{index->
            val result=index.buildWithParser(fs,root){file->if(file.name=="bad.txt")error("fixture parser failure") else file.readText()}
            assertTrue(result.contains("updated=1"));assertTrue(result.contains("skipped=1"))
            assertTrue(index.search(fs,"successfulpartialindex").contains("good.txt"))
        }
    }
    @Test fun auditRetainsTokensForWritesAndUndoWithoutLeakingBodies(){
        ToolAuditStore(context).use{audit->
            val token=java.util.UUID.randomUUID().toString()
            audit.record("doc_edit","""{"content":"private-body"}""","saved\nundo_token=$token")
            audit.record("audit_undo","""{"undo_token":"$token"}""","restored")
            val rows=kotlinx.serialization.json.Json.parseToJsonElement(audit.query()).let{it as kotlinx.serialization.json.JsonArray}
            assertEquals(2,rows.take(2).count{it.toString().contains(token)});assertFalse(rows.toString().contains("private-body"))
        }
    }
    @Test fun auditDoesNotPersistContentOrApiKeys(){
        ToolAuditStore(context).use{audit->
            audit.record("file_write","""{"path":"a.txt","content":"secretfilebody","api_key":"sk-secret-test"}""","secretfilebody")
            val records=audit.query();assertFalse(records.contains("secretfilebody"));assertFalse(records.contains("sk-secret-test"));assertTrue(records.contains("redacted"))
        }
    }
}
