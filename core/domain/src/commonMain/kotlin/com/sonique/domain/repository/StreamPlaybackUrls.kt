package com.sonique.domain.repository

private val CPN_QUERY_PARAM = Regex("[?&]cpn=")

fun isManifestStreamUrl(url: String): Boolean =
    url.contains(".m3u8") || url.contains(".mpd") || url.contains("manifest")

fun buildPlaybackUrl(
    url: String,
    cpn: String?,
    isManifest: Boolean = isManifestStreamUrl(url),
): String {
    if (isManifest || cpn.isNullOrBlank() || CPN_QUERY_PARAM.containsMatchIn(url)) {
        return url
    }
    val separator = if ('?' in url) '&' else '?'
    return "$url${separator}cpn=$cpn"
}
