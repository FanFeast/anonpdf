package io.github.fanfeast.anonpdf.pdf

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSInteger
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.text.PDFTextStripper
import io.github.fanfeast.anonpdf.i18n.S
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException

/** Rebuilding damaged PDFs. */
class PdfRepairTest {

    private lateinit var workDir: File

    @Before
    fun setUp() {
        workDir = TestPlatform.scratchDir("repairtest").apply {
            deleteRecursively()
            mkdirs()
        }
    }

    private fun pdf(file: String, vararg texts: String, change: (PDDocument) -> Unit = {}): File =
        File(workDir, file).also { out ->
            PDDocument().use { document ->
                texts.forEach { text ->
                    val page = PDPage(PDRectangle.A6)
                    document.addPage(page)
                    PDPageContentStream(document, page).use {
                        it.beginText()
                        it.setFont(PDType1Font.HELVETICA, 14f)
                        it.newLineAtOffset(20f, 300f)
                        it.showText(text)
                        it.endText()
                    }
                }
                change(document)
                document.save(out)
            }
        }

    /** Where the file says its index is, and whether an index is really there. */
    private fun indexIsWhereItSays(file: File): Boolean {
        val bytes = file.readBytes()
        val text = String(bytes, Charsets.ISO_8859_1)
        val offset = Regex("startxref\\s+(\\d+)").findAll(text).last().groupValues[1].toInt()
        return text.startsWith("xref", offset) || Regex("^\\d+ \\d+ obj").containsMatchIn(text.substring(offset, offset + 20))
    }

    @Test
    fun aFileWithABrokenIndexComesOutWholeWithAWorkingOne() = runBlocking {
        val good = pdf("good.pdf", "First page", "Second page")
        // Every offset in the index and the pointer to it, wrong.
        val text = String(good.readBytes(), Charsets.ISO_8859_1)
            .replace(Regex("\\d{10} 00000 n")) { "0000000009 00000 n" }
            .replace(Regex("startxref\\s+\\d+"), "startxref\n12")
        val broken = File(workDir, "broken.pdf").apply { writeBytes(text.toByteArray(Charsets.ISO_8859_1)) }
        assertTrue(!indexIsWhereItSays(broken))

        val output = File(workDir, "repaired.pdf")
        val report = PdfRepair.repair(broken, output)

        assertEquals(2, report.pages)
        assertTrue(indexIsWhereItSays(output))
        PdfOps.load(output).use { document ->
            assertEquals(2, document.numberOfPages)
            val words = PDFTextStripper().getText(document)
            assertTrue(words, "First page" in words && "Second page" in words)
        }
    }

    @Test
    fun pagesOtherViewersTripOverArePutRight() = runBlocking {
        val broken = pdf("odd.pdf", "Odd") { document ->
            val page = document.getPage(0).cosObject
            page.setInt(COSName.ROTATE, 45)
            page.setItem(COSName.MEDIA_BOX, COSArray().apply { repeat(4) { add(COSInteger.ZERO) } })
            page.setItem(COSName.ANNOTS, COSArray().apply { add(COSInteger.get(7)) })
        }
        val output = File(workDir, "fixed.pdf")
        val report = PdfRepair.repair(broken, output)

        assertEquals(1, report.pages)
        assertEquals(3, report.fixed)
        PdfOps.load(output).use { document ->
            val page = document.getPage(0)
            assertEquals(0, page.rotation)
            assertEquals(PDRectangle.LETTER.width, page.mediaBox.width, 0.01f)
            assertEquals(0, page.annotations.size)
        }
    }

    @Test
    fun aTurnSetForEveryPageStaysOnEveryPage() = runBlocking {
        val turned = pdf("turned.pdf", "One", "Two") { document ->
            document.pages.cosObject.setInt(COSName.ROTATE, 90)
        }
        val output = File(workDir, "turned-out.pdf")
        assertEquals(0, PdfRepair.repair(turned, output).fixed)
        PdfOps.load(output).use { document ->
            assertEquals(listOf(90, 90), document.pages.map { it.rotation })
        }
    }

    @Test
    fun aSoundFileNeedsNothingButANewIndex() = runBlocking {
        val report = PdfRepair.repair(pdf("fine.pdf", "Fine"), File(workDir, "fine-out.pdf"))
        assertEquals(RepairReport(pages = 1, fixed = 0), report)
    }

    @Test
    fun somethingThatIsntAPdfSaysSo() {
        val junk = File(workDir, "junk.pdf").apply { writeText("this was never a PDF") }
        try {
            runBlocking { PdfRepair.repair(junk, File(workDir, "junk-out.pdf")) }
            fail("expected a refusal")
        } catch (e: IOException) {
            assertEquals(S.repairTooDamaged, e.message)
        }
    }
}
