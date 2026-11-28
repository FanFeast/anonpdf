package io.github.fanfeast.anonpdf.pdf

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSObject
import com.tom_roush.pdfbox.multipdf.PDFCloneUtility
import com.tom_roush.pdfbox.multipdf.PDFMergerUtility
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import io.github.fanfeast.anonpdf.i18n.S
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.time.LocalDate

/**
 * One entry in the user-visible edit history.
 *
 * Operations are kept as an ordered list rather than being applied straight to
 * the document, which is what makes undo, redo and a readable "pending edits"
 * list possible. The list is folded into an [EditPlan] — the normalised state —
 * and both preview and export are driven from that plan, so what you see is
 * produced by the same code as what you save.
 */
sealed interface EditOp {
    /** One line for the pending-edits list. */
    fun describe(): String
}

private fun scopeOf(targets: Set<Int>): String =
    if (targets.isEmpty()) S.noPages else S.pagesScope(targets.size, PageRanges.describe(targets.toList()))

data class RotatePages(val degrees: Int, val targets: Set<Int>) : EditOp {
    override fun describe() = describeOn(scopeOf(targets))
    internal fun describeOn(scope: String) = S.editRotate(degrees, scope)
}

data class CropPages(val insets: CropInsets, val targets: Set<Int>) : EditOp {
    override fun describe() = describeOn(scopeOf(targets))

    internal fun describeOn(scope: String): String {
        val even = insets.left == insets.right && insets.top == insets.bottom &&
            insets.left == insets.top
        val amount = if (even) {
            "${(insets.left * 100).toInt()}%"
        } else {
            S.cropEdges(
                "${(insets.left * 100).toInt()}%",
                "${(insets.top * 100).toInt()}%",
                "${(insets.right * 100).toInt()}%",
                "${(insets.bottom * 100).toInt()}%",
            )
        }
        return S.editCrop(amount, scope)
    }
}

data class ScalePages(val factor: Float, val targets: Set<Int>) : EditOp {
    override fun describe() = describeOn(scopeOf(targets))
    internal fun describeOn(scope: String) = S.editScale((factor * 100).toInt(), scope)
}

data class ResizePages(val target: ResizeTarget, val targets: Set<Int>) : EditOp {
    override fun describe() = describeOn(scopeOf(targets))

    internal fun describeOn(scope: String): String {
        val orientation = when (target.orientation) {
            PageOrientation.AUTO -> null
            PageOrientation.PORTRAIT -> S.portraitLower
            PageOrientation.LANDSCAPE -> S.landscapeLower
        }
        return S.editResize(target.paper.label, orientation, target.fill, scope)
    }
}

/** Straightens pages, each by its own angle in degrees, anticlockwise positive. Replaces earlier angles. */
data class TiltPages(val angles: Map<Int, Float>) : EditOp {
    override fun describe() = S.editTilt(scopeOf(angles.keys))
}

/** Turns every page grey, or back to colour. */
data class SetGreyscale(val on: Boolean) : EditOp {
    override fun describe() = if (on) S.editGreyscale else S.editColour
}

data class DeletePages(val targets: Set<Int>) : EditOp {
    override fun describe() = S.editDelete(scopeOf(targets))
}

data class RestorePages(val targets: Set<Int>) : EditOp {
    override fun describe() = S.editRestore(scopeOf(targets))
}

data class MovePage(val sourceIndex: Int, val offset: Int) : EditOp {
    override fun describe() = S.editMove(sourceIndex + 1, earlier = offset < 0)
}

/**
 * Splices another document's pages into the plan, so they can be reordered,
 * rotated, marked and deleted like any other page before anything is written.
 *
 * [startIndex] is the first *global* index of the inserted document's pages.
 * The editor session owns the global index space — the original document holds
 * 0 until its page count, and each inserted document is allocated the next run
 * of indices in the order it arrived. [position] is where the run lands in the
 * page list as it stands when the op is applied.
 */
data class InsertPages(
    val startIndex: Int,
    val count: Int,
    val position: Int,
    val label: String,
) : EditOp {
    override fun describe() = S.editInsert(label, count)
}

data object ReversePages : EditOp {
    override fun describe() = S.editReverse
}

data class SetWatermark(val options: WatermarkOptions?) : EditOp {
    override fun describe() =
        options?.let { S.editWatermark(it.text) } ?: S.editRemoveWatermark
}

data class SetPageNumbers(val options: PageNumberOptions?) : EditOp {
    override fun describe() =
        options?.let { S.editPageNumbers(it.format) } ?: S.editRemovePageNumbers
}

