package dev.aiharness.device

import com.tom_roush.fontbox.ttf.CmapLookup
import com.tom_roush.fontbox.ttf.OTFParser
import com.tom_roush.fontbox.ttf.TrueTypeCollection
import com.tom_roush.fontbox.ttf.TrueTypeFont
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.Locale

internal fun interface ScanFontProvider {
    fun open(document: PDDocument): ScanFontSession
}

internal fun interface ScanFontSession : Closeable {
    fun fontFor(codePoint: Int): PDFont?
    val fileLimitReached: Boolean get() = false
    override fun close() = Unit
}

internal fun PDFont.canEncode(codePoint: Int): Boolean = try {
    encode(String(Character.toChars(codePoint)))
    true
} catch (_: IllegalArgumentException) {
    false
} catch (_: IOException) {
    false
}

/** PDFBox 2.x embeds a TrueType (glyf/loca) subset, not Android's CFF/CFF2 outlines. */
internal class SystemScanFonts(private val listCandidates: () -> List<File>) : ScanFontProvider {
    constructor(directory: File = File("/system/fonts")) : this({ directory.listFiles().orEmpty().toList() })

    companion object {
        const val MAX_FONT_FILES = 256
        private val COLLECTION_EXTENSIONS = setOf("ttc", "otc")
        private val FONT_EXTENSIONS = COLLECTION_EXTENSIONS + setOf("ttf", "otf")
    }

    override fun open(document: PDDocument): ScanFontSession = object : ScanFontSession {
        private val collections = mutableListOf<TrueTypeCollection>()
        private val byCodePoint = mutableMapOf<Int, PDFont?>()
        private val inspected = mutableMapOf<File, List<Face>>()
        private val candidates by lazy {
            listCandidates().filter { it.isFile && it.extension.lowercase(Locale.ROOT) in FONT_EXTENSIONS }
                .sortedBy { it.name }
        }
        private val latinOrder by lazy { candidates.sortedBy { latinRank(it.name.lowercase(Locale.ROOT)) } }
        private val fallbackOrder by lazy { candidates.sortedBy { cjkRank(it.name.lowercase(Locale.ROOT)) } }
        private val latin by lazy { find(latinOrder, 'A'.code, '0'.code) }
        override var fileLimitReached = false
            private set

        override fun fontFor(codePoint: Int): PDFont? {
            if (codePoint in byCodePoint) return byCodePoint[codePoint]
            val font = if (codePoint <= 0x024f) {
                latin?.takeIf { it.canEncode(codePoint) }
            } else {
                find(fallbackOrder, codePoint)
            } ?: PDType1Font.HELVETICA.takeIf { it.canEncode(codePoint) }
            byCodePoint[codePoint] = font
            return font
        }

        private fun find(files: List<File>, cp: Int, other: Int? = null): PDFont? {
            for (file in files) {
                val faces = inspected[file] ?: if (inspected.size < MAX_FONT_FILES) {
                    inspect(file).also { inspected[file] = it }
                } else {
                    // A previously inspected file later in this order can still have the glyph.
                    fileLimitReached = true
                    continue
                }
                for (face in faces) {
                    if (face.cmap.getGlyphId(cp) == 0 || (other != null && face.cmap.getGlyphId(other) == 0)) continue
                    val pdfFont = face.pdfFont ?: continue
                    if (pdfFont.canEncode(cp) && (other == null || pdfFont.canEncode(other))) return pdfFont
                }
            }
            return null
        }

        private fun inspect(file: File): List<Face> = buildList {
            fun addIfEmbeddable(font: TrueTypeFont, readName: Boolean) {
                skipBadFont {
                    if ("glyf" in font.tableMap && "loca" in font.tableMap) {
                        val rights = font.getOS2Windows()?.fsType?.toInt() ?: 0
                        // Reject restricted, no-subsetting, and bitmap-only embedding flags.
                        if (rights and 0x0302 == 0) {
                            val faceName = if (readName) font.name ?: return@skipBadFont null else null
                            val cmap = font.unicodeCmapLookup
                            add(Face(cmap) { load(file, faceName) })
                        }
                    }
                }
            }
            skipBadFont {
                if (file.extension.lowercase(Locale.ROOT) in COLLECTION_EXTENSIONS) {
                    TrueTypeCollection(file).use { it.processAllFonts { font -> addIfEmbeddable(font, true) } }
                } else {
                    OTFParser(false, true).parse(file).use { addIfEmbeddable(it, false) }
                }
            }
        }

        // Inspection retains only the parsed cmap; keep the backing file open only for selected faces.
        private fun load(file: File, faceName: String?): PDFont? = skipBadFont {
            if (faceName != null) {
                val collection = TrueTypeCollection(file)
                var loaded: PDFont? = null
                try {
                    loaded = collection.getFontByName(faceName)?.let { PDType0Font.load(document, it, true) }
                    loaded
                } finally {
                    if (loaded != null) collections += collection else collection.close()
                }
            } else {
                val font = OTFParser(false, true).parse(file)
                var loaded: PDFont? = null
                try {
                    loaded = PDType0Font.load(document, font, true)
                    loaded
                } finally {
                    if (loaded == null) font.close()
                }
            }
        }

        override fun close() { collections.forEach { runCatching { it.close() } } }
    }

    private class Face(val cmap: CmapLookup, load: () -> PDFont?) {
        val pdfFont by lazy(load)
    }

    private fun latinRank(name: String): Int = if ("roboto" in name || "notosans-regular" in name) 0 else 1

    private fun cjkRank(name: String): Int = when {
        "cjk" in name || "hans" in name || "sc-" in name || name == "misansvf.ttf" -> 0
        "misanstc" in name || "misansjapanese" in name || "misanskorean" in name -> 1
        else -> 2
    }

    private inline fun <T> skipBadFont(block: () -> T?): T? = try {
        block()
    } catch (_: IOException) {
        // Skip unreadable or unsupported OEM fonts.
        null
    } catch (_: RuntimeException) {
        // Skip malformed tables in OEM fonts.
        null
    }
}
