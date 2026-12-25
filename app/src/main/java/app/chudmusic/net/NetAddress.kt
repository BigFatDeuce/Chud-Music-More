package app.chudmusic.net

import app.chudmusic.data.NetKind
import app.chudmusic.youtube.WebUrl

/**
 * A full address of a network place, as pasted in its form: `\\nas\Musique\Rock`, `smb://me@nas/Musique`,
 * `https://cloud.example.com/remote.php/dav`. A password in it is left out: it is asked apart, and hidden.
 */
data class NetAddress(
    val kind: NetKind,
    val host: String,
    val port: Int? = null,
    val share: String = "",
    val root: String = "",
    val user: String? = null,
    val https: Boolean = true,
) {
    companion object {
        private val WITH_SCHEME = Regex("""(smb|https?|davs?)://([^/?#\\]*)(.*)""", RegexOption.IGNORE_CASE)

        /**
         * null when [text] is not such an address, or has no server name yet. Not java.net.URI, which
         * refuses what people really paste: a space, an accent, a server called `nas_salon`.
         */
        fun parse(text: String): NetAddress? {
            val t = text.trim()
            if (t.startsWith("\\\\") || t.startsWith("//")) return smb(t.split('\\', '/').filter { it.isNotEmpty() }, null, null)
            val (scheme, authority, rest) = WITH_SCHEME.matchEntire(t)?.destructured ?: return null
            val server = authority.substringAfterLast('@')
            // The colons of an IPv6 address are inside brackets.
            val host = if (server.startsWith("[")) server.substringBefore(']') + "]" else server.substringBefore(':')
            val port = server.removePrefix(host).removePrefix(":")
            if (host.isEmpty() || !WebUrl.portOk(port)) return null
            val user = decode(authority.substringBeforeLast('@', "").substringBefore(':')).ifEmpty { null }
            val number = port.toIntOrNull()?.takeIf { it > 0 }
            if (scheme.equals("smb", true)) return smb(listOf(host) + rest.split('\\', '/').filter { it.isNotEmpty() }.map(::decode), number, user)
            val path = decode(rest.substringBefore('?').substringBefore('#')).trim('/')
            return NetAddress(NetKind.WEBDAV, host, number, path, user = user, https = scheme.lowercase() in setOf("https", "davs"))
        }

        private fun decode(s: String) = WebUrl.percentDecode(s, plus = false)

        private fun smb(parts: List<String>, port: Int?, user: String?): NetAddress? =
            if (parts.isEmpty()) null else NetAddress(NetKind.SMB, parts[0], port, parts.getOrElse(1) { "" }, parts.drop(2).joinToString("/"), user)
    }
}
