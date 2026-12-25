package app.chudmusic.library

import app.chudmusic.data.KnownFile
import kotlin.math.abs

/**
 * A file the library knows, seen again under another id: moved or renamed on its share, or numbered
 * anew by Android, which does it when it rebuilds its media index and on every new phone. Its place
 * in the playlists, its history and its date follow it ([app.chudmusic.data.TrackDao.follow]).
 */
object Moved {
    /** A file found by a scan, as far as recognising it goes. */
    class Seen(val id: String, val path: String?, val size: Long?, val durationMs: Long?)

    /** The new id of each file of [lost] found among [seen]: the same path, else the only one of its size and duration. */
    fun pairs(lost: List<KnownFile>, seen: List<Seen>): Map<String, String> {
        if (lost.isEmpty() || seen.isEmpty()) return emptyMap()
        val byPath = seen.filter { it.path != null }.associateBy { it.path }
        val bySize = seen.groupBy { it.size }
        val out = LinkedHashMap<String, String>()
        for (k in lost) {
            val now = k.path?.let { byPath[it] }
                ?: k.sizeBytes?.takeIf { it > 0 }?.let { size -> bySize[size]?.singleOrNull { sameLength(k, it) } }
            if (now != null && now.id != k.id) out[k.id] = now.id
        }
        return out
    }

    /**
     * Whether the number of the phone's file [old] now belongs to another one. Its path is still there,
     * under another number ([pathElsewhere]); or it is not, and [now] has neither its size nor its
     * length: a file renamed is still itself, even with new tags.
     */
    fun numberReused(old: KnownFile, now: Seen, pathElsewhere: () -> Boolean): Boolean =
        old.path != now.path && (pathElsewhere() || (old.sizeBytes != now.size && !sameLength(old, now)))

    private fun sameLength(k: KnownFile, s: Seen) = k.durationMs == null || s.durationMs == null || abs(k.durationMs - s.durationMs) < 1500
}
