package dev.aiharness.feature.workspace

import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import javax.xml.parsers.FactoryConfigurationError
import javax.xml.parsers.SAXParserFactory
import kotlinx.coroutines.CancellationException
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import org.xml.sax.XMLReader
import org.xml.sax.ext.DefaultHandler2

private const val CONTENT_TYPES_NS = "http://schemas.openxmlformats.org/package/2006/content-types"
private const val RELS_NS = "http://schemas.openxmlformats.org/package/2006/relationships"
internal const val OFFICE_REL_NS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
internal const val STRICT_REL_NS = "http://purl.oclc.org/ooxml/officeDocument/relationships"
internal const val MAX_OFFICE_BYTES = 24L * 1024 * 1024
private const val MAX_PART_BYTES = 2L * 1024 * 1024
private const val MAX_XML_BYTES = 16L * 1024 * 1024
private const val MAX_ENTRIES = 4096
private const val MAX_XML_NODES = 60_000
private const val MAX_XML_DEPTH = 64
private const val MAX_XML_ATTRIBUTES = 48

internal fun invalidOffice(): Nothing = throw PreviewException(PreviewFailure.INVALID)
internal fun unsupportedOffice(): Nothing = throw PreviewException(PreviewFailure.UNSUPPORTED)
internal fun officeLimit(): Nothing = throw PreviewException(PreviewFailure.LIMIT)

internal class OfficeElement(val ns: String, val name: String) {
    val children = mutableListOf<OfficeElement>()
    val attributes = mutableMapOf<Pair<String, String>, String>()
    private var directText: StringBuilder? = null

    fun append(text: String) { (directText ?: StringBuilder().also { directText = it }).append(text) }
    fun text(): String = directText?.toString().orEmpty()
    fun attr(name: String, ns: String = ""): String? = attributes[ns to name]
    fun relationshipId(): String = attr("id", OFFICE_REL_NS) ?: attr("id", STRICT_REL_NS) ?: invalidOffice()
    fun children(name: String, ns: String = this.ns): List<OfficeElement> = children.filter { it.ns == ns && it.name == name }
    fun child(name: String, ns: String = this.ns): OfficeElement? = children.firstOrNull { it.ns == ns && it.name == name }
}

internal class OfficePreviewPackage(private val zip: ZipFile, private val checkpoint: () -> Unit) {
    private val entries = mutableMapOf<String, ZipEntry>()
    private var xmlRead = 0L
    private val contentTypes: Map<String, String>

    init {
        if (zip.size() > MAX_ENTRIES) officeLimit()
        for (entry in zip.entries()) {
            checkpoint()
            val name = entry.name.removeSuffix("/")
            validatePartName(name)
            if (entries.put(name, entry) != null) invalidOffice()
        }
        val types = xml("[Content_Types].xml").expect(CONTENT_TYPES_NS, "Types")
        contentTypes = buildMap {
            for (type in types.children("Override")) {
                val name = type.attr("PartName") ?: invalidOffice()
                if (!name.startsWith('/')) invalidOffice()
                val part = name.substring(1)
                validatePartName(part)
                if (put(part, type.attr("ContentType") ?: invalidOffice()) != null) invalidOffice()
            }
        }
    }

    data class Relationship(val type: String, val target: String, val mode: String?) {
        fun isType(kind: String): Boolean = type == "$OFFICE_REL_NS/$kind" || type == "$STRICT_REL_NS/$kind"
    }

    fun relationships(source: String = ""): Map<String, Relationship> {
        val parent = source.substringBeforeLast('/', "")
        val file = source.substringAfterLast('/')
        val relName = (if (parent.isEmpty()) "" else "$parent/") + "_rels/$file.rels"
        val root = xml(relName).expect(RELS_NS, "Relationships")
        return buildMap {
            for (rel in root.children("Relationship")) {
                val id = rel.attr("Id")?.takeIf { it.isNotEmpty() } ?: invalidOffice()
                val type = rel.attr("Type") ?: invalidOffice()
                val target = rel.attr("Target") ?: invalidOffice()
                if (put(id, Relationship(type, target, rel.attr("TargetMode"))) != null) invalidOffice()
            }
        }
    }

