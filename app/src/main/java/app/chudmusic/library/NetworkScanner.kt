package app.chudmusic.library

import app.chudmusic.data.ChudDatabase
import app.chudmusic.data.NetworkSourceEntity
import app.chudmusic.data.TrackEntity
import app.chudmusic.model.Source
import app.chudmusic.model.Track
import app.chudmusic.net.CachedRemoteFile
import app.chudmusic.net.NetworkSources
import app.chudmusic.net.RemoteAuthFailed
import app.chudmusic.net.RemoteEntry
import app.chudmusic.net.RemoteFile
import app.chudmusic.net.RemoteFs
import app.chudmusic.net.RemoteUnreachable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/**
 * Scans one network place. Same rules as the PC app (§32):
 * - incremental: a file with the same size and date is not read again;
 * - each request is a network round trip: folders listed 6 at a time, tags read 4 at a time;
 * - an unreachable place changes nothing (a NAS asleep or the phone away from home never empties the library);
 * - a file that disappeared leaves the library but stays in its playlists, flagged unavailable;
 *   a file moved or renamed inside the source (same size, same duration) is followed by its playlists,
 *   its history and its dates ([Moved]).
 */
class NetworkScanner(private val db: ChudDatabase, private val sources: NetworkSources, private val covers: CoverStore) {
    companion object {
        /** Tracks written per batch: a stopped scan loses at most this many tag reads. */
        const val FLUSH_EVERY = 25
        /** Files queued at once, four being read: not one coroutine per file of a huge share. */
        private const val READ_AHEAD = 400
        /** [NetworkSourceEntity.lastError]: what went wrong, explained by the settings screen. */
        const val ERROR_AUTH = "auth"
        const val ERROR_FOLDER = "folder"
        const val ERROR_UNREACHABLE = "unreachable"
        const val ERROR_EMPTY = "empty"

        private val RETRY_MS = longArrayOf(2_000, 5_000, 15_000, 30_000)
        private val PICTURES = setOf("jpg", "jpeg", "png")

        /** Every audio file, and the pictures of each folder that holds some. */
        internal class Walked(val files: List<RemoteEntry>, val images: Map<String, List<RemoteEntry>>)

        /** A folder to list, and what each folder above it holds. */
        private class Step(val dir: String, val above: List<Set<RemoteEntry>>)

        /**
         * Lists every folder from [root], 6 at a time (each listing is one round trip). A link to a
         * folder above would make a share endless (A/B/A/B/A…): a folder that holds exactly what one
         * of those above it holds (names, sizes, dates) is that very folder, not entered again. A
         * server that gives no dates only has names to go by, and Live/Live/Live is a real path: three
         * times the same are needed then.
         */
        internal suspend fun walk(root: String, list: suspend (dir: String) -> List<RemoteEntry>): Walked = coroutineScope {
            val files = ArrayList<RemoteEntry>()
            val images = HashMap<String, List<RemoteEntry>>()
            val sem = Semaphore(6)
            var level = listOf(Step(root, emptyList()))
            while (level.isNotEmpty()) {
                val listed = level.map { step -> async { sem.withPermit { step to list(step.dir) } } }.awaitAll()
                val next = ArrayList<Step>()
                for ((step, entries) in listed) {
                    val folders = entries.filter { it.isDir && !it.name.startsWith(".") && !it.name.startsWith("@") && it.name != "#recycle" }
                    if (folders.isNotEmpty()) {
                        val content = entries.mapTo(HashSet()) { it.copy(path = "") }
                        if (step.above.count { it == content } >= (if (content.any { it.mtime > 0 }) 1 else 3)) continue
                        val above = step.above + listOf(content)
                        folders.mapTo(next) { Step(it.path, above) }
                    }
                    entries.filterTo(files) { !it.isDir && TagReader.isAudio(it.name) }
                    val pictures = entries.filter { !it.isDir && it.name.substringAfterLast('.').lowercase() in PICTURES }
                    if (pictures.isNotEmpty()) images[step.dir] = pictures
                }
                level = next
            }
            Walked(files, images)
        }
    }

    data class Result(val tracks: Int, val read: Int, val error: String?)

