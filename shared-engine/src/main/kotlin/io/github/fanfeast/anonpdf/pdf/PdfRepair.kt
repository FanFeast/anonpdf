package io.github.fanfeast.anonpdf.pdf

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.cos.COSObject
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import io.github.fanfeast.anonpdf.i18n.S
import io.github.fanfeast.anonpdf.pdf.PdfOps.prepareForSave
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** What a repair kept and how many problems it put right on the way. */
data class RepairReport(val pages: Int, val fixed: Int)

/**
 * A damaged PDF written out again whole.
 *
 * Opening is the main part: PDFBox reads a file whose index is wrong or missing
 * by searching it for its objects, the way a forgiving viewer does. Then the
 * parts other viewers trip over are put right — a page with no size, a turn
 * that isn't a quarter, missing resources, annotations, bookmarks or a form
 * that can't be read — and the file is saved with a fresh index and none of
 * its earlier versions, which stricter apps open again.
 */
object PdfRepair {

    suspend fun repair(
        input: File,
        output: File,
        password: String? = null,
        onProgress: Progress = {},
    ): RepairReport = withContext(Dispatchers.IO) {
        val document = try {
            PdfOps.load(input, password)
        } catch (e: PdfPasswordRequiredException) {
            throw e
        } catch (e: PdfWrongPasswordException) {
            throw e
        } catch (e: IOException) {
            throw IOException(S.repairTooDamaged, e)
        }
        document.use {
            var fixed = 0
            val count = document.numberOfPages
            if (count == 0) error(S.repairNoPages)
            document.pages.forEachIndexed { index, page ->
                ensureActive()
                fixed += repairPage(page)
                onProgress(0.8f * (index + 1f) / count)
            }
            fixed += repairCatalog(document)
            document.prepareForSave()
            document.save(output)
            onProgress(1f)
            RepairReport(count, fixed)
        }
    }

    /** Puts right what a viewer needs from one page; how many things that was. */
    internal fun repairPage(page: PDPage): Int {
        var fixed = 0
        val media = page.mediaBox
        if (!(media.width > 0f && media.height > 0f)) {
            page.mediaBox = PDRectangle.LETTER
            fixed++
        } else {
            // Kept on the page itself, so a broken parent can't take it away.
            page.mediaBox = media
        }
        val crop = page.cosObject.getDictionaryObject(COSName.CROP_BOX)
        if (crop != null && !(page.cropBox.width > 0f && page.cropBox.height > 0f)) {
            page.cosObject.removeItem(COSName.CROP_BOX)
            fixed++
        }
        // Read as written, on the page or a parent: PDFBox already takes an odd
        // turn as none, other viewers may not. Then kept on the page itself.
        val written = writtenRotation(page.cosObject)
        if (written % 90 != 0 || written !in 0 until 360) fixed++
        page.rotation = page.rotation
        if (page.resources == null) {
            page.resources = PDResources()
            fixed++
        } else {
            page.resources = page.resources
        }
        fixed += repairAnnotations(page.cosObject)
        return fixed
    }

    private fun writtenRotation(page: COSDictionary): Int {
        var node: COSDictionary? = page
        var depth = 0
        while (node != null && depth++ < 64) {
            (node.getDictionaryObject(COSName.ROTATE) as? COSNumber)?.let { return it.intValue() }
            node = node.getDictionaryObject(COSName.PARENT) as? COSDictionary
        }
        return 0
    }

    /** Drops annotation entries that aren't annotations: dangling references, numbers, nothing. */
    private fun repairAnnotations(page: COSDictionary): Int {
        val raw = page.getDictionaryObject(COSName.ANNOTS) ?: return 0
        val annots = raw as? COSArray ?: run {
            page.removeItem(COSName.ANNOTS)
            return 1
        }
        var fixed = 0
        for (i in annots.size() - 1 downTo 0) {
            val entry = annots.get(i)
            val target = if (entry is COSObject) entry.`object` else entry
            if (target !is COSDictionary) {
                annots.remove(i)
                fixed++
            }
        }
        return fixed
    }

    /** Bookmarks and a form are optional: one that can't be read is dropped rather than kept broken. */
    private fun repairCatalog(document: PDDocument): Int {
        var fixed = 0
        val catalog = document.documentCatalog
        if (runCatching { catalog.documentOutline?.children()?.forEach { it.title } }.isFailure) {
            catalog.cosObject.removeItem(COSName.OUTLINES)
            fixed++
        }
        if (runCatching { catalog.acroForm?.fieldTree?.forEach { it.fullyQualifiedName } }.isFailure) {
            catalog.cosObject.removeItem(COSName.ACRO_FORM)
            fixed++
        }
        return fixed
    }
}
