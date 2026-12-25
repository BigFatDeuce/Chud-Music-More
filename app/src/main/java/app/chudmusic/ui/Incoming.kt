package app.chudmusic.ui

import android.net.Uri
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow

/** What other apps hand to Chud Music (a playlist file, a shared link, "play …" said to the Assistant), kept until the UI reads it. */
object Incoming {
    sealed interface Item {
        data class PlaylistFile(val uri: Uri) : Item
        data class SharedText(val text: String) : Item
        /** Blank: "play some music", without a name. */
        data class PlaySearch(val query: String) : Item
    }

    private val channel = Channel<Item>(Channel.BUFFERED)
    val items = channel.receiveAsFlow()
    fun send(item: Item) { channel.trySend(item) }
}