/** Adds content on top of a page: text, a white-out block, a highlight, ink. */
data class AddMark(val mark: PageMark) : EditOp {
    override fun describe() = S.editAdd(mark.describe())
}

/** Replaces a mark with the same id — moving it, retyping it, restyling it. */
data class UpdateMark(val mark: PageMark) : EditOp {
    override fun describe() = S.editEdit(mark.describe())
}

data class RemoveMark(val id: Long) : EditOp {
    override fun describe() = S.editRemoveContent
}

/**
 * Fills in form fields, by fully qualified name. Later values for the same field
 * replace earlier ones. [flatten] locks the whole form when the file is written.
 */
data class FillForm(val values: Map<String, String>, val flatten: Boolean) : EditOp {
    override fun describe() = S.editFillForm(values.size, flatten)
}

/**
 * Blacks out everything [Redaction.rule] finds on its pages. Each one adds to
 * those before it; [ClearRedactions] takes them all away.
 */
data class AddRedaction(val redaction: Redaction) : EditOp {
    override fun describe() = S.editRedact(redaction.rule.describe(), scopeOf(redaction.targets))
}

data object ClearRedactions : EditOp {
    override fun describe() = S.editClearRedactions
}

data class SetHeaderFooter(val options: HeaderFooterOptions?) : EditOp {
    override fun describe() = if (options == null) S.editRemoveHeaderFooter else S.editHeaderFooter
}

/** Keeps, burns in or removes every comment, highlight and other markup. */
data class SetMarkups(val mode: MarkupMode) : EditOp {
    override fun describe() = S.editMarkups(mode.label)
}

/** Replaces the document's bookmarks. An empty list removes them all. */
data class SetBookmarks(val bookmarks: List<Bookmark>) : EditOp {
    override fun describe() =
        if (bookmarks.isEmpty()) S.editRemoveBookmarks else S.editBookmarks(bookmarks.size)
}

/** Replaces the document's page labels; an empty list removes them. */
data class SetPageLabels(val ranges: List<LabelRange>) : EditOp {
    override fun describe() = if (ranges.isEmpty()) S.editRemovePageLabels else S.editPageLabels
}

/** Replaces the document's title, author, subject and keywords. */
data class SetProperties(val properties: DocProperties) : EditOp {
    override fun describe() = S.editProperties
}

/** Takes some of the document's attached files out and puts others in. Replaces earlier changes. */
data class SetAttachments(val changes: AttachmentChanges) : EditOp {
    override fun describe() = S.editAttachments(changes.added.size, changes.removed.size)
}

/** What one output page looks like: where it came from and what was done to it. */
data class PageState(
    val sourceIndex: Int,
    val rotationDelta: Int = 0,
    val crop: CropInsets = CropInsets(),
    val scale: Float = 1f,
    /** Refit onto a standard sheet. Mutually exclusive with [scale]. */
    val resize: ResizeTarget? = null,
    val deleted: Boolean = false,
    /** Straightening, in degrees, anticlockwise positive. */
    val tilt: Float = 0f,
) {
    val isUntouched: Boolean
        get() = rotationDelta == 0 && crop.isEmpty && scale == 1f &&
            resize == null && !deleted && tilt == 0f
}

/** The normalised result of folding an op list. Drives both preview and export. */
data class EditPlan(
    val pages: List<PageState>,
    val watermark: WatermarkOptions? = null,
    val pageNumbers: PageNumberOptions? = null,
    val headerFooter: HeaderFooterOptions? = null,
    /** Content added on top of pages, in the order it was added. */
    val marks: List<PageMark> = emptyList(),
    /** Form field values to set, by fully qualified field name. */
    val formValues: Map<String, String> = emptyMap(),
    /** Burn the form into the pages on export, so its answers cannot be changed. */
    val flattenForm: Boolean = false,
    /** Searches whose matches are blacked out, in the order they were added. */
    val redactions: List<Redaction> = emptyList(),
    val markups: MarkupMode = MarkupMode.KEEP,
    /** Every page turned grey, stamps included. */
    val greyscale: Boolean = false,
    /** The bookmarks to write, or null to keep the document's own. */
    val bookmarks: List<Bookmark>? = null,
    /** The page labels to write, by output position, or null to keep the document's own. */
    val pageLabels: List<LabelRange>? = null,
    /** The properties to write, or null to keep the document's own. */
    val properties: DocProperties? = null,
    /** Files to take out of the document and put in, or null to leave them. */
    val attachments: AttachmentChanges? = null,
    /**
     * How many pages the plan started with. Defaults to the page count at
     * construction, and survives every [copy], which is what lets [hasChanges]
     * notice that an insert-at-the-end changed the document even though every
     * page still sits at its own index, untouched.
     */
    val basePageCount: Int = pages.size,
) {
    val kept: List<PageState> get() = pages.filterNot { it.deleted }

    fun marksFor(sourceIndex: Int) = marks.filter { it.sourceIndex == sourceIndex }

    fun redactionsFor(sourceIndex: Int) =
        redactions.filter { sourceIndex in it.targets }.map { it.rule }

    val hasChanges: Boolean
        get() = watermark != null || pageNumbers != null || headerFooter != null || marks.isNotEmpty() ||
            formValues.isNotEmpty() || flattenForm || redactions.isNotEmpty() || bookmarks != null ||
            markups != MarkupMode.KEEP || greyscale || properties != null || attachments != null || pageLabels != null ||
            pages.size != basePageCount ||
            pages.withIndex().any { (position, state) ->
                state.sourceIndex != position || !state.isUntouched
            }
}

