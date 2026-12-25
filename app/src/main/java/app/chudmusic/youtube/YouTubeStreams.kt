package app.chudmusic.youtube

import app.chudmusic.net.Http
import app.chudmusic.net.HttpException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.services.youtube.InnertubeClientRequestInfo
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * The audio of a YouTube video, through NewPipeExtractor (GPL-3.0): the same extraction as
 * NewPipe and Spotube. Streams are only read while playing, never saved. Their URLs expire after
 * a few hours, so they are resolved at play time and cached briefly.
 */
object YouTubeStreams {
    data class Resolved(val url: String, val expiresAt: Long, val opusFirst: Boolean, val visitor: String?)

    /** One of the sound files of a video. [original]: not a dubbed version. */
    internal data class Sound(val url: String, val opus: Boolean, val bitrate: Int, val original: Boolean)

    private val cache = ConcurrentHashMap<String, Resolved>()
    @Volatile private var ready = false

    /**
     * The name YouTube gives whoever asks without an account. It lets some of these visitors (one in
     * three at the end of 2026) hear only the first minute of most songs, then answers 403. The one that
     * gets whole songs is kept, another one replaces the others ([refused]). Only in memory: a new one
     * at each start of the app, so nothing is followed from one day to the next.
     */
    @Volatile private var visitor: String? = null

    fun init(
        lang: String = Locale.getDefault().language.ifBlank { "fr" },
        country: String = Locale.getDefault().country.takeIf { it.length == 2 } ?: "FR",
    ) {
        if (ready) return
        synchronized(this) {
            if (ready) return
            NewPipe.init(NewPipeDownloader, Localization(lang, country), ContentCountry(country))
            ready = true
        }
    }

    /** What the addresses expect of the player that reads them. */
    val userAgent: String get() = YoutubeParsingHelper.getVisionOsUserAgent(NewPipe.getPreferredLocalization())

    /** Blocking (network): call it from a loader or IO thread. [preferOpus]: smaller and better than AAC at the same bitrate. */
    fun resolve(videoId: String, preferOpus: Boolean = true): Resolved {
        init()
        val now = System.currentTimeMillis()
        cache[videoId]?.let { if (it.opusFirst == preferOpus && it.expiresAt > now + 60_000) return it }
        val (who, sounds) = try {
            quick(videoId) ?: (null to inFull(videoId))
        } catch (e: Exception) {
            throw YouTubeException(e.message ?: e.javaClass.simpleName, e)
        }
        val url = pick(sounds, preferOpus)?.url ?: throw YouTubeException(NO_AUDIO)
        val expiresAt = EXPIRE.find(url)?.groupValues?.get(1)?.toLongOrNull()?.times(1000) ?: (now + 3 * 3600_000)
        cache.values.removeIf { it.expiresAt < now }
        return Resolved(url, expiresAt, preferOpus, who).also { cache[videoId] = it }
    }

    /** YouTube refused the address of [videoId] (403): the next one is asked for anew, by another visitor. */
    fun refused(videoId: String) {
        val r = cache.remove(videoId) ?: return
        // Not the one that took its place meanwhile (the next song loads while this one plays).
        if (r.visitor == visitor) visitor = null
    }

