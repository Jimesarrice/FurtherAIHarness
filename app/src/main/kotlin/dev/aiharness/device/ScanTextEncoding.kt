package dev.aiharness.device

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSInteger
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDStream
import com.tom_roush.pdfbox.pdmodel.font.PDCIDFontType2
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import kotlin.math.roundToInt

/** One Identity-H encoding per embedded face, shared by all pages. Finish before saving. */
internal class ScanTextEncoding(private val document: PDDocument) {
    private data class Glyph(val cid: Int, val originalGid: Int, val width: Int)

    private val subsets = linkedMapOf<PDType0Font, MutableMap<Int, Glyph>>()
    private var finished = false

    fun width(font: PDFont, text: String): Float {
        check(!finished)
        if (font !is PDType0Font || !font.willBeSubset()) return font.getStringWidth(text)
        var width = 0f
        val glyphs = subsets.getOrPut(font) { linkedMapOf() }
        text.forCodePoints { width += glyph(font, glyphs, it).width }
        return width
    }

    @Suppress("DEPRECATION") // PDFBox 2.x has no API to show already encoded character codes.
    fun show(stream: PDPageContentStream, resources: PDResources, font: PDFont, size: Float, text: String) {
        check(!finished)
        if (font !is PDType0Font || !font.willBeSubset()) {
            stream.setFont(font, size)
            stream.showText(text)
            return
        }
        val glyphs = subsets.getValue(font)
        val encoded = buildString {
            append('<')
            text.forCodePoints { append(hex(glyphs.getValue(it).cid)) }
            append("> Tj\n")
        }
        // setFont() would register the font for automatic subsetting at save(), overwriting our maps.
        stream.appendCOSName(resources.add(font))
        stream.appendRawCommands(" ")
        stream.appendRawCommands(size)
        stream.appendRawCommands(" Tf\n")
        stream.appendRawCommands(encoded)
    }

    // The initial Identity-H encoding uses the original GID for the CID. Allocate our own CIDs
    // so two Unicode aliases can share an outline without losing either character's identity.
    private fun glyph(font: PDType0Font, glyphs: MutableMap<Int, Glyph>, cp: Int): Glyph = glyphs.getOrPut(cp) {
        check(glyphs.size < 0xffff) { "PDF_OCR_FONT_CODE_LIMIT：单字体最多嵌入 65535 种字符" }
        val bytes = font.encode(String(Character.toChars(cp)))
        check(bytes.size == 2)
        val gid = ((bytes[0].toInt() and 255) shl 8) or (bytes[1].toInt() and 255)
        val ttf = (font.descendantFont as PDCIDFontType2).trueTypeFont
        // Use original glyph metrics for both line layout and /W, so font switches cannot add gaps.
        val width = (ttf.getAdvanceWidth(gid) * (1000f / ttf.unitsPerEm)).roundToInt()
        font.addToSubset(cp)
        Glyph(glyphs.size + 1, gid, width)
    }

    fun finish() {
        check(!finished)
        finished = true
        for ((font, glyphs) in subsets) {
            font.subset()
            val descendant = font.descendantFont.cosObject
            val original = PDStream(checkNotNull(descendant.getCOSStream(COSName.CID_TO_GID_MAP)))
                .createInputStream().use { it.readBytes() }
            val newMap = ByteArray(2 * (glyphs.size + 1))
            val widths = COSArray()
            for (glyph in glyphs.values) {
                val from = 2 * glyph.originalGid
                val to = 2 * glyph.cid
                check(from + 1 < original.size && (original[from].toInt() != 0 || original[from + 1].toInt() != 0))
                newMap[to] = original[from]
                newMap[to + 1] = original[from + 1]
                widths.add(COSInteger.get(glyph.width.toLong()))
            }
            descendant.setItem(COSName.CID_TO_GID_MAP, compressed(newMap))
            descendant.setItem(COSName.W, COSArray().apply { add(COSInteger.ONE); add(widths) })
            val cidSet = ByteArray(glyphs.size / 8 + 1) { 0xff.toByte() }
            cidSet[cidSet.lastIndex] = (0xff shl (7 - glyphs.size % 8)).toByte()
            font.fontDescriptor.cosObject.setItem(COSName.CID_SET, compressed(cidSet))
            font.cosObject.setItem(COSName.TO_UNICODE, toUnicode(glyphs))
        }
        subsets.clear()
    }

    private fun compressed(bytes: ByteArray) = PDStream(document).apply {
        createOutputStream(COSName.FLATE_DECODE).use { it.write(bytes) }
    }

    private fun toUnicode(glyphs: Map<Int, Glyph>): PDStream = PDStream(document).apply {
        createOutputStream(COSName.FLATE_DECODE).bufferedWriter(Charsets.US_ASCII).use { out ->
            out.write("""/CIDInit /ProcSet findresource begin
12 dict begin
begincmap
/CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def
/CMapName /OCR-ToUnicode def
/CMapType 2 def
1 begincodespacerange
<0000> <ffff>
endcodespacerange
""")
            // PDF CMap operators accept at most 100 entries per block.
            for (block in glyphs.entries.chunked(100)) {
                out.write("${block.size} beginbfchar\n")
                for ((cp, glyph) in block) {
                    val unicode = Character.toChars(cp).joinToString("") { hex(it.code) }
                    out.write("<${hex(glyph.cid)}> <$unicode>\n")
                }
                out.write("endbfchar\n")
            }
            out.write("endcmap\nCMapName currentdict /CMap defineresource pop\nend\nend\n")
        }
    }

    private fun hex(value: Int) = value.toString(16).padStart(4, '0')

    private inline fun String.forCodePoints(block: (Int) -> Unit) {
        var offset = 0
        while (offset < length) {
            val cp = codePointAt(offset)
            block(cp)
            offset += Character.charCount(cp)
        }
    }
}