object EditPlanBuilder {

    fun identity(pageCount: Int) = EditPlan((0 until pageCount).map { PageState(it) })

    fun build(pageCount: Int, ops: List<EditOp>): EditPlan =
        ops.fold(identity(pageCount)) { plan, op -> apply(plan, op) }

    private fun apply(plan: EditPlan, op: EditOp): EditPlan = when (op) {
        // Rotation accumulates: turning twice by 90 should end up at 180.
        is RotatePages -> plan.mapTargets(op.targets) {
            it.copy(rotationDelta = it.rotationDelta + op.degrees)
        }

        // Crop and scale replace, because the controls that produce them report an
        // absolute value rather than a delta.
        is CropPages -> plan.mapTargets(op.targets) { it.copy(crop = op.insets) }

        // Scaling by a factor and refitting onto a sheet are two answers to the
        // same question, so each clears the other rather than stacking.
        is ScalePages -> plan.mapTargets(op.targets) {
            it.copy(scale = op.factor, resize = null)
        }
        is ResizePages -> plan.mapTargets(op.targets) {
            it.copy(resize = op.target, scale = 1f)
        }

        is DeletePages -> plan.mapTargets(op.targets) { it.copy(deleted = true) }
        is RestorePages -> plan.mapTargets(op.targets) { it.copy(deleted = false) }

        is MovePage -> {
            val current = plan.pages.indexOfFirst { it.sourceIndex == op.sourceIndex }
            if (current < 0) {
                plan
            } else {
                val target = (current + op.offset).coerceIn(0, plan.pages.lastIndex)
                plan.copy(
                    pages = plan.pages.toMutableList().also { list ->
                        list.add(target, list.removeAt(current))
                    },
                )
            }
        }

        is InsertPages -> plan.copy(
            pages = plan.pages.toMutableList().also { list ->
                list.addAll(
                    op.position.coerceIn(0, list.size),
                    (0 until op.count).map { PageState(op.startIndex + it) },
                )
            },
        )

        ReversePages -> plan.copy(pages = plan.pages.reversed())

        is SetWatermark -> plan.copy(watermark = op.options)
        is SetPageNumbers -> plan.copy(pageNumbers = op.options)
        is SetHeaderFooter -> plan.copy(headerFooter = op.options?.takeUnless { it.isEmpty })

        is AddMark -> plan.copy(marks = plan.marks + op.mark)
        is UpdateMark -> plan.copy(
            marks = plan.marks.map { if (it.id == op.mark.id) op.mark else it },
        )
        is RemoveMark -> plan.copy(marks = plan.marks.filterNot { it.id == op.id })

        is FillForm -> plan.copy(formValues = plan.formValues + op.values, flattenForm = op.flatten)

        is AddRedaction -> plan.copy(redactions = plan.redactions + op.redaction)
        ClearRedactions -> plan.copy(redactions = emptyList())
        is SetBookmarks -> plan.copy(bookmarks = op.bookmarks)
        is SetMarkups -> plan.copy(markups = op.mode)
        is SetGreyscale -> plan.copy(greyscale = op.on)
        is SetProperties -> plan.copy(properties = op.properties)
        is SetPageLabels -> plan.copy(pageLabels = op.ranges)
        is SetAttachments -> plan.copy(attachments = op.changes.takeUnless { it.isEmpty })
        is TiltPages -> plan.copy(
            pages = plan.pages.map { page -> op.angles[page.sourceIndex]?.let { page.copy(tilt = it) } ?: page },
        )
    }

    private fun EditPlan.mapTargets(
        targets: Set<Int>,
        transform: (PageState) -> PageState,
    ) = copy(
        pages = pages.map { if (it.sourceIndex in targets) transform(it) else it },
    )
}

