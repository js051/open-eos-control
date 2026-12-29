package dev.openeos.control.ui

import android.net.Uri
import dev.openeos.control.data.CameraMediaItem
import dev.openeos.control.data.isPhotoMedia

/** Only handles to successful writes, scoped to a live connection. Never exported or persisted. */
internal class SessionOriginals {
    private val entries = linkedMapOf<String, SavedCameraOriginal>()
    private var generation = 0L

    @Synchronized
    fun reset(generation: Long) {
        entries.clear()
        this.generation = generation
    }

    @Synchronized
    fun remember(generation: Long, item: CameraMediaItem, publication: PublishedGalleryOriginal, gallery: Boolean) {
        if (generation != this.generation || !item.isPhotoMedia || publication.byteLength <= 0L) return
        if (item.sizeBytes != null && item.sizeBytes != publication.byteLength) return
        // A document picker can replace a previous destination. Retire the old handle immediately.
        entries.values.removeAll { it.publication.uriValue == publication.uriValue }
        entries.remove(item.id)
        entries[item.id] = SavedCameraOriginal(item, publication, gallery)
        if (entries.size > DeliveredJpegStore.MAX_ENTRIES) entries.remove(entries.keys.first())
    }

    /** Offer a choice, never treat a matching filename or listing as proof of identical bytes. */
    @Synchronized
    fun candidates(generation: Long, selection: List<CameraMediaItem>): Map<String, SavedCameraOriginal> {
        if (generation != this.generation) return emptyMap()
        return selection.mapNotNull { item ->
            val local = entries[item.id] ?: return@mapNotNull null
            if (!local.matches(item)) return@mapNotNull null
            item.id to local
        }.toMap()
    }
}

internal class SavedCameraOriginal(
    val item: CameraMediaItem,
    val publication: PublishedGalleryOriginal,
    val gallery: Boolean,
) {
    val uri: Uri get() = publication.uri
    val evidence get() = CameraImportOriginalEvidence(publication.byteLength, publication.sha256)

    fun matches(candidate: CameraMediaItem): Boolean = candidate.id == item.id && candidate.name == item.name &&
        candidate.storageScope == item.storageScope && candidate.folder?.id == item.folder?.id &&
        candidate.captureTime == item.captureTime && (candidate.sizeBytes == null || candidate.sizeBytes == publication.byteLength)
}