    fun target(source: String, relationship: Relationship, kind: String): String {
        if (!relationship.isType(kind) || (relationship.mode != null && relationship.mode != "Internal")) unsupportedOffice()
        val target = relationship.target
        // Only a literal internal OPC part path. Never feed a relationship into a URI resolver or filesystem.
        // The supported document structures don't need percent escapes, fragments, or traversal.
        val part = if (target.startsWith('/')) target.substring(1)
        else source.substringBeforeLast('/', "").let { if (it.isEmpty()) target else "$it/$target" }
        validatePartName(part)
        return part
    }

    fun mainPart(mainType: String): Pair<String, OfficeElement> {
        val main = relationships().values.filter { it.isType("officeDocument") }.singleOrNull() ?: invalidOffice()
        val part = target("", main, "officeDocument")
        return part to typedXml(part, mainType)
    }

    fun typedXml(part: String, type: String): OfficeElement {
        if (contentTypes[part] != type) unsupportedOffice()
        return xml(part)
    }

    private fun xml(part: String): OfficeElement {
        checkpoint()
        val entry = entries[part]?.takeUnless { it.isDirectory } ?: invalidOffice()
        if (entry.size > MAX_PART_BYTES || entry.size > MAX_XML_BYTES - xmlRead) officeLimit()
        return zip.getInputStream(entry).use { stream ->
            // Count actual inflated bytes, not just the size announced in the central directory.
            val input = BoundedXmlInput(stream)
            parseXml(input)
        }
    }

    private inner class BoundedXmlInput(stream: InputStream) : FilterInputStream(stream) {
        private var partRead = 0L
        private fun consume(size: Int) {
            if (size > 0) {
                partRead += size
                xmlRead += size
                if (partRead > MAX_PART_BYTES || xmlRead > MAX_XML_BYTES) officeLimit()
            }
        }

        override fun read(): Int = super.read().also { consume(if (it < 0) 0 else 1) }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val allowed = minOf(MAX_PART_BYTES - partRead, MAX_XML_BYTES - xmlRead) + 1
            return super.read(buffer, offset, minOf(allowed, length.toLong()).toInt()).also(::consume)
        }

        // A caller must not skip around the counting path.
        override fun skip(n: Long): Long = 0
        override fun markSupported(): Boolean = false
    }

    private fun parseXml(input: InputStream): OfficeElement {
        val stack = java.util.ArrayDeque<OfficeElement>()
        var root: OfficeElement? = null
        var nodes = 0
        var depth = -1
        val handler = object : DefaultHandler2() {
            override fun startDTD(name: String?, publicId: String?, systemId: String?) {
                throw SAXException("Office XML does not allow a document type declaration")
            }

            override fun resolveEntity(publicId: String?, systemId: String?): InputSource {
                throw SAXException("Office XML does not allow external entities")
            }

            override fun resolveEntity(name: String?, publicId: String?, baseURI: String?, systemId: String?): InputSource =
                resolveEntity(publicId, systemId)

            override fun error(e: SAXParseException) { throw e }
            override fun fatalError(e: SAXParseException) { throw e }

            override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
                checkpoint()
                val nextDepth = depth + 1
                if (++nodes > MAX_XML_NODES || nextDepth >= MAX_XML_DEPTH || attributes.length > MAX_XML_ATTRIBUTES) {
                    officeLimit()
                }
                val name = localName.ifEmpty { qName.substringAfter(':') }
                val node = OfficeElement(uri, name)
                for (index in 0 until attributes.length) {
                    val attrUri = attributes.getURI(index).orEmpty()
                    val attrName = attributes.getLocalName(index).ifEmpty {
                        attributes.getQName(index).substringAfter(':')
                    }
                    node.attributes[attrUri to attrName] = attributes.getValue(index)
                }
                val parent = stack.peekLast()
                if (parent == null) {
                    if (root != null) invalidOffice()
                    root = node
                } else {
                    parent.children.add(node)
                }
                stack.addLast(node)
                depth = nextDepth
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                checkpoint()
                stack.peekLast()?.append(String(ch, start, length))
            }

            override fun endElement(uri: String, localName: String, qName: String) {
                checkpoint()
                if (stack.isEmpty()) invalidOffice()
                stack.removeLast()
                depth--
            }
        }
        val reader = newOfficeXmlReader(handler)
        try {
            reader.parse(InputSource(input)) // Stream only: never provide a system ID to resolve against.
        } catch (e: CancellationException) {
            throw e
        } catch (e: SAXException) {
            var cause: Throwable? = e
            while (cause != null) {
                when (cause) {
                    is CancellationException -> throw cause
                    is PreviewException -> throw cause
                }
                cause = cause.cause
            }
            invalidOffice()
        } catch (e: PreviewException) {
            throw e
        } catch (_: LinkageError) {
            // The provider may link its native backend only on the first parse.
            throw PreviewException(PreviewFailure.UNAVAILABLE)
        } catch (_: Exception) {
            invalidOffice()
        }
        return root ?: invalidOffice()
    }
}

