package app.chudmusic

import androidx.media3.common.PlaybackException
import app.chudmusic.audio.CrossfadeMixer
import app.chudmusic.data.KnownFile
import app.chudmusic.data.LyricsCacheEntity
import app.chudmusic.data.LyricsDao
import app.chudmusic.data.NetKind
import app.chudmusic.data.NetworkSourceEntity
import app.chudmusic.library.Library
import app.chudmusic.library.Moved
import app.chudmusic.library.NetworkScanner
import app.chudmusic.library.OnlineCovers
import app.chudmusic.library.PagedTracks
import app.chudmusic.library.randomRank
import app.chudmusic.lyrics.EmbeddedLyrics
import app.chudmusic.lyrics.Lyrics
import app.chudmusic.model.Source
import app.chudmusic.model.Track
import app.chudmusic.net.CachedRemoteFile
import app.chudmusic.net.HttpException
import app.chudmusic.net.NetAddress
import app.chudmusic.net.NetworkSources
import app.chudmusic.net.RemoteAuthFailed
import app.chudmusic.net.RemoteEntry
import app.chudmusic.net.RemoteFile
import app.chudmusic.net.RemoteFs
import app.chudmusic.net.RemoteUnreachable
import app.chudmusic.net.SmbFs
import app.chudmusic.net.WebDavFs
import app.chudmusic.playback.LibraryCallback
import app.chudmusic.playback.PlaybackService.SkipReason
import app.chudmusic.playlists.PlaylistExchange
import app.chudmusic.ui.youtube.YtSearch
import app.chudmusic.youtube.InnerTube
import app.chudmusic.youtube.LinkImports
import app.chudmusic.youtube.YouTubeException
import app.chudmusic.youtube.YouTubeStreams
import app.chudmusic.youtube.YtArtistItem
import app.chudmusic.youtube.YtItem
import app.chudmusic.youtube.YtSearchPage
import app.chudmusic.youtube.YtSearchType
import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.common.SMBRuntimeException
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.PrivateContentException
import org.schabi.newpipe.extractor.exceptions.SignInConfirmNotBotException
import java.io.FileNotFoundException
import java.net.InetSocketAddress
import java.net.SocketException
import java.nio.ShortBuffer

/** 0.5.0: what the review of the whole app found, one test each. */
class Fixes050Test {

    // ── WebDAV: what a listing says ─────────────────────────────────────────────────────────

    private var server: HttpServer? = null
    @After fun stop() { server?.stop(0) }

    /** A WebDAV place whose folder is [folder], on a server that answers [body] to everything. */
    private fun place(folder: String, body: String, type: String = "application/xml; charset=utf-8"): RemoteFs {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { server = it }
        s.createContext("/") { ex ->
            // The address asked for is the folder's own, however its name is written.
            val bytes = if (ex.requestURI.path.trimEnd('/') == folder) body.toByteArray() else ByteArray(0)
            ex.responseHeaders.add("Content-Type", type)
            ex.sendResponseHeaders(if (bytes.isEmpty()) 404 else if (type.startsWith("application")) 207 else 200, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty()) ex.responseBody.write(bytes)
            ex.close()
        }
        s.start()
        return NetworkSources.create(NetworkSourceEntity(kind = NetKind.WEBDAV, name = "", host = "127.0.0.1", port = s.address.port, share = folder, useHttps = false), null)
    }

    @Test fun davNamesAreReadAsTheyAre() {
        val fs = place(
            "/dav/Été @home #1",
            """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:">
            <d:response><d:href>/dav/%C3%89t%C3%A9%20%40home%20%231/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
            <d:response><d:href>http://nas/dav/%c3%89t%c3%a9%20@home%20%231/Rock+Roll%20100%25.mp3</d:href><d:propstat><d:prop>
              <d:lockdiscovery><d:activelock><d:owner><d:href>http://someone/else</d:href></d:owner></d:activelock></d:lockdiscovery>
              <d:getcontentlength>12</d:getcontentlength></d:prop></d:propstat></d:response>
            </d:multistatus>""",
        )
        assertEquals(listOf(RemoteEntry("Rock+Roll 100%.mp3", "Rock+Roll 100%.mp3", false, 12, 0)), fs.list(""))
    }

