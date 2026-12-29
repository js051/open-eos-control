package dev.openeos.control.ui

import dev.openeos.control.data.CameraMediaItem
import dev.openeos.control.data.isPhotoMedia
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

// Bound ClipData and grants, not the number of photos that may be selected or browsed.
internal const val IMPORT_GRANT_LIMIT = 100
internal const val IMPORT_PROFILE_KEY = "dev.openeos.camera_import.capabilities.v1"

internal data class ImportReceiverProfile(
    val formats: Set<String>,
    val editable: Set<String>,
    val batchLimit: Int,
    val byteLimit: Long?,
    val declared: Boolean,
)

private val canonFormats = setOf("jpeg", "cr2", "cr3", "heif")

/** V1 manifest and Intent remain strictly unchanged. Absent and invalid declarations are different. */
internal fun parseImportProfile(value: String?): ImportReceiverProfile? {
    if (value == null) return ImportReceiverProfile(setOf("jpeg", "cr2", "cr3"), emptySet(), IMPORT_GRANT_LIMIT, null, false)
    if (value.isBlank() || value.length > 512) return null
    val fields = linkedMapOf<String, String>()
    for (part in value.split(';')) {
        val key = part.substringBefore('=')
        val field = part.substringAfter('=', "")
        if (key !in setOf("formats", "editable", "maxItems", "maxBytes") || field.isBlank() ||
            fields.put(key, field) != null) return null
    }
    fun readFormats(key: String): Set<String> = fields[key]?.split(',')?.toSet().orEmpty()
    val formats = readFormats("formats")
    val editable = readFormats("editable")
    val max = fields["maxItems"]?.toIntOrNull()?.takeIf { it > 0 } ?: return null
    val bytes = fields["maxBytes"]?.let { it.toLongOrNull()?.takeIf { n -> n > 0 } ?: return null }
    if (formats.isEmpty() || !formats.all { it in canonFormats } || !formats.containsAll(editable)) return null
    return ImportReceiverProfile(formats, editable, minOf(IMPORT_GRANT_LIMIT, max), bytes, true)
}

internal class ImportPhoto(
    val item: CameraMediaItem,
    val local: SavedCameraOriginal? = null,
    val savedId: DeliveredJpegId? = null,
    val bytes: Long? = local?.publication?.byteLength ?: item.sizeBytes,
) {
    val filename = safeMediaFilename(item.name.substringAfterLast('/').substringAfterLast('\\'))
    val companionKey = if (savedId == null) item.companionKey() else null
    val format: String? = if (!item.isPhotoMedia) null else when (item.name.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "jpeg"
        "cr2" -> "cr2"
        "cr3" -> "cr3"
        "hif", "heif", "heic" -> "heif"
        else -> null
    }
}

internal data class CameraImportPlan(
    val receiver: ImportReceiverProfile,
    val batches: List<List<ImportPhoto>>,
    val excluded: List<ImportPhoto>,
    val generation: Long?,
    val companionIds: Set<String>,
    val sameNamePositions: Map<ImportPhoto, Int>,
    val position: Int = 0,
    val retry: List<ImportPhoto> = emptyList(),
    val result: CameraImportReceiptSummary? = null,
    val useSaved: Boolean = true,
) {
    val current get() = retry.ifEmpty { batches.getOrNull(position).orEmpty() }
    val isRetry get() = retry.isNotEmpty()
    val requiresReview get() = batches.size != 1 || excluded.isNotEmpty() || sameNamePositions.isNotEmpty() ||
        current.any { it.local != null } ||
        (!receiver.declared && (current.size > 1 || current.any { it.format != "jpeg" })) ||
        (receiver.declared && current.any { it.format !in receiver.editable })

    /** Map by manifest position, never by filename or by the receiver's receipt order. */
    fun after(summary: CameraImportReceiptSummary?): CameraImportPlan? {
        if (summary == null || summary.cancelled != 0 ||
            summary.completed + summary.failed != current.size || summary.failedPositions.size != summary.failed ||
            summary.failedPositions.any { it !in current.indices }) return null
        val failed = current.filterIndexed { index, _ -> index in summary.failedPositions }
        if (failed.isEmpty() && position + 1 == batches.size) return null
        return copy(position = if (failed.isEmpty()) position + 1 else position, retry = failed, result = summary)
    }
}

internal fun planCameraImport(
    selection: List<ImportPhoto>,
    receiver: ImportReceiverProfile,
    generation: Long?,
): CameraImportPlan {
    // Resolve ambiguity before filtering or batching. A smaller retry cannot prove a new pairing.
    val pairs = selection.groupBy { it.companionKey }
        .filter { (key, group) -> key != null && group.size == 2 &&
            group.count { it.format == "jpeg" } == 1 && group.count { it.format == "cr2" || it.format == "cr3" } == 1 }
    val sameNamePositions = selection.withIndex().groupBy { it.value.filename.lowercase() }.values
        .filter { it.size > 1 }.flatten().associate { it.value to it.index + 1 }
    val batches = mutableListOf<MutableList<ImportPhoto>>()
    val excluded = mutableListOf<ImportPhoto>()
    val seen = hashSetOf<ImportPhoto>()
    var bytes = 0L
    for (photo in selection) {
        if (!seen.add(photo)) continue
        val group = pairs[photo.companionKey] ?: listOf(photo)
        seen.addAll(group)
        val maxBytes = receiver.byteLimit ?: Long.MAX_VALUE
        if (group.size > receiver.batchLimit || group.any {
                it.format !in receiver.formats || (it.bytes == null && receiver.byteLimit != null) ||
                    (it.bytes != null && it.bytes <= 0)
            }) {
            excluded.addAll(group)
            continue
        }
        val size = cameraImportBytes(group.map { it.bytes })
        if (size > maxBytes) {
            excluded.addAll(group)
            continue
        }
        if (batches.isEmpty() || batches.last().size + group.size > receiver.batchLimit || size > maxBytes - bytes) {
            batches.add(mutableListOf())
            bytes = 0L
        }
        batches.last().addAll(group)
        bytes += size
    }
    return CameraImportPlan(receiver, batches, excluded, generation,
        companionIds = pairs.values.flatten().mapTo(hashSetOf()) { it.item.id },
        sameNamePositions = sameNamePositions)
}

/** In-memory review only. The existing handoff owner still owns all files, jobs and grants. */
internal class CameraImportReview {
    private val pending = MutableStateFlow<CameraImportPlan?>(null)
    val state = pending.asStateFlow()
    private var submitted: Pair<Long, CameraImportPlan>? = null

    fun show(plan: CameraImportPlan) { pending.value = plan }
    fun dismiss() { pending.value = null }
    fun submitted(token: Long, plan: CameraImportPlan) {
        submitted = token to plan
        dismiss()
    }

    fun retireCamera() {
        if (pending.value?.generation != null) dismiss()
        if (submitted?.second?.generation != null) submitted = null
    }

    fun finished(result: CameraImportHandoffResult) {
        val (_, previous) = submitted?.takeIf { it.first == result.token && !result.cleanupUnconfirmed } ?: return
        submitted = null
        previous.after(result.outcome?.summary)?.let(::show)
    }
}