    /** What the end of a scan needs to remember of a file it read. */
    private class Fresh(val id: String, val path: String, val folder: String?, val size: Long?, val durationMs: Long?, val cover: String?)

    /** Nothing left where there was music. */
    private class NothingLeft : java.io.IOException()

    /** The cover of each folder, looked for by one file at a time: a picture of several megabytes is not read four times. */
    private class FolderCovers {
        private val found = HashMap<String, String?>()
        private val looking = HashSet<String>()

        @Synchronized operator fun get(dir: String?): String? = found[dir]

        /** True when the caller is to look for the cover of [dir] ([done] says what it found, [giveUp] that it could not look). */
        @Synchronized fun claim(dir: String): Boolean = dir !in found && looking.add(dir)

        @Synchronized fun done(dir: String, cover: String?) { found[dir] = cover; looking -= dir }
        @Synchronized fun giveUp(dir: String) { looking -= dir }
    }

    suspend fun scan(source: NetworkSourceEntity, onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): Result = withContext(Dispatchers.IO) {
        try {
            read(source, onProgress)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Everything read so far is written: the next scan goes on from there.
            fail(source, e)
        }
    }

    private suspend fun read(source: NetworkSourceEntity, onProgress: (done: Int, total: Int) -> Unit): Result {
        val fs = sources.fsFor(source).second
        val closed = HashSet<String>()
        val root = source.rootPath.trim('/')
        val walked = walk(root) { dir -> listOrNothing(fs, dir, dir == root, closed) }
        val files = walked.files

        val existing = db.tracks().knownByNetworkSource(source.id).associateBy { it.path }
        // The folder is there but holds nothing any more: most often a disk its server has not mounted. The
        // library is left as it is, like for a server that does not answer.
        if (files.isEmpty() && closed.isEmpty() && existing.values.any { it.inLibrary && it.available }) throw NothingLeft()
        val excludedIds = db.sources().exclusions().toSet()
        val toRead = files.filter { f -> existing[f.path]?.let { it.sizeBytes != f.size || it.mtime != f.mtime || !it.available } ?: true }
        // Counted over every file, those already read included: a scan that goes on after a stop
        // shows "400/1200" and climbs, instead of a new count from 0 that looks like starting over.
        val done = AtomicInteger(files.size - toRead.size)
        val total = files.size
        onProgress(done.get(), total)
        val folderCovers = FolderCovers()
        val sem = Semaphore(4)
        val now = System.currentTimeMillis()
        val mtimes = HashMap<String, Long>(toRead.size * 2).apply { toRead.forEach { put(it.path, it.mtime) } }
        // Kept under their file name, without their date: the next scan reads them again.
        val unread = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        fun entity(t: Track): TrackEntity {
            val old = existing[t.path]
            val withCover = if (t.coverUri == null) t.copy(coverUri = folderCovers[t.folder]) else t
            val e = TrackEntity.from(withCover, inLibrary = t.id !in excludedIds, mtime = if (t.path in unread) null else mtimes[t.path], now = now)
            return if (old != null) e.copy(addedAt = old.addedAt, lastPlayedAt = old.lastPlayedAt, playCount = old.playCount) else e
        }

        // Written by batches as they are read: a scan stopped halfway (app closed, phone off) keeps
        // what it read, and the next one only reads the rest (same size and date = not read again).
        val batch = BatchWriter(FLUSH_EVERY) { db.tracks().upsert(it.map(::entity)) }
        val fresh = ArrayList<Fresh>(toRead.size)
        try {
            for (part in toRead.chunked(READ_AHEAD)) {
                fresh += coroutineScope {
                    part.map { f ->
                        async {
                            sem.withPermit {
                                ensureActive()
                                var attempt = 0
                                val t = resuming(fs) { readOne(source, fs, f, folderCovers, walked.images, unread, again = attempt++ > 0) }
                                batch.add(t)
                                onProgress(done.incrementAndGet(), total)
                                Fresh(t.id, f.path, t.folder, t.sizeBytes, t.durationMs, t.coverUri)
                            }
                        }
                    }.awaitAll()
                }
            }
        } finally {
            withContext(NonCancellable) { batch.flush() }
        }

        // A track read while its folder's cover was being extracted gets it now.
        fresh.filter { f -> folderCovers[f.folder].let { it != null && it != f.cover } }.groupBy { it.folder }.forEach { (dir, list) ->
            list.map { it.id }.chunked(500).forEach { db.tracks().setCover(it, folderCovers[dir]) }
        }
        // Unchanged files: make sure they are in the library (a source re-added after removal).
        files.mapNotNull { existing[it.path] }.filter { !it.inLibrary && it.id !in excludedIds && it.available }
            .map { it.id }.chunked(500).forEach { db.tracks().joinLibrary(it) }

        // Gone: out of the library, flagged unavailable; followed by its playlists if it moved.
        val present = files.mapTo(HashSet()) { it.path }
        // What lies in a folder that could not be opened is not known to be gone.
        val gone = existing.values.filter { k -> k.path !in present && closed.none { k.path?.startsWith("$it/") == true } }
        db.tracks().follow(Moved.pairs(gone, fresh.filter { it.path !in existing.keys }.map { Moved.Seen(it.id, it.path, it.size, it.durationMs) }))
        gone.filter { it.available }.map { it.id }.chunked(500).forEach { db.tracks().leaveLibrary(it); db.tracks().setAvailable(it, false) }
        db.tracks().purgeOrphans()
        db.sources().scanned(source.id, System.currentTimeMillis(), null, total)
        return Result(total, fresh.size, null)
    }

