package dev.aiharness.device

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.aiharness.agent.StorageInventory
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.*

/** Metadata-only accounting of this package. Never grants file_read access to private parents. */
@Singleton
class AppStorageUsage @Inject constructor(@ApplicationContext private val context: Context) {
    private fun inventory() = StorageInventory(context.filesDir, context.cacheDir, context.codeCacheDir,
        context.noBackupFilesDir, context.getExternalFilesDir(null), context.externalCacheDir)

    internal fun summary() = inventory().summary()

    private fun row(category: StorageInventory.Category) = buildJsonObject {
        put("category", category.id)
        put("path", category.root?.path)
        put("available", category.root != null)
        val size = category.size
        put("logical_bytes", size.bytes)
        put("files", size.files)
        put("inaccessible", size.errors)
        put("limited", size.limited)
    }

    fun report(category: String = "summary", offset: Int = 0): String {
        require(offset in 0..100000) { "offset须为0..100000" }
        val inventory = inventory()
        return buildJsonObject {
            put("package", context.packageName)
            put("scope", "own_package_metadata_only")
            put("category", category)
            put("note", "只统计文件名、逻辑大小，不读取正文/密钥/数据库。逻辑字节与系统分配字节可能不同；扫描非原子快照。")
            if (category == "summary") {
                val categories = inventory.summary()
                put("categories", JsonArray(categories.map(::row)))
                put("classified_logical_bytes", categories.sumOf { it.size.bytes })
                put("drill_down", "传category及offset查明细；trash是workspace子集，不重复计入；preferences仅显示总量。")
            } else {
                val detail = inventory.details(category, offset)
                put("total", row(detail.total))
                if (detail.discloseEntries) {
                    put("entry_count", detail.count)
                    put("entries_limited", detail.listIncomplete)
                    put("entries", JsonArray(detail.items.map { item -> buildJsonObject {
                        put("name", item.name)
                        put("type", if (item.directory) "directory" else "file")
                        put("logical_bytes", item.size.bytes)
                        put("files", item.size.files)
                        put("inaccessible", item.size.errors)
                        put("limited", item.size.limited)
                    } }))
                    put("offset", offset)
                    put("next_offset", detail.nextOffset)
                }
            }
        }.toString()
    }
}
