package dev.aiharness.toolchain.embedded

import android.content.Context
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipInputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Imports an explicitly requested, signature-authenticated private pipe; never exports to shared storage. */
class ProjectSigningStore(private val context: Context) {
    private val root=File(context.filesDir,"embedded-toolchain/signing")
    fun has(project:String):Boolean = File(root,"$project/key.p12").isFile && File(root,"$project/password").isFile
    fun importArchive(input:InputStream, verify:(File,File)->Unit):Int {
        val parent=File(context.filesDir,"embedded-toolchain/migrations").apply{mkdirs()}
        val staging=File(parent,UUID.randomUUID().toString()).apply{check(mkdir())}
        try {
            val entries=linkedMapOf<String,ByteArray>();var total=0L
            ZipInputStream(input).use { zip ->
                while(true) {
                    val item=zip.nextEntry ?: break
                    require(!item.isDirectory && Regex("[a-z][a-z0-9_-]{0,47}\\.(p12|password)").matches(item.name) && !entries.containsKey(item.name) && entries.size<256){"SIGNING_ARCHIVE_INVALID"}
                    val output=java.io.ByteArrayOutputStream();val buffer=ByteArray(8192)
                    while(true){val count=zip.read(buffer);if(count<0)break;require(output.size()+count<=262144){"SIGNING_ARCHIVE_SIZE"};output.write(buffer,0,count)}
                    val bytes=output.toByteArray();total+=bytes.size
                    require(bytes.isNotEmpty() && bytes.size<=262144 && total<=16L*1024*1024){"SIGNING_ARCHIVE_SIZE"}
                    if(item.name.endsWith(".password"))require(bytes.size<=256){"SIGNING_PASSWORD_INVALID"}
                    entries[item.name]=bytes
                }
            }
            val projects=entries.keys.map{it.substringBeforeLast('.')}.toSet()
            require(projects.all{entries.containsKey("$it.p12") && entries.containsKey("$it.password")}){"SIGNING_ARCHIVE_PAIR_MISSING"}
            val pending=mutableListOf<Pair<File,File>>()
            for(project in projects) {
                val directory=File(staging,project).apply{mkdir()};val key=File(directory,"key.p12");val password=File(directory,"password")
                key.writeBytes(entries.getValue("$project.p12"));password.writeBytes(entries.getValue("$project.password"))
                verify(key,password)
                val destination=File(root,project)
                if(destination.exists()) {
                    require(File(destination,"key.p12").isFile && File(destination,"password").isFile && File(destination,"key.p12").readBytes().contentEquals(key.readBytes()) && File(destination,"password").readBytes().contentEquals(password.readBytes())){"SIGNING_IMPORT_CONFLICT:$project"}
                } else pending+=directory to destination
            }
            root.mkdirs()
            // Key/password pairs become visible together; interruption can be retried without replacing existing keys.
            pending.forEach{(from,to)->Files.move(from.toPath(),to.toPath(),StandardCopyOption.ATOMIC_MOVE)}
            return projects.size
        } finally {
            check(staging.canonicalFile.parentFile==parent.canonicalFile)
            staging.deleteRecursively()
        }
    }
}