    /**
     * Runs [block] again after a lost connection, waiting longer each time ([RETRY_MS]): a Wi-Fi that
     * drops for a minute only pauses the scan. A refused password is not retried.
     */
    private suspend fun <T> resuming(fs: RemoteFs, waits: LongArray = RETRY_MS, block: () -> T): T {
        for (wait in waits) {
            try {
                return block()
            } catch (e: RemoteAuthFailed) {
                throw e
            } catch (e: java.io.FileNotFoundException) {
                throw e
            } catch (_: java.io.IOException) {
                delay(wait)
                fs.networkChanged()
            }
        }
        return block()
    }

    private suspend fun fail(source: NetworkSourceEntity, e: Exception): Result {
        val msg = when (e) {
            is RemoteAuthFailed -> ERROR_AUTH
            is java.io.FileNotFoundException -> ERROR_FOLDER
            is NothingLeft -> ERROR_EMPTY
            is java.io.IOException -> ERROR_UNREACHABLE
            else -> e.message ?: e.javaClass.simpleName
        }
        db.sources().scanned(source.id, System.currentTimeMillis(), msg, source.trackCount)
        return Result(source.trackCount, 0, msg)
    }

    /** A folder deleted during the scan, or one the account may not open ([closed]), is skipped; not the root. */
    private suspend fun listOrNothing(fs: RemoteFs, dir: String, root: Boolean, closed: MutableSet<String>): List<RemoteEntry> = try {
        // A place that never answered is off, or the phone is away from it: no insisting.
        resuming(fs, if (root) RETRY_MS.copyOf(1) else RETRY_MS) { fs.list(dir) }
    } catch (e: java.io.FileNotFoundException) {
        if (root) throw e else emptyList()
    } catch (e: RemoteAuthFailed) {
        if (root) throw e
        synchronized(closed) { closed += dir }
        emptyList()
    }

    /** Remembers that a read failed: MediaMetadataRetriever swallows it and only says "no tags". */
    private class Watched(private val inner: RemoteFile) : RemoteFile {
        var failure: java.io.IOException? = null
        override val length: Long get() = guard { inner.length }
        override fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int = guard { inner.read(pos, buf, off, len) }
        private fun <T> guard(block: () -> T): T = try {
            block()
        } catch (e: java.io.IOException) {
            failure = e
            throw e
        } catch (e: RuntimeException) {
            // smbj's own exceptions (connection reset, session gone).
            failure = RemoteUnreachable(e.message ?: e.javaClass.simpleName, e)
            throw e
        }
        override fun close() { runCatching { inner.close() } }
    }

