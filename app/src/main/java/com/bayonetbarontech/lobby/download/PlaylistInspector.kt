package com.bayonetbarontech.lobby.download

import com.bayonetbarontech.lobby.model.DownloadFailureKind
import java.net.URI

sealed interface EncryptionStatus {
    data object Clear : EncryptionStatus
    data class Aes128(val keyUrls: List<String>) : EncryptionStatus
    data class Rejected(val kind: DownloadFailureKind, val message: String) : EncryptionStatus
}

/** One video rendition to choose from: height (null when the playlist doesn't say) and peak bitrate. */
data class VideoOption(val height: Int?, val bandwidth: Long)

object PlaylistInspector {
    fun isMultivariant(body: String): Boolean = body.contains("#EXT-X-STREAM-INF")

    /** A media playlist without #EXT-X-ENDLIST is live (or still growing) and can't be saved whole. */
    fun hasEndList(body: String): Boolean = body.lineSequence().any { it.trim().startsWith("#EXT-X-ENDLIST") }

    /**
     * Checks every #EXT-X-KEY / #EXT-X-SESSION-KEY line.
     * METHOD=NONE is clear. A KEYFORMAT other than "identity", METHOD=SAMPLE-AES-CTR or an skd:// URI is DRM.
     * Identity SAMPLE-AES can't be played by Media3 without a DRM session, so it is refused as unsupported.
     * Identity AES-128 is fine once its key can be fetched (see the caller).
     */
    fun encryptionStatus(body: String, playlistUrl: String): EncryptionStatus {
        val keys = mutableListOf<String>()
        for (raw in body.lineSequence()) {
            val line = raw.trim()
            if (!line.startsWith("#EXT-X-KEY:") && !line.startsWith("#EXT-X-SESSION-KEY:")) continue
            val method = plainAttribute(line, "METHOD")?.uppercase() ?: continue
            if (method == "NONE") continue
            val keyFormat = quotedAttribute(line, "KEYFORMAT")?.lowercase() ?: "identity"
            val uri = quotedAttribute(line, "URI")
            if (uri != null && uri.lowercase().startsWith("skd://") || keyFormat.contains("streamingkeydelivery")) {
                return EncryptionStatus.Rejected(DownloadFailureKind.DRM_PROTECTED, "This stream is FairPlay DRM-protected and cannot be downloaded.")
            }
            if (keyFormat != "identity") {
                val name = when {
                    keyFormat.contains("edef8ba9") || keyFormat.contains("widevine") -> "Widevine "
                    keyFormat.contains("9a04f079") || keyFormat.contains("playready") -> "PlayReady "
                    else -> ""
                }
                return EncryptionStatus.Rejected(DownloadFailureKind.DRM_PROTECTED, "This stream is ${name}DRM-protected and cannot be downloaded.")
            }
            if (method == "SAMPLE-AES-CTR") {
                return EncryptionStatus.Rejected(DownloadFailureKind.DRM_PROTECTED, "This stream is DRM-protected and cannot be downloaded.")
            }
            if (method == "SAMPLE-AES") {
                return EncryptionStatus.Rejected(
                    DownloadFailureKind.UNSUPPORTED_FORMAT,
                    "This stream uses SAMPLE-AES encryption, which Lobby can't play offline."
                )
            }
            if (method != "AES-128") {
                return EncryptionStatus.Rejected(DownloadFailureKind.UNSUPPORTED_FORMAT, "This stream uses an unknown encryption method ($method).")
            }
            // Keys that use EXT-X-DEFINE variables are resolved by the player; they can't be pre-checked here.
            if (uri == null || uri.contains("{$")) continue
            keys += resolveUrl(playlistUrl, uri)
        }
        return if (keys.isEmpty()) EncryptionStatus.Clear else EncryptionStatus.Aes128(keys.distinct())
    }

    /** An AES-128 key is 16 bytes (32 when served as hex). Anything else is an error page or a block. */
    fun isValidKeyLength(length: Int): Boolean = length == 16 || length == 32

    /**
     * Picks the rendition for a quality setting: under the height cap (renditions with no height count as
     * eligible), preferring those under the bitrate cap, then the highest bitrate. If nothing is under the
     * height cap, the smallest rendition. Returns an index into [options], or null when it is empty.
     */
    fun chooseVideo(options: List<VideoOption>, maxHeight: Int?, maxBandwidth: Long?): Int? {
        if (options.isEmpty()) return null
        val indexed = options.withIndex().toList()
        val eligible = if (maxHeight == null) {
            indexed
        } else {
            indexed.filter { option -> option.value.height.let { it == null || it <= maxHeight } }
                .ifEmpty { listOf(indexed.minBy { it.value.height ?: Int.MAX_VALUE }) }
        }
        val withinBitrate = if (maxBandwidth == null) eligible else eligible.filter { it.value.bandwidth in 1..maxBandwidth }
        return withinBitrate.ifEmpty { eligible }.maxBy { it.value.bandwidth }.index
    }

    fun resolveUrl(base: String, reference: String): String =
        runCatching { URI(base).resolve(reference).toString() }.getOrDefault(reference)

    private fun quotedAttribute(line: String, name: String): String? {
        val match = Regex("(?:^|[:,])$name=\"([^\"]+)\"", RegexOption.IGNORE_CASE).find(line) ?: return null
        return match.groupValues[1]
    }

    private fun plainAttribute(line: String, name: String): String? {
        val match = Regex("(?:^|[:,])$name=([^,\"]+)", RegexOption.IGNORE_CASE).find(line) ?: return null
        return match.groupValues[1].trim()
    }
}