/**
 * Applies an [EditPlan] to a document.
 *
 * Order matters and is fixed here: pages are placed in their final order first,
 * then each page is scaled, cropped and rotated, then the watermark goes on, and
 * page numbers go on last so they reflect the order and count the reader will
 * actually see.
 */
object PdfEditor {

    /**
     * One document contributing pages to a plan.
     *
     * [pageCount] is only consulted to work out which source owns a global page
     * index; the export path never needs it because the combined document's page
     * order *is* the global order.
     */
    data class PlanSource(
        val file: File,
        val password: String? = null,
        val pageCount: Int = 0,
    )

    /** Single-document convenience: every index belongs to the one source. */
    suspend fun applyPlan(
        input: File,
        output: File,
        plan: EditPlan,
        password: String? = null,
        onProgress: Progress = {},
    ) = applyPlan(
        sources = listOf(PlanSource(input, password, Int.MAX_VALUE)),
        output = output,
        plan = plan,
        onProgress = onProgress,
    )

    suspend fun applyPlan(
        sources: List<PlanSource>,
        output: File,
        plan: EditPlan,
        onProgress: Progress = {},
    ) = withContext(Dispatchers.IO) {
        val kept = plan.kept
        require(kept.isNotEmpty()) { S.keepOnePage }
        require(sources.isNotEmpty()) { S.noDocument }

        val open = mutableListOf<PDDocument>()
        try {
            val document = PdfOps.load(sources[0].file, sources[0].password)
                .also { open += it }
            // Before merging: the plan names fields as the original document
            // names them, and a merge may rename clashing ones.
            PdfForms.apply(document, plan.formValues)

            // Append every inserted document to the end, in the order they were
            // registered. The combined page list then lines up exactly with the
            // global index space the plan speaks in — page k of source n sits at
            // (pages before n) + k — so no other mapping is needed. Sources are
            // never skipped, even ones an undo left unreferenced: skipping would
            // shift every index after them.
            val merger = PDFMergerUtility()
            sources.drop(1).forEachIndexed { index, source ->
                val extra = PdfOps.load(source.file, source.password).also { open += it }
                merger.appendDocument(document, extra)
                onProgress(0.25f * (index + 1f) / (sources.size - 1f))
            }

            // While every page is still attached, so each field is drawn onto its own.
            // Redacting burns the form in too: the preview always shows it burned
            // in, and what a field holds has to be on the page to be found there.
            if (plan.flattenForm || plan.redactions.isNotEmpty()) PdfForms.flatten(document)
            PdfCleanup.applyMarkups(document, plan.markups)

            // Read while every page is in place, so each entry's page has an index.
            // Merged documents' bookmarks are here too: the merge appended them.
            val ownBookmarks = PdfBookmarks.read(document)

            val originals = (0 until document.numberOfPages).map { document.getPage(it) }
            originals.forEach { PdfOps.pinInheritedAttributes(it) }
            // Detach everything, then re-attach only what the plan keeps, in order.
            originals.forEach { document.pages.remove(it) }

            val scratchDir = sources[0].file.parentFile ?: output.parentFile
            var flattenedAny = false
            val droppedAnnotations = mutableSetOf<COSBase>()
            kept.forEachIndexed { position, state ->
                val page = originals.getOrNull(state.sourceIndex)
                    ?: error(S.pageNotInDocument(state.sourceIndex + 1))
                applyPageState(document, page, state)
                // Marks go on after the page geometry is settled, so an opaque
                // white-out lands exactly where the user drew it.
                val marks = marksFor(page, plan, state.sourceIndex)
                if (drawMarks(document, page, marks.filterNot { it is FieldMark }, scratchDir, droppedAnnotations)) {
                    flattenedAny = true
                }
                // Fields last, onto the page as it now is, so a field drawn over a
                // flattened page is still a field.
                PdfFields.add(document, page, marks.filterIsInstance<FieldMark>())
                document.addPage(page)
                onProgress(0.25f + 0.5f * (position + 1f) / kept.size)
            }
            if (flattenedAny) {
                // A tagged PDF's structure tree can repeat a page's text as
                // /ActualText or /Alt. Once a page is flattened those entries would
                // be the only surviving copy of what the white-out removed.
                document.documentCatalog.cosObject.removeItem(COSName.STRUCT_TREE_ROOT)
                document.documentCatalog.cosObject.removeItem(COSName.MARK_INFO)
                dropFormFields(document, droppedAnnotations)
            }

            // Rewritten whenever a page went: a bookmark still pointing at a deleted
            // page would carry that page, content and all, into the saved file.
            val keptIndices = kept.mapTo(HashSet()) { it.sourceIndex }
            val bookmarks = plan.bookmarks
                ?: ownBookmarks.takeIf { list -> list.any { it.sourceIndex !in keptIndices } }
            if (bookmarks != null) {
                PdfBookmarks.write(document, bookmarks) { index ->
                    originals.getOrNull(index)?.takeIf { index in keptIndices }
                }
            }

            // Fields added here are locked with the rest when the form is.
            if (plan.flattenForm && plan.marks.any { it is FieldMark }) PdfForms.flatten(document)

            stampWatermark(document, plan)
            onProgress(0.85f)
            stampPageNumbers(document, plan, firstOutputPosition = 0)
            stampHeaderFooter(document, plan, firstOutputPosition = 0)
            if (plan.greyscale) document.pages.forEach { PdfScan.greyPage(document, it) }
            plan.pageLabels?.let { PdfArrange.writeLabels(document, it) }
            plan.properties?.let { PdfDocInfo.applyProperties(document, it) }
            plan.attachments?.let { PdfDocInfo.applyAttachments(document, it) }

            with(PdfOps) { document.prepareForSave() }
            document.save(output)
            onProgress(1f)
        } finally {
            open.forEach { runCatching { it.close() } }
        }
    }

