package dev.welles.moviestick.data.session

/** The server address as entered in the settings (spec 6.5). */
object ServerAddress {
    /** The address without trailing slash, or null if it is not an http(s) address with a host. */
    fun normalize(input: String): String? {
        val clean = input.trim().trimEnd('/')
        val uri = try {
            java.net.URI(clean)
        } catch (e: java.net.URISyntaxException) {
            return null
        }
        if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank()) return null
        return clean
    }
}