private const val SAX_FEATURES = "http://xml.org/sax/features/"
private const val LEXICAL_HANDLER = "http://xml.org/sax/properties/lexical-handler"

private fun newOfficeXmlReader(handler: DefaultHandler2): XMLReader = try {
    // A fresh JAXP factory defaults XInclude to off. Android's factory does not implement
    // the XInclude accessor, and its Expat reader does not support the Xerces DTD switches.
    val reader = SAXParserFactory.newInstance().apply {
        isNamespaceAware = true
        isValidating = false
    }.newSAXParser().xmlReader
    reader.setFeature(SAX_FEATURES + "external-general-entities", false)
    reader.setFeature(SAX_FEATURES + "external-parameter-entities", false)
    // Unlike the vendor-specific switches, this callback is available on both Android and JDK.
    // Abort at the start of any DTD, even one without external references.
    reader.setProperty(LEXICAL_HANDLER, handler)
    check(reader.getProperty(LEXICAL_HANDLER) === handler)
    check(reader.getFeature(SAX_FEATURES + "namespaces"))
    check(!reader.getFeature(SAX_FEATURES + "validation"))
    check(!reader.getFeature(SAX_FEATURES + "external-general-entities"))
    check(!reader.getFeature(SAX_FEATURES + "external-parameter-entities"))
    reader.entityResolver = handler
    reader.errorHandler = handler
    reader.contentHandler = handler
    reader
} catch (e: CancellationException) {
    throw e
} catch (_: FactoryConfigurationError) {
    throw PreviewException(PreviewFailure.UNAVAILABLE)
} catch (_: LinkageError) {
    throw PreviewException(PreviewFailure.UNAVAILABLE)
} catch (_: Exception) {
    throw PreviewException(PreviewFailure.UNAVAILABLE)
}

private fun validatePartName(name: String) {
    if (name.length !in 1..512 || name.any { it.isISOControl() || it in "\\:%?#" } ||
        name.split('/').any { it.isEmpty() || it == "." || it == ".." }
    ) unsupportedOffice()
}

internal fun OfficeElement.expect(ns: String, name: String): OfficeElement {
    if (this.ns != ns || this.name != name) invalidOffice()
    return this
}

internal fun <T> readOfficePackage(file: File, checkpoint: () -> Unit, read: (OfficePreviewPackage) -> T): T {
    // Password-encrypted OOXML packages may be stored in a Compound File container. Do not
    // parse that container or infer that an arbitrary mislabeled legacy file is encrypted.
    ZipFile(file).use { zip -> return read(OfficePreviewPackage(zip, checkpoint)) }
}
