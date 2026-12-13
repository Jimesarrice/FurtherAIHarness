package dev.aiharness.agent

import dev.aiharness.core.engine.ManagedWorkspacePaths
import java.io.File
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.PriorityQueue
import java.util.UUID
import kotlinx.serialization.json.*

/** Accessed under FileOperations' lock. The ledger contains metadata, never document bytes. */
internal class ManagedDocumentExports(
    private val workspace: File,
    private val identity: (File) -> String?,
    private val beforePublish: (File) -> Unit,
    private val namespace: FileNamespace,
    private val afterMove: (File) -> Unit,
    private val writeRecord: (File, JsonObject) -> Unit,
) {
    enum class Phase { WRITING, READY, LINKING, MOVING, PUBLISHED, ABANDONED }
    data class Stage(val directory: String, val inode: String)
    // Version 2 separates the recovery copy from the candidate consumed by rename.
    data class Move(val source: String, val destination: String, val candidateInode: String,
        val candidate: FileEvidence?, val recovery: FileEvidence?) {
        fun encode() = buildJsonObject {
            put("source", source); put("destination", destination); put("candidate_inode", candidateInode)
            candidate?.let { put("candidate", it.encode()) }; recovery?.let { put("recovery", it.encode()) }
        }
        companion object {
            fun read(data: JsonObject) = Move(data.str("source"), data.str("destination"), data.str("candidate_inode"),
                data["candidate"]?.jsonObject?.let(FileEvidence::read), data["recovery"]?.jsonObject?.let(FileEvidence::read))
        }
    }
    data class Record(val id: String, val name: String, val binding: List<String>, val version: String,
        val identity: String, val sha256: String, val bytes: Long, val modified: Long, val undo: String = "",
        val phase: Phase = Phase.PUBLISHED, val stage: Stage? = null, val move: Move? = null, val installed: FileEvidence? = null) {
        fun encode() = buildJsonObject {
            put("producer", "doc_export"); put("name", name); put("version", version)
            put("identity", identity); put("sha256", sha256); put("bytes", bytes); put("modified", modified)
            put("binding", JsonArray(binding.map(::JsonPrimitive))); put("undo", undo); put("phase", phase.name)
            stage?.let { put("stage_directory", it.directory); put("stage_inode", it.inode) }
            move?.let { put("publish_move_v2", it.encode()) }
            installed?.let { put("installed_v2", it.encode()) }
        }
    }
    data class Page(val records: List<Record>, val next: String?)

    fun publish(title: String, format: String, bytes: ByteArray): File {
        require(format == "pdf" || format == "docx") { "仅支持受管 PDF 或 DOCX 导出" }
        require(bytes.isNotEmpty() && bytes.size <= FileOperations.MAX_ARCHIVE) { "受管导出大小超出限制" }
        namespace.requireAvailable()
        val id = UUID.randomUUID().toString()
        val titlePart = title.removeSuffix(".md").replace(UNSAFE_NAME, "_").trim().trimStart('.').take(48).ifBlank { "document" }
        val dir = directory(create = true)
        val binding = binding(dir)
        val targetParent = namespace.bind(dir)
        val entry = File(ledger(create = true), "$id.json")
        check(Files.notExists(entry.toPath(), NOFOLLOW_LINKS)) { CHANGED }
        val stageDir = privateDir("managed-stage", create = true)
        val sourceParent = namespace.bind(stageDir)
        checkPendingBeforePublish()
        val stage = File(stageDir, "$id.part")
        val candidate = File(stageDir, "$id.candidate")
        Files.createFile(stage.toPath())
        Files.createFile(candidate.toPath())
        val writing = Record(id, "$titlePart-$id.$format", binding, "", "", "", bytes.size.toLong(), 0,
            phase = Phase.WRITING, stage = Stage(key(stageDir), stageInode(stage)),
            move = Move(sourceParent.id, targetParent.id, stageInode(candidate), null, null))
        namespace.sync(sourceParent)
        save(writing)
        val hash = hex(sha256().digest(bytes))
        fun complete(file: File, inode: String): FileEvidence {
            FileChannel.open(file.toPath(), WRITE, NOFOLLOW_LINKS).use { channel ->
                check(stageInode(file) == inode && namespace.bind(stageDir) == sourceParent) { CHANGED }
                Channels.newOutputStream(channel).write(bytes)
                channel.force(true)
            }
            return namespace.evidence(sourceParent, file.name).also {
                check(it.sha == hash && it.bytes == bytes.size.toLong() && stageInode(file) == inode) { CHANGED }
            }
        }
        // Write the independent recovery copy first. A WRITING receipt is never treated as published.
        val recovery = complete(stage, checkNotNull(writing.stage).inode)
        val installed = complete(candidate, checkNotNull(writing.move).candidateInode)
        val ready = writing.copy(identity = key(candidate), sha256 = hash, installed = installed,
            modified = StorageFiles.attributes(candidate.toPath()).lastModifiedTime().toMillis(), phase = Phase.READY,
            move = writing.move.copy(candidate = installed, recovery = recovery))
        namespace.sync(sourceParent)
        namespace.sync(targetParent)
        save(ready)
        val output = target(ready)
        beforePublish(output)
        check(target(ready) == output && namespace.matches(sourceParent, candidate.name, installed) &&
            namespace.matches(sourceParent, stage.name, recovery)) { CHANGED }
        val moving = ready.copy(phase = Phase.MOVING).also { save(it) }
        when (val outcome = namespace.move(sourceParent, candidate.name, installed.stamp, targetParent, output.name)) {
            FileNamespace.Outcome.MOVED -> Unit
            FileNamespace.Outcome.EXISTS, FileNamespace.Outcome.NOT_MOVED -> {
                val failure = if (outcome == FileNamespace.Outcome.EXISTS) FileAlreadyExistsException(output.path)
                    else UnsupportedOperationException("FILE_NAMESPACE_NOT_MOVED")
                runCatching { abandonMove(moving) }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
            FileNamespace.Outcome.UNCERTAIN -> throw java.io.IOException("FILE_NAMESPACE_OUTCOME_UNCERTAIN")
        }
        afterMove(output)
        check(reconcile(moving) { null }?.phase == Phase.PUBLISHED) { CHANGED }
        check(target(moving) == output && namespace.matches(targetParent, output.name, installed)) { CHANGED }
        return output
    }

    /** Keyset page over stable record IDs. Bound retained names and inspected records, not enumeration. */
    fun list(after: String?, activeUndo: (Record) -> Boolean, verifiedBackup: (Record) -> BoundFile?): Page {
        require(after == null || ID.matches(after))
        val ledger = ledger()
        if (Files.notExists(ledger.toPath(), NOFOLLOW_LINKS)) return Page(emptyList(), null)
        val keys = PriorityQueue<String>(PAGE_SIZE + 1, reverseOrder())
        Files.newDirectoryStream(ledger.toPath(), "*.json").use { paths ->
            for (p in paths) {
                val id = p.toFile().nameWithoutExtension
                if (ID.matches(id) && (after == null || id > after)) {
                    if (keys.size <= PAGE_SIZE) keys.add(id)
                    else if (id < keys.peek()) { keys.poll(); keys.add(id) }
                }
            }
        }
        val ordered = keys.sorted()
        val window = ordered.take(PAGE_SIZE)
        val records = window.mapNotNull { id ->
            runCatching {
                val record = reconcile(read(id), verifiedBackup) ?: return@runCatching null
                record.takeIf { !activeUndo(it) && (it.phase in PENDING ||
                    it.phase == Phase.PUBLISHED && matches(it, target(it))) }
            }.getOrNull()
        }
        return Page(records, if (ordered.size > PAGE_SIZE) window.last() else null)
    }

    /** A missing or changed staging path is not permission to clean another file. */
    fun reconcile(record: Record, verifiedBackup: (Record) -> BoundFile?): Record? {
        if (record.move != null) return reconcileMove(record, verifiedBackup)
        if (record.stage == null) return record.also { check(it.phase == Phase.PUBLISHED) { CHANGED } }
        val stage = stagePath(record)
        val staging = namespace.bind(stage.parentFile)
        val missing = namespace.absent(staging, stage.name)
        if (!missing) check(isOwnStage(record, stage)) { CHANGED }
        if (record.phase == Phase.ABANDONED) { finishAbandoned(record, stage); return null }
        if (record.phase == Phase.PUBLISHED && missing) {
            durablePublishedCleanup(record, staging)
            return record
        }
        val output = target(record)
        val outputMissing = Files.notExists(output.toPath(), NOFOLLOW_LINKS)
        if (record.phase == Phase.WRITING) {
            check(outputMissing && record.undo.isEmpty()) { CHANGED }
            abandon(record, stage)
            return null
        }
        val live = namespace.bind(output.parentFile)
        val survivor = boundSurvivor(record, live, output.name) ?: verifiedBackup(record)
        if (survivor != null) {
            val recovery = if (missing) null else checkNotNull(boundSurvivor(record, staging, stage.name)) { CHANGED }
            val published = record.copy(phase = Phase.PUBLISHED)
            commitSurvivor(published, output, staging, live, survivor, recovery)
            return published
        }
        if (record.phase == Phase.READY && outputMissing && record.undo.isEmpty() && !missing && matches(record, stage, contents = true)) {
            abandon(record, stage)
            return null
        }
        if (record.phase == Phase.LINKING && canDiscardPending(record, stage)) return record
        error(CHANGED)
    }

    private fun moveParents(record: Record): Pair<FileNamespace.Parent, FileNamespace.Parent> {
        val move = checkNotNull(record.move)
        return namespace.rebind(stagePath(record).parentFile, move.source) to
            namespace.rebind(target(record).parentFile, move.destination)
    }

    private fun candidateName(record: Record) = "${record.id}.candidate"

    private fun reconcileMove(record: Record, verifiedBackup: (Record) -> BoundFile?): Record? {
        val move = checkNotNull(record.move)
        val (from, to) = moveParents(record)
        val stage = stagePath(record)
        val candidate = from.entry(candidateName(record))
        val output = to.entry(record.name)
        val gone = namespace.absent(from, candidate.name)
        when (record.phase) {
            Phase.ABANDONED -> { finishAbandonedMove(record, from); return null }
            Phase.WRITING, Phase.READY -> {
                // No rename was attempted; retire only this exact pair of private files.
                abandonMove(record)
                return null
            }
            Phase.MOVING, Phase.PUBLISHED -> Unit
            else -> error(CHANGED)
        }
        val recoveryMissing = namespace.absent(from, stage.name)
        if (record.phase == Phase.PUBLISHED && recoveryMissing && gone) {
            durablePublishedCleanup(record, from)
            return record
        }
        val installed = checkNotNull(move.candidate)
        val recovery = checkNotNull(move.recovery)
        if (gone) {
            val survivor = boundSurvivor(record, to, output.name) ?: verifiedBackup(record)
            if (survivor != null) {
                val published = record.copy(phase = Phase.PUBLISHED)
                commitSurvivor(published, output, from, to, survivor,
                    if (recoveryMissing) null else BoundFile(from, stage.name, recovery)) {
                    check(namespace.absent(from, candidate.name)) { CHANGED }
                }
                return published
            }
        }
        if (record.phase == Phase.MOVING && namespace.matches(from, stage.name, recovery)) return record
        error(CHANGED)
    }

    internal fun boundSurvivor(record: Record, parent: FileNamespace.Parent, name: String): BoundFile? = runCatching {
        val proof = record.installed ?: namespace.evidence(parent, name).also {
            check(matches(record, parent.entry(name), contents = true)) { CHANGED }
        }
        BoundFile(parent, name, proof).also { it.verify(namespace) }
    }.getOrNull()

    private fun commitSurvivor(record: Record, output: File, staging: FileNamespace.Parent,
        live: FileNamespace.Parent, survivor: BoundFile, recovery: BoundFile?, extra: () -> Unit = {}) {
        fun verify() {
            check(target(record) == output && namespace.bind(live.directory) == live &&
                namespace.bind(staging.directory) == staging && stagePath(record).parentFile == staging.directory) { CHANGED }
            extra()
            recovery?.verify(namespace)
            survivor.verify(namespace)
        }
        verify()
        namespace.syncBoth(staging, live)
        if (survivor.parent != staging && survivor.parent != live) namespace.sync(survivor.parent)
        verify()
        // Even an observed PUBLISHED record may not have survived its previous parent sync.
        save(record)
        verify()
        if (recovery != null) namespace.remove(staging, recovery.name, recovery.evidence.stamp)
        durablePublishedCleanup(record, staging)
    }

    internal class PublishedCleanup(val receipt: JsonElement, private val checkAbsent: () -> Unit) {
        fun verifyAbsent() = checkAbsent()
    }

    fun durablePublishedCleanup(record: Record, staging: FileNamespace.Parent? = null): PublishedCleanup {
        check(record.phase == Phase.PUBLISHED) { CHANGED }
        val stage = record.stage
        if (stage == null) {
            check(record.move == null && staging == null) { CHANGED }
            return durablePublishedCleanup(record.id, JsonNull)
        }
        val parent = staging ?: namespace.bind(stageDirectory(stage.directory))
        val binding = buildJsonObject {
            put("directory", stage.directory)
            put("parent", record.move?.source ?: parent.id)
            put("candidate", record.move != null)
        }
        return durablePublishedCleanup(record.id, binding, parent)
    }

    // The purge receipt preserves this binding if retirement is interrupted after the
    // publication ledger has already been unlinked. JsonNull means no staging was recorded.
    fun durablePublishedCleanup(id: String, receipt: JsonElement, staging: FileNamespace.Parent? = null): PublishedCleanup {
        check(ID.matches(id)) { CHANGED }
        if (receipt == JsonNull) return PublishedCleanup(receipt) {}
        val binding = receipt.jsonObject
        val directory = binding.str("directory")
        val expected = binding.str("parent")
        val hasCandidate = binding.getValue("candidate").jsonPrimitive.boolean
        val parent = staging ?: namespace.rebind(stageDirectory(directory), expected)
        check(parent.id == expected) { CHANGED }
        fun verify() {
            check(stageDirectory(directory) == parent.directory && namespace.absent(parent, "$id.part") &&
                (!hasCandidate || namespace.absent(parent, "$id.candidate")) && stageDirectory(directory) == parent.directory) { CHANGED }
        }
        verify()
        namespace.sync(parent)
        verify()
        return PublishedCleanup(receipt, ::verify)
    }

    private fun validateMoveAbandonment(record: Record, from: FileNamespace.Parent, to: FileNamespace.Parent) {
        val move = checkNotNull(record.move)
        val candidate = from.entry(candidateName(record))
        val installed = checkNotNull(move.candidate)
        check(namespace.matches(from, candidate.name, installed) &&
            namespace.matches(from, stagePath(record).name, checkNotNull(move.recovery))) { CHANGED }
        val output = to.entry(record.name)
        if (!namespace.absent(to, output.name) && StorageFiles.attributes(output.toPath()).isRegularFile) {
            // A foreign conflict is allowed; a second name for our candidate or unreadable evidence is not.
            namespace.stamp(to, output.name)
            check(!Files.isSameFile(candidate.toPath(), output.toPath())) { CHANGED }
        }
        check(moveParents(record) == (from to to) && namespace.matches(from, candidate.name, installed)) { CHANGED }
    }

    private fun abandonMove(record: Record) {
        val (from, to) = moveParents(record)
        if (record.phase == Phase.MOVING) validateMoveAbandonment(record, from, to)
        val abandoned = record.copy(phase = Phase.ABANDONED).also { save(it) }
        finishAbandonedMove(abandoned, from)
    }

    private fun finishAbandonedMove(record: Record, from: FileNamespace.Parent) {
        val move = checkNotNull(record.move)
        fun validate(name: String, inode: String, expected: FileEvidence?): String? {
            val file = from.entry(name)
            if (namespace.absent(from, name)) return null
            check(stageInode(file) == inode) { CHANGED }
            if (expected != null) check(namespace.matches(from, name, expected)) { CHANGED }
            return expected?.stamp ?: namespace.stamp(from, name)
        }
        val candidate = candidateName(record)
        val stage = stagePath(record).name
        val candidateStamp = validate(candidate, move.candidateInode, move.candidate)
        val stageStamp = validate(stage, checkNotNull(record.stage).inode, move.recovery)
        // Retire the recovery name first only while the exact candidate still proves no move.
        // If cleanup itself is interrupted, an absent candidate never authorizes removing recovery.
        if (stageStamp != null && move.candidate != null) {
            val (_, to) = moveParents(record)
            validateMoveAbandonment(record, from, to)
        }
        stageStamp?.let { namespace.remove(from, stage, it) }
        candidateStamp?.let { namespace.remove(from, candidate, it) }
        namespace.sync(from)
        forgetRecord(record.id)
    }

    /** The UI may explicitly discard only the checked private name, never the intended output. */
    fun discardPending(reviewed: Record) {
        val record = read(reviewed.id)
        check(record == reviewed && record.phase in PENDING && record.undo.isEmpty()) { CHANGED }
        if (record.phase == Phase.MOVING) {
            abandonMove(record)
            return
        }
        val stage = stagePath(record)
        check(canDiscardPending(record, stage)) { CHANGED }
        abandon(record, stage)
    }

    private fun canDiscardPending(record: Record, stage: File): Boolean {
        if (record.phase != Phase.LINKING || record.undo.isNotEmpty() ||
            !isOwnStage(record, stage) || !matches(record, stage, contents = true)) return false
        val output = target(record)
        return Files.notExists(output.toPath(), NOFOLLOW_LINKS) || !Files.isSameFile(stage.toPath(), output.toPath())
    }

    // Discover attempts from the ledger, not from the existence of a private name.
    private fun checkPendingBeforePublish() {
        Files.newDirectoryStream(ledger().toPath(), "*.json").use { paths ->
            for (path in paths) {
                val id = path.toFile().nameWithoutExtension
                if (!ID.matches(id)) continue
                val record = runCatching { read(id) }.getOrNull() ?: continue
                if (record.undo.isNotEmpty() || record.phase == Phase.PUBLISHED) continue
                check(reconcile(record) { null }?.phase !in PENDING) { PENDING_MESSAGE }
            }
        }
    }

    private fun abandon(record: Record, stage: File) {
        val abandoned = record.copy(phase = Phase.ABANDONED)
        save(abandoned)
        finishAbandoned(abandoned, stage)
    }
    private fun finishAbandoned(record: Record, stage: File) {
        if (!Files.notExists(stage.toPath(), NOFOLLOW_LINKS)) {
            if (record.version.isNotEmpty()) check(matches(record, stage, contents = true)) { CHANGED }
            removeStage(record, stage)
        }
        forgetRecord(record.id)
    }
    private fun removeStage(record: Record, stage: File) {
        check(stagePath(record) == stage && isOwnStage(record, stage)) { CHANGED }
        val parent = namespace.bind(stage.parentFile)
        namespace.remove(parent, stage.name, namespace.stamp(parent, stage.name))
        namespace.sync(parent)
    }
    private fun stagePath(record: Record): File = File(stageDirectory(checkNotNull(record.stage).directory), "${record.id}.part")

    private fun stageDirectory(expected: String): File {
        val directory = privateDir("managed-stage", create = false)
        check(Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS) && key(directory) == expected) { CHANGED }
        return directory
    }
    private fun isOwnStage(record: Record, stage: File) = direct(stage) && stageInode(stage) == record.stage?.inode
    private fun stageInode(file: File): String {
        val attrs = StorageFiles.attributes(file.toPath())
        check(attrs.isRegularFile && direct(file)) { CHANGED }
        return key(file) // creationTime may be synthesized from mtime by the provider.
    }

    fun read(id: String): Record {
        require(ID.matches(id)) { CHANGED }
        val entry = File(ledger(), "$id.json")
        val attrs = StorageFiles.attributes(entry.toPath())
        check(attrs.isRegularFile && attrs.size() in 1..8192 && direct(entry)) { CHANGED }
        val meta = Files.newInputStream(entry.toPath(), NOFOLLOW_LINKS).use {
            val bytes = ByteArray(8193)
            var size = 0
            while (size < bytes.size) {
                val read = it.read(bytes, size, bytes.size - size)
                if (read < 0) break
                size += read
            }
            check(size in 1..8192) { CHANGED }
            Json.parseToJsonElement(String(bytes, 0, size, Charsets.UTF_8)).jsonObject
        }
        val name = meta.str("name")
        check(meta.str("producer") == "doc_export" && validName(id, name)) { CHANGED }
        val phase = if ("phase" in meta) Phase.valueOf(meta.str("phase")) else Phase.PUBLISHED
        val stage = if ("stage_directory" in meta || "stage_inode" in meta) {
            Stage(meta.str("stage_directory"), meta.str("stage_inode")).also { check(it.directory.isNotBlank() && it.inode.isNotBlank()) }
        } else null
        return Record(id, name, meta.getValue("binding").jsonArray.map { it.jsonPrimitive.content },
            meta.str("version"), meta.str("identity"), meta.str("sha256"), meta.num("bytes"), meta.num("modified"), meta.str("undo"), phase, stage,
            meta["publish_move_v2"]?.jsonObject?.let(Move::read), meta["installed_v2"]?.jsonObject?.let(FileEvidence::read))
            .also { check(it.undo.isEmpty() || ID.matches(it.undo)) { CHANGED } }
    }

    fun readIfPresent(id: String): Record? {
        require(ID.matches(id)) { CHANGED }
        return if (Files.notExists(File(ledger(), "$id.json").toPath(), NOFOLLOW_LINKS)) null else read(id)
    }
    private fun save(record: Record) = namespace.writeDurableRecord(File(ledger(), "${record.id}.json"), record.encode(), writeRecord)
    private fun forgetRecord(id: String, fence: () -> Unit = {}) {
        val parent = namespace.bind(ledger())
        val name = "$id.json"
        val stamp = namespace.stamp(parent, name)
        fence()
        namespace.remove(parent, name, stamp)
        namespace.sync(parent)
    }
    fun upgrade(record: Record, file: File): Record {
        if (record.installed != null) return record
        check(record.phase == Phase.PUBLISHED && read(record.id) == record && matches(record, file, contents = true)) { CHANGED }
        val evidence = namespace.evidence(namespace.bind(file.parentFile), file.name)
        check(evidence.sha == record.sha256 && evidence.bytes == record.bytes && matches(record, file, contents = true)) { CHANGED }
        return record.copy(installed = evidence).also { save(it) }
    }
    fun reserve(record: Record, token: String): Record = record.copy(undo = token).also {
        check(record.phase == Phase.PUBLISHED && read(record.id) == record) { CHANGED }
        save(it)
    }
    fun forgetPurged(record: Record, fence: () -> Unit) {
        check(read(record.id) == record && record.phase == Phase.PUBLISHED) { CHANGED }
        // The caller's durable staging and trash absence fence runs immediately before unlink.
        // Even a new file at the live path is untouched.
        forgetRecord(record.id, fence)
    }

    fun syncPurgedLedgerAbsence(id: String): () -> Unit {
        check(ID.matches(id)) { CHANGED }
        val parent = namespace.bind(ledger())
        fun verify() = check(namespace.absent(parent, "$id.json")) { CHANGED }
        verify()
        namespace.sync(parent)
        verify()
        return ::verify
    }

    fun target(record: Record): File {
        val dir = directory()
        check(record.binding == binding(dir) && validName(record.id, record.name)) { CHANGED }
        return File(dir, record.name)
    }

    fun matches(record: Record, file: File, contents: Boolean = false): Boolean {
        record.installed?.let { expected ->
            val parent = namespace.bind(file.parentFile)
            return if (contents) namespace.matches(parent, file.name, expected)
            else runCatching { namespace.stamp(parent, file.name) == expected.stamp }.getOrDefault(false)
        }
        fun versionMatches(): Boolean {
            val attrs = StorageFiles.attributes(file.toPath())
            return attrs.isRegularFile && direct(file) && attrs.size() in 1..FileOperations.MAX_ARCHIVE && attrs.size() == record.bytes &&
                attrs.lastModifiedTime().toMillis() == record.modified && key(file) == record.identity && version(file) == record.version
        }
        if (!versionMatches()) return false
        if (!contents) return true
        val digest = sha256()
        var total = 0L
        Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                if (total > record.bytes) return false
                digest.update(buffer, 0, n)
            }
        }
        return total == record.bytes && hex(digest.digest()) == record.sha256 && versionMatches()
    }

    private fun version(file: File) = TrashTree.capture(file, hashContents = false).fingerprint
    private fun key(file: File) = checkNotNull(identity(file)?.takeIf { it.isNotBlank() }) { "WORKSPACE_IDENTITY_UNAVAILABLE" }
    private fun direct(file: File) = !Files.isSymbolicLink(file.toPath()) && file.canonicalFile == file
    private fun directory(create: Boolean = false): File {
        val root = checkedDirectory(workspace.absoluteFile, create)
        val folder = File(root, ManagedWorkspacePaths.DIRECTORY)
        checkedDirectory(folder.parentFile, create)
        return checkedDirectory(folder, create)
    }
    private fun privateDir(name: String, create: Boolean): File {
        val root = checkedDirectory(workspace.absoluteFile, create)
        val state = checkedDirectory(File(root, ".tool-state"), create)
        return checkedDirectory(File(state, name), create)
    }
    private fun ledger(create: Boolean = false) = privateDir("managed-exports", create)

    private fun checkedDirectory(dir: File, create: Boolean): File {
        check(direct(dir)) { CHANGED }
        if (create) namespace.durableDirectory(dir)
        if (create || !Files.notExists(dir.toPath(), NOFOLLOW_LINKS)) {
            check(Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS) && direct(dir)) { CHANGED }
        }
        return dir
    }
    private fun binding(dir: File) = listOf(dir.parentFile.parentFile, dir.parentFile, dir).map {
        check(Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) && direct(it)) { CHANGED }
        "${it.path}\u0000${key(it)}"
    }
    private fun validName(id: String, name: String) = ID.matches(id) && name.isNotBlank() && !name.startsWith('.') &&
        !UNSAFE_NAME.containsMatchIn(name) && name.length <= 90 && (name.endsWith("-$id.pdf") || name.endsWith("-$id.docx"))

    companion object {
        const val CHANGED = "WORKSPACE_ITEM_CHANGED"
        const val PAGE_SIZE = 100
        val PENDING = setOf(Phase.LINKING, Phase.MOVING)
        private const val PENDING_MESSAGE = "上次文档导出的发布结果未确认；请在设置 → 存储空间管理中处理保留的暂存。"
        private val ID = Regex("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
        private val UNSAFE_NAME = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]")
        private fun sha256() = MessageDigest.getInstance("SHA-256")
        private fun hex(value: ByteArray) = value.joinToString("") { "%02x".format(it) }
    }
}
