package dev.aiharness.device

import android.content.Context
import android.os.Environment
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.agent.StorageFiles
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

@Singleton
class ApkProjectWorkspace @Inject constructor(@ApplicationContext private val context:Context,private val capabilities:CapabilityBroker){
    private val prefs=context.getSharedPreferences("apk-project-workspace",0)
    internal val mutex=Mutex()
    val defaultPath get()=File(Environment.getExternalStorageDirectory(),"Project").absolutePath
    val configuredPath get()=prefs.getString("root",null).orEmpty().ifBlank{defaultPath}
    val legacyRoot get()=File(context.filesDir,"agent-files/apk-projects")
    private fun allowed(raw:String):File{
        require(raw.isNotBlank() && raw.length<=1024 && File(raw).isAbsolute && raw.none{it=='\u0000'||it=='\n'||it=='\r'} && raw.split('/').none{it==".."}){"PROJECT_WORKSPACE_PATH_INVALID"}
        val selected=File(raw).canonicalFile;val shared=Environment.getExternalStorageDirectory().canonicalFile
        require(selected.path.startsWith(shared.path+File.separator) && selected!=shared && selected.relativeTo(shared).invariantSeparatorsPath.split('/').none{it=="Android" || it.startsWith('.')}){"请选择内部存储下的普通子目录，不能选择存储根目录、Android或隐藏目录"}
        var current:File?=File(raw).absoluteFile
        while(current!=null && current.path.startsWith(shared.path)){require(!Files.isSymbolicLink(current.toPath())){"PROJECT_WORKSPACE_SYMLINK_REJECTED"};current=current.parentFile}
        return selected
    }
    private fun requireAccess(){check(capabilities.granted("files")){"PROJECT_STORAGE_PERMISSION_REQUIRED：请在工程工作区授权内部存储文件访问；不会自动退回隐藏目录"}}
    /** Caller holds mutex during operations; the root cannot change during a build. */
    internal fun root():File{
        requireAccess();val root=allowed(configuredPath);check(root.isDirectory || root.mkdirs()){"无法创建工程目录：${root.path}"}
        if(!prefs.getBoolean("legacy_imported",false)){
            copyProjects(legacyRoot,root)
            check(prefs.edit().putBoolean("legacy_imported",true).commit())
        }
        return root
    }
    internal fun project(name:String):File{
        require(Regex("[a-z][a-z0-9_-]{0,47}").matches(name)){"PROJECT_NAME_INVALID"}
        val root=root();val f=File(root,name);require(!Files.isSymbolicLink(f.toPath()) && f.canonicalFile.parentFile==root.canonicalFile){"PROJECT_PATH_INVALID"};return f
    }
    private fun checkedFiles(source:File,enforceCopyLimit:Boolean=true):List<File>{
        require(!Files.isSymbolicLink(source.toPath())){"PROJECT_SYMLINK_REJECTED"}
        val files=source.walkTopDown().onEnter{dir->require(!Files.isSymbolicLink(dir.toPath()) && (dir==source || dir.canonicalPath.startsWith(source.canonicalPath+File.separator))){"PROJECT_SYMLINK_REJECTED"};true}.onFail{_,error->throw error}.filter{entry->
            require(!Files.isSymbolicLink(entry.toPath())){"PROJECT_SYMLINK_REJECTED"}
            entry.isFile
        }.take(8193).toList()
        require(files.size<=8192 && (!enforceCopyLimit || files.sumOf{it.length()}<=512L*1024*1024)){"工程超过迁移限制（8192文件/512MiB）"}
        files.forEach{require(!Files.isSymbolicLink(it.toPath()) && it.canonicalPath.startsWith(source.canonicalPath+File.separator)){"PROJECT_SYMLINK_REJECTED"}}
        return files
    }
    private fun projectsAt(root:File)=root.listFiles().orEmpty().filter{Regex("[a-z][a-z0-9_-]{0,47}").matches(it.name) && it.isDirectory && (File(it,"project.json").isFile || File(it,"video-project.json").isFile)}
    private fun sameProject(a:File,b:File):Boolean{val left=checkedFiles(a).associateBy{it.relativeTo(a).invariantSeparatorsPath};val right=checkedFiles(b).associateBy{it.relativeTo(b).invariantSeparatorsPath};return left.keys==right.keys && left.all{(path,file)->DevelopmentDownloads.sha256(file)==DevelopmentDownloads.sha256(right.getValue(path))}}
    private fun copyProjects(source:File,dest:File,directories:List<File> = projectsAt(source)){
        if(!source.isDirectory || source.canonicalFile==dest.canonicalFile)return
        require(!dest.canonicalPath.startsWith(source.canonicalPath+File.separator) && !source.canonicalPath.startsWith(dest.canonicalPath+File.separator)){"工程根目录不能互相嵌套"}
        val projects=directories
        projects.forEach{project->val target=File(dest,project.name);require(!target.exists() || sameProject(project,target)){"PROJECT_WORKSPACE_CONFLICT：${project.name}；同名内容不同，原目录和设置均保留"}}
        for(project in projects){
            val target=File(dest,project.name);if(target.exists())continue
            val stage=File(dest,".aih-copy-${UUID.randomUUID()}");check(stage.mkdir())
            try{
                val before=checkedFiles(project).associate{it.relativeTo(project).invariantSeparatorsPath to DevelopmentDownloads.sha256(it)}
                for((path,hash) in before){val sourceFile=File(project,path);val output=File(stage,path);output.parentFile!!.mkdirs();sourceFile.copyTo(output);check(DevelopmentDownloads.sha256(output)==hash){"PROJECT_COPY_VERIFY_FAILED"}}
                check(before==checkedFiles(project).associate{it.relativeTo(project).invariantSeparatorsPath to DevelopmentDownloads.sha256(it)}){"PROJECT_CHANGED_DURING_COPY"}
                check(!target.exists()){"PROJECT_WORKSPACE_CONFLICT"};Files.move(stage.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE)
            }finally{if(stage.exists())stage.deleteRecursively()}
        }
    }
    suspend fun changeRoot(path:String)=withContext(Dispatchers.IO){mutex.withLock{
        val old=root();val selected=allowed(path.trim());requireAccess();check(selected.isDirectory || selected.mkdirs()){"无法创建目录"}
        copyProjects(old,selected)
        val oldTrash=File(old,".aih-trash");require(!Files.isSymbolicLink(oldTrash.toPath()))
        if(oldTrash.isDirectory){val newTrash=File(selected,".aih-trash");require(!Files.isSymbolicLink(newTrash.toPath()));check(newTrash.isDirectory || newTrash.mkdir());copyProjects(oldTrash,newTrash,oldTrash.listFiles().orEmpty().filter{it.isDirectory && it.name.matches(Regex("[a-z][a-z0-9_-]{0,47}--[a-f0-9-]{36}"))})}
        check(prefs.edit().putString("root",selected.path).commit())
        trashRootGeneration++
        "工程目录已切换到 ${selected.path}；已复制校验工程，原目录保留。工程更新请以当前目录为准。"
    }}
    /** Count only recognized APK/video projects and their trash; never initialize or migrate the root. */
    internal suspend fun storageUsage(): StorageFiles.Size? = withContext(Dispatchers.IO) { mutex.withLock {
        if (!capabilities.granted("files")) return@withLock null
        val directory = allowed(configuredPath)
        StorageFiles.measure(directory) { child ->
            Files.isDirectory(child.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
                (child.name == ".aih-trash" || child.name.matches(Regex("[a-z][a-z0-9_-]{0,47}")) &&
                    listOf("project.json", "video-project.json").any {
                        Files.isRegularFile(File(child, it).toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    })
        }
    } }

    suspend fun entries():List<ProjectEntry> = withContext(Dispatchers.IO){mutex.withLock{val root=root();projectsAt(root).filter{File(it,"project.json").isFile}.sortedBy{it.name}.map{ProjectEntry(it.name,it.path,File(it,"build/app-signed.apk").isFile)}}}
    suspend fun files(name:String):String=withContext(Dispatchers.IO){mutex.withLock{val root=project(name);checkedFiles(root).take(500).joinToString("\n"){it.relativeTo(root).invariantSeparatorsPath+" (${it.length()} B)"}}}
    private var trashRootGeneration = 0L // Guarded by mutex; invalidates previews even after switching away and back.
    private fun trashDirectory()=File(root(),".aih-trash").also{ProjectTrash.identity(it)}
    private fun kind(video:Boolean) = if(video) ProjectTrash.Kind.VIDEO else ProjectTrash.Kind.APK

    // Reading or cleaning trash must not trigger root initialization or the legacy import.
    private fun trashLocationLocked(): ProjectTrash.Location {
        requireAccess()
        val root=allowed(configuredPath)
        val dir=File(root,".aih-trash")
        return ProjectTrash.Location(ProjectTrash.Root(root,trashRootGeneration,ProjectTrash.identity(root)),dir,ProjectTrash.identity(dir))
    }
    private fun trashRowsLocked(kind: ProjectTrash.Kind, videoTitle: (File) -> String = { "" }): List<ProjectTrash.Entry> =
        ProjectTrash.entries(trashLocationLocked(), kind, videoTitle)

    internal suspend fun trashRows(type: ProjectTrash.Kind, videoTitle: (File) -> String = { "" }) =
        withContext(Dispatchers.IO) { mutex.withLock { trashRowsLocked(type, videoTitle) } }

    internal suspend fun previewTrash(type: ProjectTrash.Kind, selection: ProjectTrash.Entry?, videoTitle: (File) -> String = { "" }) =
        withContext(Dispatchers.IO) { mutex.withLock {
            val rows = trashRowsLocked(type, videoTitle)
            val selected = if (selection == null) rows else listOf(rows.singleOrNull { it == selection }
                ?: error("TRASH_SNAPSHOT_CHANGED"))
            ProjectTrash.preview(selected, isPartition = selection == null)
        } }

    internal suspend fun purgeTrash(type: ProjectTrash.Kind, preview: ProjectTrash.Preview, videoTitle: (File) -> String = { "" }) =
        withContext(Dispatchers.IO) { mutex.withLock {
            check(preview.entries.isNotEmpty() && preview.entries.all { it.kind == type }) { "PROJECT_TRASH_TYPE_MISMATCH" }
            val rows = trashRowsLocked(type, videoTitle)
            ProjectTrash.purge(preview, if (preview.isPartition) rows else rows.filter { it.token == preview.entries.single().token },
                location = ::trashLocationLocked)
        } }

    internal suspend fun restoreTrash(type: ProjectTrash.Kind, entry: ProjectTrash.Entry) =
        withContext(Dispatchers.IO) { mutex.withLock {
            check(entry.kind == type && entry.location == trashLocationLocked()) { "TRASH_SNAPSHOT_CHANGED" }
            restoreLocked(entry.token, type == ProjectTrash.Kind.VIDEO)
        } }

    suspend fun trash(name:String):String=withContext(Dispatchers.IO){mutex.withLock{trashLocked(name,false)}}
    internal fun trashLocked(name:String,video:Boolean):String {
        val source=project(name);require(ProjectTrash.restorable(source,kind(video))){"工程不存在或类型不匹配"};checkedFiles(source, enforceCopyLimit=!video)
        val trash=trashDirectory();check(trash.isDirectory || trash.mkdir())
        val token="${name}--${UUID.randomUUID()}"
        val target=File(trash,token)
        Files.move(source.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE)
        target.setLastModified(System.currentTimeMillis()) // Old rows use their existing directory timestamp.
        return token
    }
    suspend fun trashed():List<String> = trashRows(ProjectTrash.Kind.APK).map { it.token }
    suspend fun restore(token:String)=withContext(Dispatchers.IO){mutex.withLock{restoreLocked(token,false);Unit}}
    internal fun restoreLocked(token:String,video:Boolean):String {
        val name=ProjectTrash.projectName(token) ?: error("回收站条目标识无效")
        val location=trashLocationLocked()
        val source=File(location.directory,token)
        require(ProjectTrash.restorable(source,kind(video))){"回收站工程不可恢复；若已开始清理，请重新预览后继续清理"}
        checkedFiles(source, enforceCopyLimit=!video)
        val target=File(location.root.path,name)
        require(Files.notExists(target.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS)){"同名工程已存在，不能覆盖恢复"}
        Files.move(source.toPath(),target.toPath())
        return name
    }
    fun status():String=buildJsonObject{put("path",configuredPath);put("default_path",defaultPath);put("storage_access",capabilities.granted("files"));put("legacy_imported",prefs.getBoolean("legacy_imported",false));put("legacy_path",legacyRoot.path);put("projects",buildJsonArray{if(capabilities.granted("files"))projectsAt(allowed(configuredPath)).sortedBy{it.name}.forEach{add(it.name)}});put("management","工作区→工程：修改目录、查看工程文件、移入回收站和恢复；切换复制校验后保留旧目录")}.toString()
    data class ProjectEntry(val name:String,val path:String,val built:Boolean)
}
