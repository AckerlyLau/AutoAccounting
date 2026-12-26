package org.ezbook.server.ledger.yimu

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.zip.ZipInputStream

/** 只读表格值。工作表与共享字符串的 ZIP 顺序不固定，不解压到文件系统或执行公式。 */
internal object YiMuSpreadsheet {
    private const val MAX_BYTES = 32 * 1024 * 1024
    private const val MAX_COLUMNS = 512
    private const val WORKBOOK = "xl/workbook.xml"
    private const val SHEET = "xl/worksheets/sheet1.xml"
    private const val STRINGS = "xl/sharedStrings.xml"

    data class Sheet(val rows: Sequence<List<String>>, val date1904: Boolean = false)

    fun read(input: InputStream): Sheet {
        val stream = input.buffered()
        stream.mark(4)
        val zipped = stream.read() == 80 && stream.read() == 75
        stream.reset()
        if (zipped) return xlsx(stream)
        val bytes = stream.boundedBytes(MAX_BYTES)
        val text = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            bytes.toString(charset("GBK"))
        }
        return Sheet(csv(text.removePrefix("\uFEFF")))
    }

    private fun InputStream.boundedBytes(limit: Int, collect: Boolean = true, consumed: (Int) -> Unit = {}): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var size = 0
        while (true) {
            val count = read(buffer)
            if (count < 0) break
            size += count
            require(size <= limit) { "文件过大，请按时间分批导入" }
            if (collect) out.write(buffer, 0, count)
        }
        consumed(size)
        return out.toByteArray()
    }

    private fun csv(text: String): Sequence<List<String>> = sequence {
        var row = mutableListOf<String>()
        val cell = StringBuilder()
        var quoted = false
        var index = 0
        val separator = if (text.lineSequence().take(30).any { line -> line.count { it == '\t' } >= 2 }) '\t' else ','
        while (index < text.length) {
            val ch = text[index++]
            when {
                ch == '"' && quoted && text.getOrNull(index) == '"' -> {
                    cell.append('"')
                    index++
                }
                ch == '"' && (quoted || cell.isEmpty()) -> quoted = !quoted
                quoted -> cell.append(ch)
                ch == separator || ch == '\r' || ch == '\n' -> {
                    require(row.size < MAX_COLUMNS)
                    row.add(cell.toString())
                    cell.clear()
                    if (ch != separator) {
                        yield(row)
                        row = mutableListOf()
                        if (ch == '\r' && text.getOrNull(index) == '\n') index++
                    }
                }
                else -> cell.append(ch)
            }
        }
        require(!quoted) { "CSV 引号不完整" }
        if (row.isNotEmpty() || cell.isNotEmpty()) yield(row + cell.toString())
    }

    private fun xlsx(input: InputStream): Sheet {
        var date1904 = false
        var sheet: ByteArray? = null
        var strings: ByteArray? = null
        var remaining = MAX_BYTES
        ZipInputStream(input).use { zip ->
            var entries = 0
            while (true) {
                val entry = zip.nextEntry ?: break
                require(++entries <= 1024)
                val bytes = zip.boundedBytes(remaining, entry.name in setOf(STRINGS, SHEET, WORKBOOK)) { remaining -= it }
                when (entry.name) {
                    WORKBOOK -> date1904 = uses1904Dates(bytes)
                    SHEET -> sheet = bytes
                    STRINGS -> strings = bytes
                }
            }
        }
        val shared = strings?.let { parseXml(it, true, emptyList()).map { row -> row.single() }.toList() }.orEmpty()
        return Sheet(parseXml(requireNotNull(sheet) { "缺少工作表" }, false, shared), date1904)
    }

    private fun reader(bytes: ByteArray) = Xml.newPullParser().apply {
        setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        setInput(bytes.inputStream(), null)
    }

    private fun uses1904Dates(bytes: ByteArray): Boolean {
        val parser = reader(bytes)
        while (true) {
            when (parser.nextToken()) {
                XmlPullParser.END_DOCUMENT -> return false
                XmlPullParser.DOCDECL -> error("不支持 DTD")
                XmlPullParser.START_TAG -> if (parser.name == "workbookPr") {
                    return parser.getAttributeValue(null, "date1904")?.lowercase() in setOf("true", "1")
                }
            }
        }
    }

    private fun parseXml(bytes: ByteArray, shared: Boolean, strings: List<String>) = sequence<List<String>> {
        val parser = reader(bytes)
        var row = mutableListOf<String>()
        val text = StringBuilder()
        var column = 0
        var type: String? = null
        while (true) {
            when (parser.nextToken()) {
                XmlPullParser.END_DOCUMENT -> break
                XmlPullParser.DOCDECL -> error("不支持 DTD")
                XmlPullParser.START_TAG -> when (parser.name) {
                    "si" -> text.clear()
                    "row" -> row = mutableListOf()
                    "c" -> {
                        type = parser.getAttributeValue(null, "t")
                        val ref = parser.getAttributeValue(null, "r")?.takeWhile { it in 'A'..'Z' }.orEmpty()
                        column = if (ref.isEmpty()) row.size else ref.fold(0) { n, c -> n * 26 + (c - 'A' + 1) } - 1
                        require(column in 0 until MAX_COLUMNS)
                        text.clear()
                    }
                    "t", "v" -> text.append(parser.nextText())
                }
                XmlPullParser.END_TAG -> when (parser.name) {
                    "si" -> if (shared) yield(listOf(text.toString()))
                    "c" -> {
                        while (row.size <= column) row.add("")
                        row[column] = if (type == "s") {
                            text.toString().trim().toIntOrNull()?.let(strings::getOrNull).orEmpty()
                        } else text.toString()
                    }
                    "row" -> if (!shared) yield(row)
                }
            }
        }
    }
}