    /**
     * The library's own question to YouTube, without the four others it adds for the pictures and the
     * related videos: a song starts almost a second sooner. Null when the answer is not simply the
     * song: the library, which knows every other case, is then asked.
     */
    private fun quick(videoId: String): Pair<String, List<Sound>>? {
        val client = InnertubeClientRequestInfo.ofVisionOsClient()
        val lang = NewPipe.getPreferredLocalization()
        val country = NewPipe.getPreferredContentCountry()
        val who = visitor ?: YoutubeParsingHelper.getVisitorDataFromInnertube(
            client, lang, country, mapOf("User-Agent" to listOf(userAgent), "X-Goog-Api-Format-Version" to listOf("2")), API, null, false,
        ).also { visitor = it }
        val nonce = YoutubeParsingHelper.generateContentPlaybackNonce()
        val question = buildJsonObject {
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", client.clientInfo.clientName)
                    put("clientVersion", client.clientInfo.clientVersion)
                    put("platform", client.deviceInfo.platform)
                    put("deviceMake", client.deviceInfo.deviceMake)
                    put("deviceModel", client.deviceInfo.deviceModel)
                    put("osName", client.deviceInfo.osName)
                    put("osVersion", client.deviceInfo.osVersion)
                    put("hl", lang.localizationCode)
                    put("gl", country.countryCode)
                    put("visitorData", who)
                }
            }
            put("videoId", videoId)
            put("cpn", nonce)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
        }
        val sounds = try {
            soundsIn(Http.postJson("${API}player?prettyPrint=false&\$fields=$FIELDS", question.toString(), mapOf("User-Agent" to userAgent, "X-Goog-Api-Format-Version" to "2")), nonce)
        } catch (_: HttpException) {
            null
        }
        if (sounds != null) return who to sounds
        // Perhaps the visitor is no longer wanted ("confirm that you are not a bot").
        visitor = null
        return null
    }

    /** The sound files in YouTube's [answer], or null if it is anything else than a video that plays. */
    internal fun soundsIn(answer: String, nonce: String): List<Sound>? {
        val video = try { Json.parseToJsonElement(answer) } catch (_: IllegalArgumentException) { return null }
        if (video.path("playabilityStatus", "status").str != "OK") return null
        return video.path("streamingData", "adaptiveFormats").arr.mapNotNull { f ->
            val url = f["url"].str
            val type = f["mimeType"].str.orEmpty()
            // "Drc": the same sound with its loud passages softened.
            if (url == null || !type.startsWith("audio/") || f["isDrc"].str == "true") null
            else Sound("$url&cpn=$nonce", "opus" in type, f["averageBitrate"].str?.toIntOrNull() ?: 0, original = !OTHER_VOICES.containsMatchIn(url))
        }.ifEmpty { null }
    }

    private fun inFull(videoId: String): List<Sound> {
        // Not StreamInfo: it also works out the description, the related videos and every video format.
        val page = ServiceList.YouTube.getStreamExtractor("https://www.youtube.com/watch?v=$videoId")
        page.fetchPage()
        return page.audioStreams.filter { it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && it.isUrl }
            .map { Sound(it.content, it.format == MediaFormat.WEBMA_OPUS, it.averageBitrate, it.audioTrackType?.name.let { t -> t == null || t == "ORIGINAL" }) }
    }

    /** The original voices first (some videos have dubbed tracks), then the format wanted, then the best bitrate. */
    internal fun pick(sounds: List<Sound>, preferOpus: Boolean): Sound? =
        sounds.maxWithOrNull(compareBy<Sound> { it.original }.thenBy { it.opus == preferOpus }.thenBy { it.bitrate })

    /**
     * Whether [error] says that the video itself is closed (removed, private, for adults, blocked in this
     * country, for paying members, a live broadcast without a sound file): asking again changes nothing.
     * "Try again later" and "The page needs to be reloaded" are YouTube tired of the questions: they pass.
     */
    fun isGone(error: Throwable): Boolean = generateSequence(error) { it.cause }.any { e ->
        (e is ContentNotAvailableException && PASSING.none { e.message.orEmpty().contains(it, ignoreCase = true) }) ||
            (e is YouTubeException && e.message == NO_AUDIO)
    }

    private const val API = "https://www.youtube.com/youtubei/v1/"
    private const val FIELDS = "playabilityStatus.status,streamingData.adaptiveFormats(url,mimeType,averageBitrate,isDrc)"
    private const val NO_AUDIO = "no-audio"
    private val PASSING = listOf("later", "reload")
    private val EXPIRE = Regex("""[?&]expire=(\d+)""")
    private val OTHER_VOICES = Regex("""[?&]xtags=[^&]*acont%3D(?!original)""")
}