    /** Single-document convenience: every index belongs to the one source. */
    suspend fun renderPreview(
        input: File,
        plan: EditPlan,
        outputPosition: Int,
        targetWidthPx: Int,
        workDir: File,
        password: String? = null,
    ): PageImage? = renderPreview(
        sources = listOf(PlanSource(input, password, Int.MAX_VALUE)),
        plan = plan,
        outputPosition = outputPosition,
        targetWidthPx = targetWidthPx,
        workDir = workDir,
    )

    /**
     * Renders exactly one output page, as the export would produce it.
     *
     * One-shot form of [openPreview]: builds the page, renders it [targetWidthPx]
     * wide and throws the rest away. Null if the page could not be built.
     */
    suspend fun renderPreview(
        sources: List<PlanSource>,
        plan: EditPlan,
        outputPosition: Int,
        targetWidthPx: Int,
        workDir: File,
    ): PageImage? = openPreview(sources, plan, outputPosition, workDir)?.use { page ->
        try {
            page.render(targetWidthPx)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * Builds exactly one output page, as the export would produce it, and keeps
     * it open so it can be rendered again: whole, or one zoomed-in window at a time.
     *
     * Built as a single-page document so preview cost does not grow with the size
     * of the original — a 400-page file previews as fast as a 4-page one. Only
     * the source that owns the page is opened, so inserting a large document
     * does not slow down previews of the others' pages either.
     *
     * The caller owns the result and must [PreviewPage.close] it. Null if the
     * page could not be built.
     */
    suspend fun openPreview(
        sources: List<PlanSource>,
        plan: EditPlan,
        outputPosition: Int,
        workDir: File,
    ): PreviewPage? {
        val temp = File(workDir, "preview-${System.nanoTime()}.pdf")
        val built = try {
            withContext(Dispatchers.IO) { buildPreview(sources, plan, outputPosition, workDir, temp) }
        } catch (e: CancellationException) {
            temp.delete()
            throw e
        } catch (t: Throwable) {
            false
        }
        // Nothing suspends from here on, so a cancellation cannot drop an open page.
        return try {
            if (built) PreviewPage(temp, PdfRasterizer.open(temp)) else null
        } catch (t: Throwable) {
            null
        } finally {
            if (!built) temp.delete()
        }
    }

    /**
     * Writes the page at [outputPosition] as it stands, edits and all, as a
     * one-page document: what a duplicate of it starts as. Stamps that go on
     * every page are left off, since the copy gets them again with the rest.
     */
    suspend fun writePageAsShown(
        sources: List<PlanSource>,
        plan: EditPlan,
        outputPosition: Int,
        workDir: File,
        output: File,
    ): Boolean = withContext(Dispatchers.IO) {
        buildPreview(
            sources,
            plan.copy(watermark = null, pageNumbers = null, headerFooter = null, greyscale = false),
            outputPosition,
            workDir,
            output,
        )
    }

    /** Writes the one-page document for [openPreview] to [output]; false if there is no such page. */
    private suspend fun buildPreview(
        sources: List<PlanSource>,
        plan: EditPlan,
        outputPosition: Int,
        workDir: File,
        output: File,
    ): Boolean {
        val kept = plan.kept
        val state = kept.getOrNull(outputPosition) ?: return false

        // Walk the sources' index runs to find the one this page belongs to.
        var owner: PlanSource? = null
        var localIndex = state.sourceIndex
        var firstIndex = 0
        for (source in sources) {
            if (state.sourceIndex < firstIndex + source.pageCount) {
                owner = source
                localIndex = state.sourceIndex - firstIndex
                break
            }
            firstIndex += source.pageCount
        }
        val resolved = owner ?: return false

        PdfOps.load(resolved.file, resolved.password).use { document ->
            // The same steps as the export, in the same order.
            if (resolved === sources.first()) PdfForms.apply(document, plan.formValues)
            // Then the form is always burned into the page here, locked or not:
            // Android's renderer before Android 15 skips form fields entirely, so
            // a live field would preview blank. Flattening draws each field's own
            // appearance, which is exactly what a viewer shows for the saved file.
            // A form too broken to flatten still previews, just without it.
            runCatching { PdfForms.flatten(document) }
            PdfCleanup.applyMarkups(document, plan.markups)

            val originals = (0 until document.numberOfPages).map { document.getPage(it) }
            val page = originals.getOrNull(localIndex) ?: return false
            originals.forEach { PdfOps.pinInheritedAttributes(it) }
            originals.forEach { document.pages.remove(it) }

            applyPageState(document, page, state)
            val marks = marksFor(page, plan, state.sourceIndex)
            drawMarks(
                document, page, marks.filterNot { it is FieldMark }, workDir,
                droppedAnnotations = mutableSetOf(),
            )
            document.addPage(page)
            // New fields burned in too, for the reason above: what is drawn is
            // the field as a viewer shows it. After the page is back in the
            // document, since flattening only looks at the document's pages.
            val fields = marks.filterIsInstance<FieldMark>()
            if (fields.isNotEmpty()) {
                PdfFields.add(document, page, fields)
                runCatching { PdfForms.flatten(document) }
            }

            stampWatermark(document, plan)
            // Tell the stamper where this page sits in the finished document so
            // the number shown is the number that will be printed.
            stampPageNumbers(
                document = document,
                plan = plan,
                firstOutputPosition = outputPosition,
                totalOutputPages = kept.size,
            )
            stampHeaderFooter(
                document = document,
                plan = plan,
                firstOutputPosition = outputPosition,
                totalOutputPages = kept.size,
            )
            if (plan.greyscale) document.pages.forEach { PdfScan.greyPage(document, it) }

            with(PdfOps) { document.prepareForSave() }
            document.save(output)
        }
        return true
    }

    private fun applyPageState(
        document: com.tom_roush.pdfbox.pdmodel.PDDocument,
        page: com.tom_roush.pdfbox.pdmodel.PDPage,
        state: PageState,
    ) {
        // Order matters, and this is the only order that is right.
        //
        // Rotation first: both of the steps after it read the page's final /Rotate
        // to work out which edge is which. Cropping second, so that resizing fits
        // what the reader can actually see onto the sheet rather than the full
        // uncropped page. Sizing last.
        // Straightening comes before all of them: it acts on the content inside
        // the page, the way the page was scanned, and the rest act on the sheet.
        PdfScan.tiltPage(document, page, state.tilt)
        page.rotation = PdfOps.normalizeRotation(page.rotation + state.rotationDelta)
        PdfDraw.cropPage(page, state.crop)
        val resize = state.resize
        if (resize != null) {
            PdfDraw.resizePage(document, page, resize)
        } else {
            PdfDraw.scalePage(document, page, state.scale)
        }
    }

    /**
     * What goes on [page]: black boxes over whatever the plan's redactions find,
     * then the user's own marks. Searched once the page geometry is settled, so
     * the boxes sit on the text as the reader will see it, and before the user's
     * marks are drawn, so text the user typed is not mistaken for the document's.
     */
    private fun marksFor(page: PDPage, plan: EditPlan, sourceIndex: Int): List<PageMark> {
        val rules = plan.redactionsFor(sourceIndex)
        val covers = if (rules.isEmpty()) emptyList() else PdfRedact.cover(page, rules, sourceIndex)
        return covers + plan.marksFor(sourceIndex)
    }

    /**
     * Draws [marks] onto [page], flattening it if any of them is an opaque fill.
     *
     * An opaque white-out only *looks* like it removes what is under it: the
     * original text stays in the content stream, where copy, search and any text
     * extractor still find it. So everything up to and including the last opaque
     * fill is burned into a picture of the page, and only the marks added after it
     * are drawn on top as real content. Drawing order, and so what the page looks
     * like, is exactly what the user built.
     *
     * Shared by export and preview, so the preview shows the flattened page too.
     *
     * @param droppedAnnotations collects the annotations a flattened page loses,
     * so their form fields can be removed from the document too.
     * @return true if the page was flattened.
     */
    private suspend fun drawMarks(
        document: PDDocument,
        page: PDPage,
        marks: List<PageMark>,
        scratchDir: File,
        droppedAnnotations: MutableSet<COSBase>,
    ): Boolean {
        val lastOpaque = marks.indexOfLast { it is FillMark && !it.isHighlight }
        if (lastOpaque < 0) {
            PdfDraw.drawMarks(document, page, marks)
            return false
        }
        PdfDraw.drawMarks(document, page, marks.subList(0, lastOpaque + 1))
        flattenPage(document, page, scratchDir, droppedAnnotations)
        PdfDraw.drawMarks(document, page, marks.subList(lastOpaque + 1, marks.size))
        return true
    }

    /**
     * Replaces [page]'s content with a single image of how it currently looks.
     *
     * The page ends up upright (rotation 0) with its boxes set to the displayed
     * size, so marks drawn on it afterwards still land where the user put them.
     * Everything that could still carry the old content goes: content streams,
     * resources, annotations, the embedded thumbnail and per-page metadata.
     */
    private suspend fun flattenPage(
        document: PDDocument,
        page: PDPage,
        scratchDir: File,
        droppedAnnotations: MutableSet<COSBase>,
    ) {
        val box = page.cropBox
        val quarterTurned = PdfOps.normalizeRotation(page.rotation).let { it == 90 || it == 270 }
        val width = if (quarterTurned) box.height else box.width
        val height = if (quarterTurned) box.width else box.height

        // Annotations are dropped, not rendered: they can hold text of their own,
        // and their /P back-reference would drag the whole page tree into the copy.
        page.cosObject.getCOSArray(COSName.ANNOTS)?.forEach { entry ->
            (entry as? COSObject)?.`object`?.let(droppedAnnotations::add)
                ?: droppedAnnotations.add(entry)
        }
        page.cosObject.removeItem(COSName.ANNOTS)

        // The platform renderer needs a file, so copy just this page into one.
        val temp = File(scratchDir, "flatten-${System.nanoTime()}.pdf")
        val bitmap = try {
            PDDocument().use { single ->
                val cloner = PDFCloneUtility(single)
                val copy = COSDictionary()
                for ((key, value) in page.cosObject.entrySet()) {
                    if (key != COSName.PARENT) copy.setItem(key, cloner.cloneForNewDocument(value))
                }
                single.addPage(PDPage(copy))
                single.save(temp)
            }
            PdfRasterizer.open(temp).use { it.renderAtDpi(0, FLATTEN_DPI) }
        } finally {
            temp.delete()
        }

        try {
            // Rendered onto white, so there is no transparency to keep.
            bitmap.dropAlpha()
            val image = JPEGFactory.createFromImage(document, bitmap, FLATTEN_JPEG_QUALITY)
            for (name in FLATTEN_DROPPED_KEYS) page.cosObject.removeItem(name)
            page.resources = PDResources()
            page.rotation = 0
            val sheet = PDRectangle(0f, 0f, width, height)
            page.mediaBox = sheet
            page.cropBox = sheet
            PDPageContentStream(
                document,
                page,
                PDPageContentStream.AppendMode.OVERWRITE,
                true,
            ).use { stream -> stream.drawImage(image, 0f, 0f, width, height) }
        } finally {
            bitmap.release()
        }
    }

    /**
     * Removes form fields whose widgets were on a flattened page.
     *
     * Dropping a page's annotations takes the widgets off the page, but the form
     * itself still lists each field, and a field's value — whatever was typed into
     * it — lives on the field, not the page. Left in place, a name or account
     * number typed into a field the user whited out would still be in the file.
     *
     * Walks the field tree removing every widget in [droppedAnnotations], then any
     * field left with no widgets and no child fields. XFA data duplicates field
     * values in XML, so it goes too whenever a field is removed.
     */
    private fun dropFormFields(document: PDDocument, droppedAnnotations: Set<COSBase>) {
        if (droppedAnnotations.isEmpty()) return
        val form = document.documentCatalog.cosObject
            .getCOSDictionary(COSName.ACRO_FORM) ?: return
        val fields = form.getCOSArray(COSName.FIELDS) ?: return
        if (pruneFields(fields, droppedAnnotations)) {
            form.removeItem(COSName.XFA)
        }
    }

    /** @return true if anything was removed from [fields]. */
    private fun pruneFields(fields: COSArray, dropped: Set<COSBase>): Boolean {
        var removed = false
        for (index in fields.size() - 1 downTo 0) {
            val raw = fields.get(index)
            val field = ((raw as? COSObject)?.`object` ?: raw) as? COSDictionary ?: continue
            val remove = if (field in dropped) {
                // A widget, or a field merged with its only widget.
                true
            } else {
                val kids = field.getCOSArray(COSName.KIDS)
                if (kids == null) {
                    false
                } else {
                    if (pruneFields(kids, dropped)) removed = true
                    kids.size() == 0
                }
            }
            if (remove) {
                fields.remove(index)
                removed = true
            }
        }
        return removed
    }

    /** Sharp enough to read small print, small enough to keep files sensible. */
    private const val FLATTEN_DPI = 200
    private const val FLATTEN_JPEG_QUALITY = 0.9f

    private val FLATTEN_DROPPED_KEYS = listOf(
        COSName.THUMB,
        COSName.getPDFName("PieceInfo"),
        COSName.METADATA,
        COSName.STRUCT_PARENTS,
        COSName.TRIM_BOX,
        COSName.BLEED_BOX,
        COSName.ART_BOX,
    )

    private fun stampWatermark(
        document: com.tom_roush.pdfbox.pdmodel.PDDocument,
        plan: EditPlan,
    ) {
        val options = plan.watermark ?: return
        val line = PdfDraw.watermarkLine(options)
        if (line.isBlank) return
        for (index in 0 until document.numberOfPages) {
            PdfDraw.watermarkPage(document, document.getPage(index), options, line)
        }
    }

    /**
     * @param firstOutputPosition the position, in the finished document, of this
     * document's first page. Zero for a real export; the previewed page's index
     * when rendering a one-page preview.
     * @param totalOutputPages the finished document's page count, which a preview
     * cannot infer from the single page it holds.
     */
    private fun stampPageNumbers(
        document: com.tom_roush.pdfbox.pdmodel.PDDocument,
        plan: EditPlan,
        firstOutputPosition: Int,
        totalOutputPages: Int = document.numberOfPages,
    ) {
        val options = plan.pageNumbers ?: return
        for (index in 0 until document.numberOfPages) {
            val outputPosition = firstOutputPosition + index
            if (outputPosition < options.firstPageIndex) continue
            val label = PdfOps.pageNumberLabel(
                options = options,
                positionAmongNumbered = outputPosition - options.firstPageIndex,
                totalPages = totalOutputPages,
            )
            PdfDraw.labelPage(document, document.getPage(index), label, options)
        }
    }

    /** Like [stampPageNumbers], for every slot of the header and footer. */
    private fun stampHeaderFooter(
        document: PDDocument,
        plan: EditPlan,
        firstOutputPosition: Int,
        totalOutputPages: Int = document.numberOfPages,
    ) {
        val options = plan.headerFooter ?: return
        val numbered = (totalOutputPages - options.firstPageIndex).coerceAtLeast(1)
        // One date for the whole document, even one written across midnight.
        val today = LocalDate.now()
        for (index in 0 until document.numberOfPages) {
            val outputPosition = firstOutputPosition + index
            if (outputPosition < options.firstPageIndex) continue
            for ((position, format) in options.slots) {
                if (format.isBlank()) continue
                val label = PdfOps.fillTokens(
                    format,
                    number = options.startNumber + outputPosition - options.firstPageIndex,
                    total = options.startNumber + numbered - 1,
                    date = today,
                )
                PdfDraw.labelPage(
                    document, document.getPage(index), label,
                    position, options.fontSize, options.marginPoints, options.color,
                )
            }
        }
    }
}

/**
 * One built preview page from [PdfEditor.openPreview], ready to render.
 *
 * Holds a small temporary PDF open; [close] releases it and deletes the file.
 * Safe to close while a render is in flight: that render fails instead.
 */
class PreviewPage internal constructor(
    private val file: File,
    private val rasterizer: PdfRasterizer,
) : Closeable {

    /** The whole page, [widthPx] wide. */
    suspend fun render(widthPx: Int): PageImage = rasterizer.renderByWidth(0, widthPx)

    /** One window of the page as it looks [fullWidthPx] wide; see [PdfRasterizer.renderRegion]. */
    suspend fun renderRegion(fullWidthPx: Int, left: Int, top: Int, width: Int, height: Int): PageImage =
        rasterizer.renderRegion(0, fullWidthPx, left, top, width, height)

    override fun close() {
        rasterizer.close()
        file.delete()
    }
}
