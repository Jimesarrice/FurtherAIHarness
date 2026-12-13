package dev.aiharness.toolchain

import android.content.Context
import android.os.Bundle
import android.os.ParcelFileDescriptor
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Called only after the provider's signature permission check, on explicit host migration request. */
object SigningKeyExport {
    fun export(context:Context):Bundle {
        val directory=File(context.filesDir,"signing")
        val keys=directory.listFiles().orEmpty().filter{it.isFile && it.name.matches(Regex("[a-z][a-z0-9_-]{0,47}\\.p12"))}.sortedBy{it.name}
        require(keys.size<=128){"TOO_MANY_SIGNING_KEYS"}
        val entries=keys.flatMap{key->val password=File(directory,key.name.removeSuffix(".p12")+".password");require(key.length() in 1..262144 && password.isFile && password.length() in 1..256){"SIGNING_PAIR_INVALID"};listOf(key,password)}
        require(entries.sumOf{it.length()}<=16L*1024*1024)
        val pipe=ParcelFileDescriptor.createPipe()
        Thread {
            runCatching{ZipOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])).use{zip->entries.forEach{file->zip.putNextEntry(ZipEntry(file.name));file.inputStream().use{it.copyTo(zip)};zip.closeEntry()}}}
            runCatching{pipe[1].close()}
        }.apply{isDaemon=true;name="signing-migration-export";start()}
        return Bundle().apply{putInt("protocol",1);putInt("project_count",keys.size);putParcelable("keys",pipe[0])}
    }
}
