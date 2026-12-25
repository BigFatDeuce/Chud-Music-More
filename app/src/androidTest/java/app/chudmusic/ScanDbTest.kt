package app.chudmusic

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.chudmusic.data.ChudDatabase
import app.chudmusic.data.ExclusionEntity
import app.chudmusic.data.LoudnessEntity
import app.chudmusic.data.NetKind
import app.chudmusic.data.NetworkSourceEntity
import app.chudmusic.data.PlayHistoryEntity
import app.chudmusic.data.RecentPlayEntity
import app.chudmusic.data.TrackEntity
import app.chudmusic.library.CoverStore
import app.chudmusic.library.NetworkScanner
import app.chudmusic.model.Source
import app.chudmusic.model.Track
import app.chudmusic.net.NetworkSources
import app.chudmusic.playlists.Playlists
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * What scans and playlists write, in the SQLite of a phone or an emulator (docs/TESTING.md). The
 * database is in memory: nothing of the installed app is touched.
 */
@RunWith(AndroidJUnit4::class)
class ScanDbTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val db = Room.inMemoryDatabaseBuilder(context, ChudDatabase::class.java).build()
    private val playlists = Playlists(db)
    @After fun close() = db.close()

    private fun song(id: String, cover: String? = null, added: Long = 1000) =
        TrackEntity.from(Track(id, Source.LOCAL, "content://$id", id, path = "/Music/$id.mp3", sizeBytes = 5, durationMs = 60_000, coverUri = cover), inLibrary = true, mtime = 1, now = added)

    private suspend fun listenedTo(id: String) {
        db.stats().insertHistory(PlayHistoryEntity(trackId = id, playedAt = 5))
        db.stats().putRecent(RecentPlayEntity(id, 5))
        db.stats().addListen("2026-12-01", 10, id, Source.LOCAL, 40, id, null, null)
        db.loudness().put(LoudnessEntity(id, -14f, 1f, 1))
        db.tracks().notePlayed(id, 5)
    }

    /** Android gave the file another number: its playlists, its history and its dates are those of the same song. */
    @Test fun aMovedSongKeepsEverything() = runBlocking {
        db.tracks().upsert(listOf(song("local:1", added = 1000), song("local:2", added = 9000), song("local:3")))
        listenedTo("local:1")
        val p = playlists.create("P", listOf("local:3", "local:1", "local:1").map { db.tracks().get(it)!!.toTrack() })
        db.tracks().follow(mapOf("local:1" to "local:2"))
        assertNull(db.tracks().get("local:1"))
        assertEquals(listOf("local:3", "local:2", "local:2"), playlists.tracks(p).map { it.id })
        val now = db.tracks().get("local:2")!!
        assertEquals(listOf(1000L, 5L, 1L), listOf(now.addedAt, now.lastPlayedAt, now.playCount.toLong()))
        assertEquals(1, db.stats().trackHistory("local:2").plays)
        assertEquals(40L, db.stats().trackSeconds("local:2"))
        assertNotNull(db.stats().recent("local:2"))
        assertNotNull(db.loudness().get("local:2"))
    }

    /** Another song took the number: the playlist holds the old one still, missing, not the newcomer. */
    @Test fun aNumberTakenByAnotherSongDoesNotChangeThePlaylists() = runBlocking {
        db.tracks().upsert(listOf(song("local:1")))
        listenedTo("local:1")
        val p = playlists.create("P", listOf(db.tracks().get("local:1")!!.toTrack()))
        db.tracks().setAside("local:1", "gone:7:local:1")
        db.tracks().upsert(listOf(song("local:1", added = 2000)))
        val kept = playlists.tracks(p).single()
        assertEquals("gone:7:local:1", kept.id)
        assertFalse(kept.available)
        assertEquals(0, db.tracks().get("local:1")!!.playCount)
        assertEquals(1, db.stats().trackHistory("gone:7:local:1").plays)
        assertEquals(0, db.stats().trackHistory("local:1").plays)
        // Its own file, found later under a third number.
        db.tracks().upsert(listOf(song("local:9")))
        db.tracks().follow(mapOf("gone:7:local:1" to "local:9"))
        assertEquals(listOf("local:9"), playlists.tracks(p).map { it.id })
    }

    /** Restored on another phone: the pictures are not there, and the numbers are those of other files. */
    @Test fun aRestoredLibraryLooksForItsCoversAgain() = runBlocking {
        db.tracks().upsert(listOf(song("local:1", cover = "file:///data/x.jpg"), song("yt:a", cover = "https://i.ytimg.com/a.jpg")))
        val p = playlists.create("P")
        playlists.setCover(p, "file:///data/p.jpg")
        db.sources().exclude(listOf(ExclusionEntity("local:4"), ExclusionEntity("net:1:a.mp3")))
        assertEquals(1, db.tracks().ownCovers())
        db.tracks().onAnotherPhone()
        assertEquals(0, db.tracks().ownCovers())
        assertNull(db.tracks().get("local:1")!!.mtime)
        assertEquals("https://i.ytimg.com/a.jpg", db.tracks().get("yt:a")!!.coverUri)
        assertNull(db.playlists().get(p)!!.cover)
        assertEquals(listOf("net:1:a.mp3"), db.sources().exclusions())
    }

    @Test fun aLongPlaylistIsCutAndReordered() = runBlocking {
        val songs = List(1500) { song("local:$it") }
        db.tracks().upsert(songs)
        val p = playlists.create("P", songs.map { it.toTrack() })
        val entries = playlists.entries(p)
        playlists.remove(p, entries.filterIndexed { i, _ -> i % 3 != 0 }.map { it.entryId })
        assertEquals(List(500) { it * 3 }.map { "local:$it" }, playlists.tracks(p).map { it.id })
        assertEquals(List(500) { it }, db.playlists().entries(p).map { it.position })
        val left = playlists.entries(p)
        playlists.reorder(p, listOf(left[2]) .plus(left - left[2]).map { it.entryId })
        assertEquals(listOf("local:6", "local:0", "local:3", "local:9"), playlists.tracks(p).take(4).map { it.id })
        assertTrue(runCatching { playlists.reorder(p, left.drop(1).map { it.entryId }) }.isFailure)
        assertEquals(500, playlists.tracks(p).size)
    }

    /** A disk its server has not mounted lists an empty folder: the library was emptied. */
    @Test fun anEmptyPlaceKeepsItsSongs() = runBlocking {
        OneFolder(listOf("A - One.mp3", "B - Two.mp3", "C - Three.mp3")).use { server ->
            val id = db.sources().upsert(NetworkSourceEntity(kind = NetKind.WEBDAV, name = "N", host = "127.0.0.1", port = server.port, share = "dav", useHttps = false))
            val scanner = NetworkScanner(db, NetworkSources(db.sources()), CoverStore(context))
            suspend fun scan() = scanner.scan(db.sources().get(id)!!)
            assertEquals(NetworkScanner.Result(3, 3, null), scan())
            assertEquals(setOf("One", "Two", "Three"), db.tracks().knownByNetworkSource(id).mapTo(HashSet()) { db.tracks().get(it.id)!!.title })
            assertEquals("nothing new, nothing read", NetworkScanner.Result(3, 0, null), scan())
            server.files = emptyList()
            assertEquals(NetworkScanner.ERROR_EMPTY, scan().error)
            assertEquals(3, db.tracks().libraryCountNow())
            assertEquals(3, db.sources().get(id)!!.trackCount)
            server.files = listOf("A - One.mp3")
            assertNull(scan().error)
            assertEquals("really deleted", 1, db.tracks().libraryCountNow())
        }
    }

    /** The Wi-Fi came and went during the scan: the song kept its file name for a title, for good. */
    @Test fun aFileThatCouldNotBeReadIsReadAgain() = runBlocking {
        OneFolder(listOf("A - One.mp3", "B - Two.mp3")).use { server ->
            val id = db.sources().upsert(NetworkSourceEntity(kind = NetKind.WEBDAV, name = "N", host = "127.0.0.1", port = server.port, share = "dav", useHttps = false))
            val scanner = NetworkScanner(db, NetworkSources(db.sources()), CoverStore(context))
            suspend fun scan() = scanner.scan(db.sources().get(id)!!)
            server.broken = "One"
            assertEquals(NetworkScanner.Result(2, 2, null), scan())
            assertEquals("in the library all the same", 2, db.tracks().libraryCountNow())
            server.broken = null
            assertEquals("the one that was not read", NetworkScanner.Result(2, 1, null), scan())
            assertEquals(NetworkScanner.Result(2, 0, null), scan())
        }
    }

    /** The least of a WebDAV server: one folder, and files that hold no tags. */
    private class OneFolder(@Volatile var files: List<String>) : AutoCloseable {
        /** A file whose answer never comes. */
        @Volatile var broken: String? = null
        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port = socket.localPort

        init {
            thread(isDaemon = true) {
                while (true) {
                    val s = try { socket.accept() } catch (_: IOException) { return@thread }
                    thread(isDaemon = true) { runCatching { s.use(::answer) } }
                }
            }
        }

        private fun answer(s: Socket) {
            val from = s.getInputStream().buffered()
            fun line(): String { val b = StringBuilder(); while (true) { val c = from.read(); if (c < 0 || c == '\n'.code) return b.toString().trim(); b.append(c.toChar()) } }
            val asked = line()
            val method = asked.substringBefore(' ')
            var length = 0
            while (true) { val h = line(); if (h.isEmpty()) break; if (h.startsWith("content-length:", true)) length = h.substringAfter(':').trim().toInt() }
            repeat(length) { from.read() }
            if (method != "PROPFIND" && broken?.let { it in asked } == true) return
            val (status, body) = if (method == "PROPFIND") "207 Multi-Status" to listing() else "200 OK" to "no tags here".repeat(20)
            s.getOutputStream().write("HTTP/1.1 $status\r\nContent-Type: application/xml\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray())
        }

        private fun listing() = files.joinToString("", """<d:multistatus xmlns:d="DAV:"><d:response><d:href>/dav/</d:href></d:response>""", "</d:multistatus>") {
            """<d:response><d:href>/dav/${it.replace(" ", "%20")}</d:href><d:propstat><d:prop><d:getcontentlength>240</d:getcontentlength>
               <d:getlastmodified>Tue, 01 Dec 2026 10:00:00 GMT</d:getlastmodified></d:prop></d:propstat></d:response>"""
        }

        override fun close() = socket.close()
    }
}
