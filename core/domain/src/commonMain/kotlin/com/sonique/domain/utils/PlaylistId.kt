package com.sonique.domain.utils

/**
 * Prefixes of YouTube Music playlist ids that are endless radios rather than finite playlists:
 * - `RDAMVM`: radio seeded from a video
 * - `RDEM`: radio seeded from an endpoint
 * - `RDAT`: artist radio
 * - `RDTM`: personalized mixes such as Replay Mix, Supermix and Discover Mix
 */
private val RADIO_PLAYLIST_ID_PREFIXES = listOf("RDAMVM", "RDEM", "RDAT", "RDTM")

private val RADIO_MIX_ID_PREFIXES = listOf("RDAT", "RDTM")

/**
 * Whether this playlist id belongs to a radio that continuously generates continuations.
 */
fun String.isRadioPlaylistId(): Boolean = RADIO_PLAYLIST_ID_PREFIXES.any { startsWith(it) }

/**
 * Whether this id is an auto-generated queue (any radio or mix).
 */
fun String.isRadioQueueId(): Boolean = removePrefix("VL").startsWith("RD")

/**
 * Whether a queue playing from this id never reaches an end (any radio/mix except finite `RDCLAK` playlists).
 */
fun String.isEndlessQueueId(): Boolean = isRadioQueueId() && !removePrefix("VL").startsWith("RDCLAK")

fun String.isRadioMix(): Boolean = RADIO_MIX_ID_PREFIXES.any { startsWith(it) }

const val REPLAY_MIX_PLAYLIST_ID = "RDSONIQUEREPLAY"