    /** A public Wi-Fi's sign-in page answers 200 to everything: read as an empty folder, it emptied the library. */
    @Test fun aPageThatIsNoListingIsNotAnEmptyFolder() {
        val pages = listOf(
            "<!DOCTYPE html><html><head><title>Wi-Fi</title><meta charset=utf-8></head><body><br>Sign in</body></html>" to "text/html",
            "<html xmlns=\"http://www.w3.org/1999/xhtml\"><body><p>Sign in</p></body></html>" to "text/html",
            "<html xmlns=\"http://www.w3.org/1999/xhtml\"><body><p>Sign in</p></body></html>" to "application/xhtml+xml",
        )
        for ((page, type) in pages) {
            assertThrows(type, RemoteUnreachable::class.java) { place("/dav", page, type).list("") }
            stop()
        }
        val empty = """<d:multistatus xmlns:d="DAV:"><d:response><d:href>/dav/</d:href></d:response></d:multistatus>"""
        assertEquals(emptyList<RemoteEntry>(), place("/dav", empty).list(""))
    }

    @Test fun davPathsFromTheFolderOfThePlace() {
        assertEquals("a/b+c.mp3", WebDavFs.relativePath("/dav/me/a/b+c.mp3", "/dav/me/"))
        assertEquals("a@b", WebDavFs.relativePath("https://h:8443/dav/me/a%40b/", "/dav/me/"))
        assertEquals("", WebDavFs.relativePath("/dav/me%40home", "/dav/me@home/"))
        assertEquals("dav.mp3", WebDavFs.relativePath("/dav.mp3", "/"))
        assertEquals("", WebDavFs.relativePath("https://h", "/"))
        // Not a folder of the same beginning.
        assertEquals("dav/media/a", WebDavFs.relativePath("/dav/media/a", "/dav/me/"))
    }

    // ── A file whose size the server does not say ───────────────────────────────────────────

    private class Unsized(val content: ByteArray, override val length: Long = -1) : RemoteFile {
        var reads = 0
        override fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int {
            reads++
            if (pos >= content.size) return -1
            // As a socket does: less than asked.
            val n = minOf(len, content.size - pos.toInt(), 700)
            content.copyInto(buf, off, pos.toInt(), pos.toInt() + n)
            return n
        }
        override fun close() {}
    }

    @Test fun fileOfUnknownSizeIsReadToItsEnd() {
        val content = ByteArray(5000) { (it * 7).toByte() }
        for (length in listOf(-1L, 5000L)) {
            val inner = Unsized(content, length)
            val f = CachedRemoteFile(inner, blockSize = 1024, maxBlocks = 3)
            val out = ByteArray(6000)
            var got = 0
            while (true) { val n = f.read(got.toLong(), out, got, minOf(1500, out.size - got)); if (n <= 0) break; got += n }
            assertEquals(5000, got)
            assertTrue(content.contentEquals(out.copyOf(got)))
            val before = inner.reads
            assertEquals(1, f.read(4999, out, 0, 10))
            assertEquals("kept in memory", before, inner.reads)
            assertEquals(-1, f.read(5000, out, 0, 10))
        }
    }

    // ── SMB: what is worth a new connection ─────────────────────────────────────────────────

