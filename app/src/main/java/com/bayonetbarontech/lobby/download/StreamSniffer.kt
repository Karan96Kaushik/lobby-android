package com.bayonetbarontech.lobby.download

/** What the first bytes of a response actually are, whatever its URL or Content-Type claims. */
enum class SniffedKind(val isFile: Boolean) {
    HLS(false),
    DASH(false),
    MP4(true),
    MOV(true),
    M4A(true),
    WEBM(true),
    FLV(true),
    MPEG_TS(true),
    HTML(false),
    UNKNOWN(false)
}

object StreamSniffer {
    /** Bytes to read before deciding; enough for every signature below. */
    const val SNIFF_BYTES = 1024

    fun detect(head: ByteArray): SniffedKind {
        if (head.isEmpty()) return SniffedKind.UNKNOWN
        if (textStart(head).startsWith("#EXTM3U")) return SniffedKind.HLS
        if (head.size >= 12 && ascii(head, 4, 4) == "ftyp") {
            return when (ascii(head, 8, 4)) {
                "qt  " -> SniffedKind.MOV
                "M4A " -> SniffedKind.M4A
                else -> SniffedKind.MP4
            }
        }
        if (head.size >= 8 && ascii(head, 4, 4) in setOf("moov", "mdat", "wide")) return SniffedKind.MOV
        if (head.size >= 4 &&
            head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() &&
            head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte()
        ) return SniffedKind.WEBM
        if (head.size >= 3 && ascii(head, 0, 3) == "FLV") return SniffedKind.FLV
        if (head.size > 188 && head[0] == 0x47.toByte() && head[188] == 0x47.toByte()) return SniffedKind.MPEG_TS
        val text = String(head, Charsets.ISO_8859_1).lowercase()
        if (text.contains("<mpd")) return SniffedKind.DASH
        val start = textStart(head).lowercase()
        if (start.startsWith("<") || text.contains("<html") || text.contains("<!doctype")) return SniffedKind.HTML
        return SniffedKind.UNKNOWN
    }

    /** The text after any UTF-8 BOM and leading whitespace. */
    private fun textStart(head: ByteArray): String {
        var offset = 0
        if (head.size >= 3 && head[0] == 0xEF.toByte() && head[1] == 0xBB.toByte() && head[2] == 0xBF.toByte()) offset = 3
        while (offset < head.size && head[offset].toInt().toChar().isWhitespace()) offset++
        return String(head, offset, minOf(64, head.size - offset), Charsets.ISO_8859_1)
    }

    private fun ascii(bytes: ByteArray, offset: Int, length: Int): String =
        String(bytes, offset, length, Charsets.ISO_8859_1)
}
