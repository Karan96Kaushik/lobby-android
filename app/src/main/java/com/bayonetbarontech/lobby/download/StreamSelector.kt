package com.bayonetbarontech.lobby.download

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.StreamKey
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.dash.manifest.DashManifest
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import com.bayonetbarontech.lobby.model.DownloadQuality

/**
 * Chooses which renditions to save, as Media3 stream keys: one video quality plus the default audio.
 * Alternative audio languages and subtitles are skipped to save space.
 */
@OptIn(UnstableApi::class)
object StreamSelector {
    data class HlsSelection(val streamKeys: List<StreamKey>, val mediaPlaylistUrls: List<String>)

    sealed interface DashSelection {
        data class Ok(val streamKeys: List<StreamKey>) : DashSelection
        data object Drm : DashSelection
        data object Empty : DashSelection
    }

    fun hls(master: HlsMultivariantPlaylist, quality: DownloadQuality): HlsSelection? {
        val variants = master.variants
        if (variants.isEmpty()) return null
        val withVideo = variants.indices.filter { !isAudioOnly(variants[it].format) }
        val pool = withVideo.ifEmpty { variants.indices.toList() }
        val picked = PlaylistInspector.chooseVideo(
            pool.map { VideoOption(height(variants[it].format), bandwidth(variants[it].format)) },
            quality.maxHeight,
            quality.maxBandwidth
        ) ?: return null
        val variantIndex = pool[picked]
        val variant = variants[variantIndex]
        val keys = mutableListOf(StreamKey(HlsMultivariantPlaylist.GROUP_INDEX_VARIANT, variantIndex))
        val urls = mutableListOf(variant.url.toString())
        // Separate audio (EXT-X-MEDIA TYPE=AUDIO with a URI): without it the saved video would be silent.
        val groupId = variant.audioGroupId
        if (groupId != null) {
            val audios = master.audios.withIndex().filter { it.value.groupId == groupId && it.value.url != null }
            val audio = audios.firstOrNull { it.value.format.selectionFlags and C.SELECTION_FLAG_DEFAULT != 0 }
                ?: audios.firstOrNull { it.value.format.selectionFlags and C.SELECTION_FLAG_AUTOSELECT != 0 }
                ?: audios.firstOrNull()
            if (audio != null) {
                keys += StreamKey(HlsMultivariantPlaylist.GROUP_INDEX_AUDIO, audio.index)
                urls += audio.value.url.toString()
            }
        }
        return HlsSelection(keys, urls)
    }

    fun dash(manifest: DashManifest, quality: DownloadQuality): DashSelection {
        val keys = mutableListOf<StreamKey>()
        for (periodIndex in 0 until manifest.periodCount) {
            val sets = manifest.getPeriod(periodIndex).adaptationSets
            // ContentProtection (Widevine, PlayReady, ClearKey…) ends up as drmInitData on the formats.
            if (sets.any { set -> set.representations.any { it.format.drmInitData != null } }) return DashSelection.Drm
            val videos = sets.withIndex()
                .filter { it.value.type == C.TRACK_TYPE_VIDEO }
                .flatMap { set -> set.value.representations.withIndex().map { rep -> Triple(set.index, rep.index, rep.value.format) } }
            PlaylistInspector.chooseVideo(
                videos.map { VideoOption(height(it.third), bandwidth(it.third)) },
                quality.maxHeight,
                quality.maxBandwidth
            )?.let { picked ->
                val (set, rep, _) = videos[picked]
                keys += StreamKey(periodIndex, set, rep)
            }
            val audioSets = sets.withIndex().filter { it.value.type == C.TRACK_TYPE_AUDIO && it.value.representations.isNotEmpty() }
            val audioSet = audioSets.firstOrNull { set ->
                set.value.representations.any {
                    it.format.roleFlags and C.ROLE_FLAG_MAIN != 0 || it.format.selectionFlags and C.SELECTION_FLAG_DEFAULT != 0
                }
            } ?: audioSets.firstOrNull()
            if (audioSet != null) {
                val rep = audioSet.value.representations.withIndex().maxBy { it.value.format.bitrate }
                keys += StreamKey(periodIndex, audioSet.index, rep.index)
            }
        }
        return if (keys.isEmpty()) DashSelection.Empty else DashSelection.Ok(keys)
    }

    fun encode(keys: List<StreamKey>): List<String> = keys.map { "${it.periodIndex}.${it.groupIndex}.${it.streamIndex}" }

    fun decode(keys: List<String>): List<StreamKey> = keys.mapNotNull { raw ->
        val parts = raw.split('.').mapNotNull { it.toIntOrNull() }
        if (parts.size == 3) StreamKey(parts[0], parts[1], parts[2]) else null
    }

    private fun height(format: Format): Int? = format.height.takeIf { it > 0 }

    private fun bandwidth(format: Format): Long = listOf(format.peakBitrate, format.bitrate, format.averageBitrate)
        .firstOrNull { it > 0 }?.toLong() ?: 0L

    private fun isAudioOnly(format: Format): Boolean {
        if (format.height > 0 || format.width > 0) return false
        val codecs = format.codecs ?: return false
        return Util.getCodecsOfType(codecs, C.TRACK_TYPE_VIDEO) == null
    }
}