    @Test fun onlyALostConnectionIsMadeAgain() {
        fun answer(s: NtStatus) = SMBApiException(s.value, SMB2MessageCommandCode.SMB2_CREATE, null)
        assertTrue(SmbFs.failure(answer(NtStatus.STATUS_OBJECT_NAME_NOT_FOUND)) is FileNotFoundException)
        assertTrue(SmbFs.failure(answer(NtStatus.STATUS_OBJECT_PATH_NOT_FOUND)) is FileNotFoundException)
        assertTrue(SmbFs.failure(answer(NtStatus.STATUS_ACCESS_DENIED)) is RemoteAuthFailed)
        assertTrue(SmbFs.failure(answer(NtStatus.STATUS_LOGON_FAILURE)) is RemoteAuthFailed)
        assertTrue(SmbFs.failure(answer(NtStatus.STATUS_NETWORK_NAME_DELETED)) is RemoteUnreachable)
        // How smbj reports a connection cut in the middle of a request.
        val cut = SMBRuntimeException("cut")
        assertSame(cut, (SmbFs.failure(cut) as RemoteUnreachable).cause)
        assertTrue(SmbFs.failure(SocketException("reset")) is RemoteUnreachable)
        // A bug stays one.
        val bug = IllegalStateException()
        assertSame(bug, SmbFs.failure(bug))
    }

    @Test fun aScanDoesNotCloseTheConnectionOfTheMusic() {
        val nas = NetworkSourceEntity(id = 1, kind = NetKind.SMB, name = "NAS", host = "nas", share = "music", username = "me", passwordEnc = "x")
        assertTrue(NetworkSources.sameConnection(nas, nas.copy(name = "Salon", rootPath = "a", lastScanAt = 5, lastError = "empty", trackCount = 9)))
        for (other in listOf(nas.copy(host = "nas2"), nas.copy(port = 446), nas.copy(share = "m"), nas.copy(username = null), nas.copy(passwordEnc = "y"), nas.copy(domain = "D"))) {
            assertFalse("$other", NetworkSources.sameConnection(nas, other))
        }
    }

    // ── The form of a network place ─────────────────────────────────────────────────────────

