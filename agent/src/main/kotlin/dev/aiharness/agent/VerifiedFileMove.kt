package dev.aiharness.agent

import java.io.File
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption.*

/** Exclusive staged copy, fsync + hash validation before publishing or removing source. */
class VerifiedFileMove(private val rename:(File,File)->Boolean={a,b->a.renameTo(b)}) {
    fun staging(target:File,hash:String):File {
        val identity=java.security.MessageDigest.getInstance("SHA-256").digest((target.absolutePath+hash).toByteArray()).joinToString(""){"%02x".format(it)}
        return File(target.parentFile,".aih-transfer-$identity.part")
    }
    fun move(source:File,target:File,expectedHash:String,modified:Long) {
        require(source.isFile && FileOperations.hash(source)==expectedHash){"MOVE_SOURCE_CHANGED：${source.path}"}
        require(!target.exists()){"MOVE_TARGET_EXISTS：${target.path}"}
        val staged=staging(target,expectedHash)
        require(!Files.isSymbolicLink(staged.toPath())){"MOVE_STAGE_SYMLINK"}
        if(!staged.exists() && rename(source,target))return
        if(staged.exists())require(staged.isFile && FileOperations.hash(staged)==expectedHash){"MOVE_INTERRUPTED_COPY：源保留，请用archive_undo清理中断副本：${staged.path}"}
        else FileChannel.open(staged.toPath(),CREATE_NEW,WRITE).use{channel->source.inputStream().use{it.copyTo(Channels.newOutputStream(channel))};channel.force(true)}
        check(staged.length()==source.length() && FileOperations.hash(staged)==expectedHash){"MOVE_COPY_VERIFY_FAILED：源保留，可archive_undo：${source.path}"}
        check(source.isFile && FileOperations.hash(source)==expectedHash){"MOVE_SOURCE_CHANGED_DURING_COPY：源和临时副本保留，请核对：${source.path}"}
        staged.setLastModified(modified)
        Files.move(staged.toPath(),target.toPath())
        check(source.isFile && FileOperations.hash(source)==expectedHash){"MOVE_SOURCE_CHANGED_BEFORE_DELETE：两份文件保留：${source.path}"}
        check(source.delete()){"MOVE_SOURCE_DELETE_FAILED：已校验两份副本均保留；可撤销：${source.path}"}
    }
    fun removeStaging(target:File,hash:String){val staged=staging(target,hash);if(staged.exists()){require(staged.isFile && !Files.isSymbolicLink(staged.toPath()));check(staged.delete()){"MOVE_STAGE_CLEANUP_FAILED：${staged.path}"}}}
}
