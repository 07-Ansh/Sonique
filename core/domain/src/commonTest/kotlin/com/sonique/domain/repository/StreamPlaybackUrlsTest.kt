package com.sonique.domain.repository

import kotlin.test.Test
import kotlin.test.assertEquals

class StreamPlaybackUrlsTest {
    @Test
    fun appendsCpnWithQuestionMarkWhenUrlHasNoQuery() {
        val url = "https://rr1---sn.googlevideo.com/videoplayback"
        assertEquals(
            "$url?cpn=abc123",
            buildPlaybackUrl(url, "abc123", isManifest = false),
        )
    }

    @Test
    fun appendsCpnWithAmpersandWhenUrlAlreadyHasQueryParams() {
        val url = "https://rr1---sn.googlevideo.com/videoplayback?itag=251&clen=3347570"
        assertEquals(
            "$url&cpn=abc123",
            buildPlaybackUrl(url, "abc123", isManifest = false),
        )
    }

    @Test
    fun doesNotDuplicateCpnOrModifyManifestUrls() {
        val withCpn = "https://rr1---sn.googlevideo.com/videoplayback?itag=251&cpn=existing"
        assertEquals(withCpn, buildPlaybackUrl(withCpn, "newcpn", isManifest = false))

        val manifest = "https://manifest.googlevideo.com/api/manifest/hls_variant/playlist.m3u8?itag=96"
        assertEquals(manifest, buildPlaybackUrl(manifest, "abc123"))
        assertEquals(withCpn, buildPlaybackUrl(withCpn, null, isManifest = false))
    }
}