    @Test fun pastedAddressesOfPlaces() {
        fun smb(host: String, share: String = "", root: String = "", port: Int? = null, user: String? = null) = NetAddress(NetKind.SMB, host, port, share, root, user)
        fun dav(host: String, path: String = "", port: Int? = null, user: String? = null, https: Boolean = true) = NetAddress(NetKind.WEBDAV, host, port, path, user = user, https = https)
        val cases = mapOf(
            """\\nas\Musique\Rock\Années 80\""" to smb("nas", "Musique", "Rock/Années 80"),
            "//192.168.1.20/Music" to smb("192.168.1.20", "Music"),
            "smb://nas" to smb("nas"),
            " SMB://me:secret@nas_salon:4455/My%20Music/A+B/100% #1 " to smb("nas_salon", "My Music", "A+B/100% #1", 4455, "me"),
            "smb://[fe80::1]:445/a" to smb("[fe80::1]", "a", port = 445),
            "https://cloud.example.com/remote.php/dav/files/me%40home/" to dav("cloud.example.com", "remote.php/dav/files/me@home"),
            "davs://me@h:8443/a b/é+è?x=1#y" to dav("h", "a b/é+è", 8443, "me"),
            "http://nas:5005" to dav("nas", port = 5005, https = false),
            "dav://nas/dav" to dav("nas", "dav", https = false),
        )
        for ((text, wanted) in cases) assertEquals(text, wanted, NetAddress.parse(text))
        for (text in listOf("", "nas", "192.168.1.20", "nas/Musique", "\\\\", "smb://", "https:///dav", "http://nas:99999/dav", "http://nas:x/dav", "ftp://nas/a")) {
            assertNull(text, NetAddress.parse(text))
        }
    }

    // ── Network scan ────────────────────────────────────────────────────────────────────────

    private fun dir(name: String, mtime: Long = 1) = RemoteEntry(name, "", true, 0, mtime)
    private fun file(name: String, size: Long = 10) = RemoteEntry(name, "", false, size, 1)

    /** [tree]: what each folder holds. [alias]: folders that are links to others. */
    private fun walk(tree: Map<String, List<RemoteEntry>>, alias: (String) -> String = { it }): Pair<List<String>, Int> = runBlocking {
        var listed = 0
        val found = withTimeout(10_000) {
            NetworkScanner.walk("") { d ->
                check(++listed < 1000) { "endless" }
                tree[alias(d)].orEmpty().map { it.copy(path = if (d.isEmpty()) it.name else "$d/${it.name}") }
            }
        }
        found.files.map { it.path }.sorted() to listed
    }

    @Test fun aLinkToAFolderAboveIsNotFollowedForEver() {
        val tree = mapOf(
            "" to listOf(dir("Rock"), dir("Jazz"), file("a.mp3")),
            "Rock" to listOf(dir("Live"), file("b.flac")),
            "Rock/Live" to listOf(file("c.ogg"), file("cover.jpg"), file("notes.txt")),
            "Jazz" to listOf(dir("all music"), file("d.mp3")),
        )
        // Jazz/all music is the whole share again.
        val (files, listed) = walk(tree) { it.replace(Regex("^(Jazz/all music/?)+"), "") }
        assertEquals(listOf("Jazz/d.mp3", "Rock/Live/c.ogg", "Rock/b.flac", "a.mp3"), files)
        assertEquals(5, listed)
    }

    @Test fun foldersOfTheSameNameAreAllRead() {
        // No date from this server: Live/Live/Live/x.mp3 is a real path, not a link.
        val live = listOf(dir("Live", 0))
        val tree = mapOf("" to live, "Live" to live, "Live/Live" to live, "Live/Live/Live" to listOf(file("x.mp3")))
        assertEquals(listOf("Live/Live/Live/x.mp3"), walk(tree).first)
        // But a link stays one, even without dates.
        assertTrue(walk(mapOf("" to live)) { "" }.second < 10)
        // Two albums that hold the same files are two albums.
        val same = listOf(file("01.mp3"))
        assertEquals(2, walk(mapOf("" to listOf(dir("A"), dir("B")), "A" to same, "B" to same)).first.size)
    }

    // ── A file seen again under another id ──────────────────────────────────────────────────

    private fun known(id: String, path: String?, size: Long?, seconds: Long? = 200) =
        KnownFile(id, path, size, 1, available = true, inLibrary = true, coverUri = null, addedAt = 1, lastPlayedAt = null, playCount = 0, durationMs = seconds?.times(1000))
    private fun seen(id: String, path: String?, size: Long?, seconds: Long? = 200) = Moved.Seen(id, path, size, seconds?.times(1000))

    @Test fun aMovedFileIsRecognised() {
        assertEquals("same path, whatever changed in it", mapOf("local:1" to "local:7"), Moved.pairs(listOf(known("local:1", "/a.mp3", 5)), listOf(seen("local:7", "/a.mp3", 9, 100))))
        assertEquals("same size and length", mapOf("1" to "2"), Moved.pairs(listOf(known("1", "/a.mp3", 5)), listOf(seen("2", "/b/a.mp3", 5), seen("3", "/c.mp3", 5, 90))))
        assertEquals("two candidates: not guessed", emptyMap<String, String>(), Moved.pairs(listOf(known("1", "/a.mp3", 5)), listOf(seen("2", "/b.mp3", 5), seen("3", "/c.mp3", 5))))
        assertEquals("an unknown size says nothing", emptyMap<String, String>(), Moved.pairs(listOf(known("1", "/a.mp3", 0)), listOf(seen("2", "/b.mp3", 0))))
        assertEquals("not moved", emptyMap<String, String>(), Moved.pairs(listOf(known("1", "/a.mp3", 5)), listOf(seen("1", "/a.mp3", 5))))
    }

    /** Android numbered its files anew (a new phone, an index rebuilt): the playlists played other songs. */
    @Test fun aNumberTakenByAnotherSongIsNoticed() {
        val old = known("local:1", "/Music/a.mp3", 5)
        fun reused(now: Moved.Seen, elsewhere: Boolean = false) = Moved.numberReused(old, now) { elsewhere }
        assertFalse("retagged", reused(seen("local:1", "/Music/a.mp3", 9)))
        assertFalse("renamed", reused(seen("local:1", "/Music/b.mp3", 5)))
        assertFalse("renamed and retagged", reused(seen("local:1", "/Music/b.mp3", 9)))
        assertTrue("another song", reused(seen("local:1", "/Music/b.mp3", 9, 90)))
        assertTrue("its own file is still there, under another number", reused(seen("local:1", "/Music/b.mp3", 9), elsewhere = true))
    }

    // ── Lists ───────────────────────────────────────────────────────────────────────────────

    @Test fun aPageInterruptedIsAskedAgain() = runBlocking {
        var broken = true
        val rows = LongArray(500) { it.toLong() }
        val list = PagedTracks(rows, { ids -> if (broken) throw java.util.concurrent.CancellationException() else ids.associateWith { Track("$it", Source.LOCAL, "", "t$it") } })
        runCatching { list.ensure(0) }
        assertNull(list[0])
        broken = false
        list.ensure(0)
        assertNotNull(list[0])
    }

    @Test fun randomPickIsTheSameWithoutSortingEverything() {
        val ids = List(3000) { "local:$it" }
        for (seed in listOf(0, 1, -5, 123456)) for (n in listOf(0, 1, 18, 3000, 5000)) {
            assertEquals(ids.sortedBy { randomRank(seed, it) }.take(n), Library.randomPick(ids, seed, n) { it })
        }
    }

    /** "Too many questions" passed for "no such album", which was then remembered for ever. */
    @Test fun aServiceThatIsBusyFoundNothingYet() {
        assertTrue(OnlineCovers.overQuota("""{"error":{"type":"Exception","message":"Quota limit exceeded","code":4}}"""))
        assertTrue(OnlineCovers.overQuota("""{"error":{"type":"Exception","message":"Service busy","code":700}}"""))
        assertFalse(OnlineCovers.overQuota("""{"error":{"type":"DataException","message":"no data","code":800}}"""))
        assertFalse(OnlineCovers.overQuota("""{"data":[{"title":"\"error\""}],"total":1}"""))
        assertFalse(OnlineCovers.overQuota("<html>\"error\"</html>"))
    }

    /** Android Auto and other apps name the page they want: numbers that overflow gave a negative place. */
    @Test fun anyPageOfAListIsAPartOfIt() {
        assertEquals(0..9, LibraryCallback.pageOf(25, 0, 10))
        assertEquals(20..24, LibraryCallback.pageOf(25, 2, 10))
        assertTrue(LibraryCallback.pageOf(25, 3, 10).isEmpty())
        assertTrue(LibraryCallback.pageOf(0, 0, 10).isEmpty())
        assertEquals(0..24, LibraryCallback.pageOf(25, 0, Int.MAX_VALUE))
        assertTrue(LibraryCallback.pageOf(25, 70_000, 70_000).isEmpty())
        assertTrue(LibraryCallback.pageOf(25, Int.MAX_VALUE, Int.MAX_VALUE).isEmpty())
        assertTrue(LibraryCallback.pageOf(25, -1, 10).all { it in 0..24 })
    }

    // ── YouTube Music ───────────────────────────────────────────────────────────────────────

    @Test fun theVersionOfTheSiteIsReadFromItsServiceWorkerData() {
        assertEquals("1.20261213.16.00", InnerTube.versionIn(""")]}'
            [["yt.sw.adr",null,[[["fr","FR",null,null,null,"Mozilla/5.0,gzip(gfe)","WEB_REMIX","1.20261213.16.00",null,"","20261213.16.00_RC00"]]]]]"""))
        assertNull(InnerTube.versionIn("<html>Before you continue to YouTube</html>"))
    }

    @Test fun anArtistNamedWithSignsIsNotTheFirstOneFound() {
        fun a(name: String) = YtArtistItem("UC$name", name, null, null)
        assertNull("nothing in common", InnerTube.sameArtist("Björk", listOf(a("!!!"), a("Moby"))))
        assertNull(InnerTube.sameArtist("???", listOf(a("Moby"), a("Air"))))
        assertEquals("!!!", InnerTube.sameArtist("!!!", listOf(a("Moby"), a("!!!")))?.name)
        assertEquals("BJORK", InnerTube.sameArtist("Björk", listOf(a("Björk Tribute"), a("BJORK")))?.name)
        assertEquals("The Beatles", InnerTube.sameArtist("Beatles", listOf(a("!!!"), a("The Beatles")))?.name)
    }

    private val offline = YouTubeException("network", java.net.UnknownHostException("music.youtube.com"))
    private fun answered(code: Int) = YouTubeException("HTTP $code", HttpException(code, "https://music.youtube.com/x"))

    @Test fun whatMayPassAndWhatMayNot() {
        assertTrue(offline.passing)
        assertTrue(answered(429).passing)
        assertTrue(answered(503).passing)
        assertFalse(answered(404).passing)
        assertFalse(YouTubeException("not-found").passing)
        assertFalse(YouTubeException("unreadable", IllegalArgumentException()).passing)
    }

    /** The network lost in the middle of a Spotify playlist: its last songs were "not on YouTube Music", for good. */
    @Test fun aSongIsNotMissingBecauseTheNetworkIs() = runBlocking {
        var asked = 0
        assertEquals("song", LinkImports.askAgain(listOf(0, 0, 0)) { if (++asked < 3) throw offline else "song" })
        assertEquals(3, asked)
        val e = runCatching { LinkImports.askAgain<String>(listOf(0, 0)) { asked++; throw offline } }.exceptionOrNull()
        assertSame("still no network: not an answer", offline, e)
        assertEquals("once, then after each wait", 6, asked)
        assertNull("nothing like it", LinkImports.askAgain<String>(listOf(60_000)) { null })
        assertNull("refused: the others go on", LinkImports.askAgain<String>(listOf(60_000)) { throw answered(400) })
        assertNull(LinkImports.askAgain<String>(listOf(60_000)) { throw IllegalStateException() })
    }

    /** A page that did not come ended the list for good. */
    @Test fun aFailedNextPageCanBeAskedAgain() {
        fun song(id: String) = YtItem.Song(Track.youtube(id, id, null))
        val first = YtSearch.Results("q", YtSearchType.SONG, listOf(song("a")), "more")
        val failed = first.asking().failing()
        assertTrue(failed.moreFailed)
        assertFalse(failed.loadingMore)
        assertEquals("more", failed.continuation)
        val after = failed.asking().plus(YtSearchPage(YtSearchType.SONG, listOf(song("a"), song("b")), null))
        assertFalse(after.moreFailed || after.loadingMore)
        assertEquals(listOf("a", "b"), after.items.map { (it as YtItem.Song).track.videoId })
        assertNull(after.continuation)
    }

    /** YouTube gives some visitors only the first minute of songs: the address comes from its answer, without the library. */
    @Test fun theSoundOfAVideoIsReadFromYouTubesAnswer() {
        fun file(url: String, type: String, bitrate: Int, more: String = "") = """{"url":"https://x/v?$url","mimeType":"$type","averageBitrate":$bitrate$more}"""
        fun answer(status: String, vararg files: String) = """{"playabilityStatus":{"status":"$status"},"streamingData":{"adaptiveFormats":[${files.joinToString(",")}]}}"""
        val opus = "audio/webm; codecs=\\\"opus\\\""
        val aac = "audio/mp4; codecs=\\\"mp4a.40.2\\\""
        val sounds = YouTubeStreams.soundsIn(
            answer(
                "OK", file("i=1", "video/mp4", 9_000_000), file("i=2", aac, 129_000), file("i=3", opus, 63_000), file("i=4", opus, 123_000),
                file("i=5", opus, 124_000, ""","isDrc":true"""), file("i=6&xtags=acont%3Ddubbed%3Alang%3Dfr", opus, 130_000),
                file("i=7&xtags=acont%3Doriginal%3Alang%3Den", opus, 110_000), """{"itag":18,"mimeType":"$aac"}""",
            ),
            "abc",
        )!!
        assertEquals(listOf(2, 3, 4, 6, 7), sounds.map { it.url.substringAfter("i=").first().digitToInt() })
        assertEquals("https://x/v?i=4&cpn=abc", YouTubeStreams.pick(sounds, preferOpus = true)?.url)
        assertEquals("https://x/v?i=2&cpn=abc", YouTubeStreams.pick(sounds, preferOpus = false)?.url)
        assertEquals("only a dubbed one", sounds[3], YouTubeStreams.pick(listOf(sounds[3]), preferOpus = false))
        assertNull(YouTubeStreams.pick(emptyList(), preferOpus = true))
        assertNull("the library is asked", YouTubeStreams.soundsIn(answer("LOGIN_REQUIRED", file("i=1", opus, 1)), "abc"))
        assertNull(YouTubeStreams.soundsIn(answer("OK", file("i=1", "video/mp4", 1)), "abc"))
        assertNull(YouTubeStreams.soundsIn("<html>Before you continue", "abc"))
    }

    /** A refused password or a deleted file of a WebDAV server was "cannot be played". */
    @Test fun whatTheServerAnsweredIsTold() {
        val bad = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        assertEquals(SkipReason.AUTH, SkipReason.of(bad, Source.NETWORK, 401))
        assertEquals(SkipReason.MISSING, SkipReason.of(bad, Source.NETWORK, 404))
        assertEquals(SkipReason.UNAVAILABLE, SkipReason.of(bad, Source.YOUTUBE, 403))
        assertEquals(SkipReason.OTHER, SkipReason.of(bad, Source.RADIO, 403))
        assertEquals(SkipReason.NETWORK, SkipReason.of(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, Source.NETWORK))
    }

    /** A removed video was taken for a lost connection: the player waited for a network it had. */
    @Test fun aRemovedVideoIsNotALostConnection() {
        fun wrapped(e: Exception) = java.io.IOException(YouTubeException(e.message!!, e))
        assertTrue(YouTubeStreams.isGone(wrapped(PrivateContentException("This video is private"))))
        for (said in listOf("Video unavailable", "Got error ERROR: \"This video is unavailable\"", "Got error LOGIN_REQUIRED: \"Sign in to confirm your age\"")) {
            assertTrue(said, YouTubeStreams.isGone(wrapped(ContentNotAvailableException(said))))
        }
        assertTrue("a live broadcast", YouTubeStreams.isGone(java.io.IOException(YouTubeException("no-audio"))))
        for (said in listOf("This content isn't available, try again later.", "Got error UNPLAYABLE: \"The page needs to be reloaded.\"")) {
            assertFalse(said, YouTubeStreams.isGone(wrapped(ContentNotAvailableException(said))))
        }
        assertFalse(YouTubeStreams.isGone(wrapped(SignInConfirmNotBotException("Sign in to confirm that you're not a bot"))))
        assertFalse(YouTubeStreams.isGone(wrapped(java.net.UnknownHostException("www.youtube.com"))))
    }

    // ── Lyrics ──────────────────────────────────────────────────────────────────────────────

    /** "(Clip)" or "Ft. Worth Blues" were cleaned to nothing, and nothing was searched. */
    @Test fun aTitleIsNeverCleanedToNothing() {
        fun cleaned(title: String) = lyrics.clean(Track("x", Source.LOCAL, "", title, artist = "Steve Earle")).first
        assertEquals("(Clip)", cleaned("(Clip)"))
        assertEquals("Ft. Worth Blues", cleaned("Ft. Worth Blues"))
        assertEquals("Galway Girl", cleaned("Galway Girl (Official Video)"))
        assertEquals("Galway Girl", cleaned("Galway Girl (feat. Sharon Shannon)"))
    }

    private val lyrics = Lyrics(object : LyricsDao {
        override suspend fun get(key: String) = null
        override suspend fun put(e: LyricsCacheEntity) {}
    })

    /** A server that does not say how long the file is, and a file of more than 2 GB. */
    @Test fun lyricsOfAFileOfAnyLength() {
        val text = "UNSYNCEDLYRICS=La la la".toByteArray()
        fun le(n: Int) = byteArrayOf(n.toByte(), (n shr 8).toByte(), 0, 0)
        val comments = le(0) + le(1) + le(text.size) + text
        val flac = "fLaC".toByteArray() + byteArrayOf(0x84.toByte(), 0, 0, comments.size.toByte()) + comments
        for (size in listOf(flac.size.toLong(), 3L shl 30, Long.MAX_VALUE)) {
            val found = EmbeddedLyrics.Parser.find(object : EmbeddedLyrics.Parser.Bytes {
                override val length = size
                override fun read(pos: Long, len: Int): ByteArray {
                    val n = within(pos, len)
                    return if (pos >= flac.size) ByteArray(0) else flac.copyOfRange(pos.toInt(), minOf(flac.size, pos.toInt() + n))
                }
            })
            assertEquals("La la la", found)
        }
    }

    // ── Files of others ─────────────────────────────────────────────────────────────────────

    private val nothingHere = object : PlaylistExchange.Resolver {
        override val library = listOf(Track("local:1", Source.LOCAL, "", "???", durationMs = 1000))
        override fun fromUnc(host: String, share: String, rest: String, hint: Track): Track? = null
    }

    @Test fun aPlaylistFileCannotSayJustAnything() {
        fun yt(id: String, more: String = "") = """{"source":"youtube","title":"$id","videoId":"$id"$more}"""
        val p = PlaylistExchange.parse(
            "p.json",
            """{"format":"chud-music-playlists","version":1,"playlists":[{"name":"P","tracks":[
               ${yt("dQw4w9WgXcQ", ""","durationSec":212,"coverUrl":"https://i.ytimg.com/a.jpg"""")},
               ${yt("aaaaaaaaaaa", ""","durationSec":1e300,"coverUrl":"file:///data/x.jpg"""")},
               ${yt("a&list=b")},
               {"source":"local","title":"???","path":"C:/x.mp3","durationSec":1}]}]}""",
            nothingHere,
        ).single()
        assertEquals(listOf("dQw4w9WgXcQ", "aaaaaaaaaaa", null), p.tracks.map { it.videoId })
        assertEquals(212_000L, p.tracks[0].durationMs)
        assertEquals("https://i.ytimg.com/a.jpg", p.tracks[0].coverUri)
        assertNull("not a duration", p.tracks[1].durationMs)
        assertNull("not a picture of the web", p.tracks[1].coverUri)
        assertFalse("not the first file with a title of signs", p.tracks[2].available)
        assertEquals(2, p.found)
        assertEquals(2, p.missing)
    }

    // ── Sound ───────────────────────────────────────────────────────────────────────────────

    /** The line of the crossfade gives back every frame, in order, whatever its size and that of the pieces. */
    @Test fun theCrossfadeLineKeepsTheOrder() {
        val mixer = CrossfadeMixer()
        val got = ArrayList<Short>()
        var next = 0
        fun out(frames: Int, write: (ShortBuffer) -> Unit) {
            val b = ShortBuffer.allocate(frames * 2)
            write(b)
            assertEquals("exactly what was announced", 0, b.remaining())
            b.array().forEach { got += it }
        }
        for ((target, piece) in listOf(1000 to 300, 1000 to 7, 20_000 to 4096, 50 to 9000, 0 to 512, 3000 to 1)) {
            mixer.target = target
            repeat(12) {
                val input = FloatArray(piece * 2) { i -> ((next + i / 2) % 30_000).toFloat() }
                next += piece
                out(mixer.outOf(piece)) { mixer.push(input, piece, it) }
            }
        }
        out(mixer.heldFrames) { mixer.take(mixer.heldFrames, it) }
        assertEquals(next * 2, got.size)
        for (i in got.indices) assertEquals((i / 2 % 30_000).toShort(), got[i])
    }
}