    /**
     * Throws when the connection is lost while the file is read: written then, the track would keep
     * no tags until its file changes. A file that cannot be read on a share that answers is kept
     * under its file name, and noted in [unread]: a network that comes and goes looks the same.
     */
    private fun readOne(source: NetworkSourceEntity, fs: RemoteFs, f: RemoteEntry, folderCovers: FolderCovers, images: Map<String, List<RemoteEntry>>, unread: MutableSet<String>, again: Boolean): Track {
        val dir = f.path.substringBeforeLast('/', "")
        val looksForCover = folderCovers.claim(dir)
        try {
            return readOne(source, fs, f, dir, folderCovers, looksForCover, images, unread, again)
        } catch (e: Exception) {
            if (looksForCover) folderCovers.giveUp(dir)
            throw e
        }
    }

    private fun readOne(
        source: NetworkSourceEntity, fs: RemoteFs, f: RemoteEntry, dir: String, folderCovers: FolderCovers, looksForCover: Boolean, images: Map<String, List<RemoteEntry>>, unread: MutableSet<String>, again: Boolean,
    ): Track {
        val coverKey = covers.keyFor("net", source.id.toString(), dir)
        val known = if (looksForCover) covers.existing(coverKey) else null
        val tags = try {
            fs.open(f.path).use { raw ->
                val file = Watched(raw)
                val t = TagReader.read(CachedRemoteFile(file), withPicture = looksForCover && known == null)
                file.failure?.let { throw it }
                t
            }
        } catch (e: Exception) {
            if (e is RemoteAuthFailed || e is java.io.FileNotFoundException) null
            else {
                // Does the share still answer, the second time? Then this file alone is the problem. The
                // first time proves nothing: the connection may have come back between the two.
                if (!again || runCatching { fs.list(dir) }.isFailure) throw (e as? java.io.IOException ?: RemoteUnreachable(e.message ?: e.javaClass.simpleName, e))
                unread += f.path
                null
            }
        }
        val (guessTitle, guessArtist) = TagReader.guessFromName(f.name)
        // One cover per folder; the tracks read while it was being extracted get it after the scan.
        val cover = if (!looksForCover) folderCovers[dir] else {
            (known ?: tags?.picture?.let { covers.saveBytes(coverKey, it) } ?: folderImage(fs, images[dir], coverKey, again))
                .also { folderCovers.done(dir, it) }
        }
        return Track(
            id = "net:${source.id}:${f.path}",
            source = Source.NETWORK,
            uri = NetworkSources.trackUri(source.id, f.path),
            title = tags?.title ?: guessTitle,
            artist = tags?.artist ?: guessArtist,
            album = tags?.album,
            albumArtist = tags?.albumArtist,
            durationMs = tags?.durationMs,
            trackNo = tags?.trackNo,
            discNo = tags?.discNo,
            year = tags?.year,
            genre = tags?.genre,
            coverUri = cover ?: covers.webCover(Track(id = "", source = Source.NETWORK, uri = "", title = "", album = tags?.album, albumArtist = tags?.albumArtist, sourceId = source.id, folder = dir)),
            mime = tags?.mime,
            sizeBytes = f.size,
            path = f.path,
            sourceId = source.id,
            folder = dir,
            available = true,
        )
    }

    private fun folderImage(fs: RemoteFs, imgs: List<RemoteEntry>?, key: String, again: Boolean): String? {
        if (imgs.isNullOrEmpty()) return null
        val pick = imgs.minByOrNull { img ->
            val n = img.name.substringBeforeLast('.').lowercase()
            TagReader.IMAGE_NAMES.indexOf(n).let { if (it < 0) 99 else it }
        } ?: return null
        if (pick.size > 15_000_000) return null
        return runCatching {
            fs.open(pick.path).use { f ->
                // The size the server gives when the file is opened, not only the listing's: never trusted blindly.
                val bytes = ByteArray(f.length.takeIf { it in 1..15_000_000 }?.toInt() ?: return null)
                var got = 0
                while (got < bytes.size) { val n = f.read(got.toLong(), bytes, got, bytes.size - got); if (n <= 0) break; got += n }
                covers.saveBytes(key, bytes)
            }
        }.getOrElse { if (!again && it is java.io.IOException && it !is RemoteAuthFailed && it !is java.io.FileNotFoundException) throw it else null }
    }
}
