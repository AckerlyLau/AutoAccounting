package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.runBlocking
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class YiMuFileImporterTest : CoreTestBase() {
    @Test fun handlesCsvBomGbkQuotedCommaNewlineAndIncrementalUpdates() = runBlocking {
        val csv = "账单ID,日期,时间,收支类型,金额,一级分类,二级分类,转出账户,转入账户,账本,标签,备注,手续费\r\n" +
            "a,2026/7/1,8:02,转账,\"1,205.60\",交通,地铁,钱包,卡,家,\"旅行,上海\",\"第一行,逗号\n第二行\"\"好\"\"\",0.6\r\n" +
            "z,2026/2/30,0:00,收入,14\r\n"
        suspend fun import(text: String, charset: String = "UTF-8") =
            YiMuFileImporter.importFile(text.byteInputStream(charset(charset)))
        assertEquals(ImportStats(1, 0, 1), import("\uFEFF$csv"))
        assertEquals(ImportStats(0, 0, 2), import(csv))
        assertEquals(ImportStats(0, 0, 2), import(csv, "GBK"))
        val item = db.externalBillDao().list().single()
        assertEquals(1205.6, item.money, 0.0)
        assertEquals("transfer", item.type)
        assertEquals("卡", item.toAccount)
        assertEquals("家", item.bookName)
        assertEquals("钱包", item.account)
        assertEquals("第一行,逗号\n第二行\"好\"", item.remark)
        assertEquals("""["旅行","上海"]""", item.tagsJson)
        assertEquals(0.6, item.fee, 0.0)
        assertEquals("2026-07-01 08:02", minute(item.time))
        assertEquals(ImportStats(0, 1, 1), import(csv.replace("1,205.60", "10.0")))
        assertEquals(10.0, db.externalBillDao().list().single().money, 0.0)
        assertEquals(item.id, db.externalBillDao().list().single().id)
    }

    @Test fun optionalColumnsAndVirtualIdAndMalformedCsvRollback() = runBlocking {
        val text = "一木记账\n日期,金额\n2026-11-03,22.55\n"
        assertEquals(ImportStats(1, 0, 0), YiMuFileImporter.importFile(text.byteInputStream()))
        val row = db.externalBillDao().list().single()
        assertEquals("yimu_file", row.source)
        assertEquals("history", row.origin)
        assertTrue(row.remoteId.isNotEmpty() && row.fingerprint.isNotEmpty())
        assertEquals(ImportStats(0, 0, 1), YiMuFileImporter.importFile(text.byteInputStream()))
        val broken = text + "2026-01-02,1.5\n2026-02-01,\""
        assertTrue(runCatching { YiMuFileImporter.importFile(broken.byteInputStream()) }.isFailure)
        assertEquals(1, db.externalBillDao().count())
    }

    @Test fun detectsTsvHeaderAfterAPrefaceAndCompactChineseDateTime() = runBlocking {
        val text = "一木导出说明\n".repeat(29) + "账单ID\t日期\t金额\t收支类型\nA\t2026年7月1日08:02:00\t3.5\t支出\n"
        assertEquals(ImportStats(1, 0, 0), YiMuFileImporter.importFile(text.byteInputStream()))
        val row = db.externalBillDao().list().single()
        assertEquals(3.5, row.money, 0.0)
        assertEquals("2026-07-01 08:02", minute(row.time))
    }

    private fun xlsx(date1904: Boolean = false, split: Boolean = false, extraCells: String = ""): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            fun entry(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
            val main = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
            val rel = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
            val pkg = "http://schemas.openxmlformats.org/package/2006/relationships"
            val mime = "application/vnd.openxmlformats-officedocument.spreadsheetml"
            entry("[Content_Types].xml", """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
              <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
              <Override PartName="/xl/workbook.xml" ContentType="$mime.sheet.main+xml"/>
              <Override PartName="/xl/sharedStrings.xml" ContentType="$mime.sharedStrings+xml"/>
              <Override PartName="/xl/worksheets/sheet1.xml" ContentType="$mime.worksheet+xml"/></Types>""")
            entry("_rels/.rels", """<Relationships xmlns="$pkg"><Relationship Id="rId1" Type="$rel/officeDocument" Target="xl/workbook.xml"/></Relationships>""")
            entry("xl/workbook.xml", """<workbook xmlns="$main" xmlns:r="$rel"><workbookPr date1904="$date1904"/><sheets><sheet name="账单" sheetId="1" r:id="rId1"/></sheets></workbook>""")
            entry("xl/_rels/workbook.xml.rels", """<Relationships xmlns="$pkg">
              <Relationship Id="rId1" Type="$rel/worksheet" Target="worksheets/sheet1.xml"/>
              <Relationship Id="rId2" Type="$rel/sharedStrings" Target="sharedStrings.xml"/></Relationships>""")
            val extra = if (split) """<c r="B1" t="inlineStr"><is><t>时间</t></is></c>""" else ""
            val dateCells = when {
                split -> """<c r="A2" t="s"><v>3</v></c><c r="B2"><v>0.5</v></c>"""
                date1904 -> """<c r="A2"><v>43830.5</v></c>"""
                else -> """<c r="A2"><v>45292.5</v></c>"""
            }
            entry("xl/worksheets/sheet1.xml", """<worksheet xmlns="$main"><sheetData>
              <row r="1"><c r="A1" t="s"><v>0</v></c>$extra<c r="C1" t="s"><v>1</v></c><c r="D1" t="inlineStr"><is><t>备注</t></is></c></row>
              <row r="2">$dateCells<c r="C2"><v>13.55</v></c><c r="D2" t="s"><v>2</v></c>$extraCells</row>
              </sheetData></worksheet>""")
            entry("xl/sharedStrings.xml", """<sst xmlns="$main"><si><t>日期</t></si><si><t>金额</t></si><si><r><t>早</t></r><r><t>餐</t></r></si><si><t>2024-01-01</t></si></sst>""")
        }
        return bytes.toByteArray()
    }

    @Test fun excel1904AndMixedSharedDateWithNumericTimeResolveToSameInstant() = runBlocking {
        val mac = YiMuFileImporter.importFile(xlsx(date1904 = true).inputStream())
        assertEquals(1, mac.inserted)
        assertEquals("2024-01-01 12:00", minute(db.externalBillDao().list().single().time))
        val mixed = YiMuFileImporter.importFile(xlsx(split = true).inputStream())
        assertEquals(ImportStats(0, 0, 1), mixed)
    }

    @Test fun xlsxSharedAndInlineStringsSparseCellsAndSerialDate() = runBlocking {
        val data = xlsx()
        assertEquals(ImportStats(1, 0, 0), YiMuFileImporter.importFile(data.inputStream()))
        assertEquals(ImportStats(0, 0, 1), YiMuFileImporter.importFile(data.inputStream()))
        val row = db.externalBillDao().list().single()
        val noon = LocalDateTime.of(2024, 1, 1, 12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        assertEquals(noon, row.time)
        assertEquals("早餐", row.remark)
        assertEquals(13.55, row.money, 0.0)
    }

    @Test fun missingAndOutOfRangeSharedStringCellsKeepTheirColumn() {
        val input = xlsx(extraCells = """<c t="s"/><c t="s"><v>-1</v></c><c t="s"><v>100</v></c><c><v>42</v></c>""")
        val row = YiMuSpreadsheet.read(input.inputStream()).rows.last()
        assertEquals(listOf("", "", "", "42"), row.takeLast(4))
    }
}
