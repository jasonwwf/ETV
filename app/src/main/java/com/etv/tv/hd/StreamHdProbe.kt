package com.etv.tv.hd

import com.etv.tv.requests.HttpClient
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * 轻量直播流可用性与真实分辨率探测器（纯字节流解析，不占用硬解码器/不创建 ExoPlayer）。
 *
 * 探测方式：
 * 1. HLS Master Playlist：读取 #EXT-X-STREAM-INF 的 RESOLUTION 并校验子流首片可拉取；
 * 2. HLS Media Playlist：下载首个分片前 256KB 解析 MPEG-TS 中的 H.264 / H.265 SPS；
 * 3. 直连 TS / FLV 流：读取前 256KB 解析 H.264 / H.265 SPS。
 */
object StreamHdProbe {

    private const val STREAM_READ_LIMIT = 256 * 1024
    private const val VERIFY_READ_LIMIT = 48 * 1024
    private const val MIN_WIDTH_1080P = 1920
    private const val MIN_HEIGHT_1080P = 1080
    private const val USER_AGENT = "okhttp/4.12.0"

    private val BLOCKED_FAKE_HOSTS = listOf(
        "kwimgs.com/",
        "vd2.bdstatic.com/",
        "epg.pw/stream/",
        "iptv.catvod.com/",
        "live.ottiptv.cc/",
        "live.metshop.top/",
        "goodiptv.club/",
    )

    data class ProbeResult(
        val url: String,
        val ok: Boolean,
        val width: Int = 0,
        val height: Int = 0,
        val latencyMs: Long = 0L,
        val isHls: Boolean = false,
        val mediaPlaylistUrl: String = "",
        val mediaSeq: Long = -1L,
        val segFingerprint: String = "",
    ) {
        val isTrue4k: Boolean
            get() = ok && (height >= 2160 || width >= 3840)

        val isHd1080p: Boolean
            get() = ok && (height >= MIN_HEIGHT_1080P || width >= MIN_WIDTH_1080P)
    }

    private val probeClient: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            maxRequests = 4
            maxRequestsPerHost = 2
        }
        HttpClient.getClientWithProxy().newBuilder()
            .dispatcher(dispatcher)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .writeTimeout(4, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun probe(url: String): ProbeResult {
        val lower = url.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return ProbeResult(url, ok = false)
        }
        // 过滤非直播宣传片及已知返回循环提示视频的假流域名
        if (BLOCKED_FAKE_HOSTS.any { lower.contains(it) }) {
            return ProbeResult(url, ok = false)
        }

        val startAt = System.currentTimeMillis()
        val first = fetchBytes(url, STREAM_READ_LIMIT) ?: return ProbeResult(url, ok = false)
        if (first.data.size < 32 || isHtmlOrJson(first.contentType, first.data)) {
            return ProbeResult(url, ok = false)
        }

        val trimmedHead = first.data.copyOfRange(0, minOf(first.data.size, 512))
            .toString(Charsets.UTF_8).trimStart()

        // 1. HLS M3U8
        if (trimmedHead.startsWith("#EXTM3U") || first.contentType.contains("mpegurl")) {
            val text = first.data.toString(Charsets.UTF_8)
            val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()

            // 1A. Master Playlist
            if (lines.any { it.startsWith("#EXT-X-STREAM-INF") }) {
                var bestW = 0
                var bestH = 0
                var bestSubUrl: String? = null
                val resRegex = Regex("""RESOLUTION=(\d+)x(\d+)""", RegexOption.IGNORE_CASE)

                for (i in lines.indices) {
                    val line = lines[i]
                    if (!line.startsWith("#EXT-X-STREAM-INF")) continue
                    val match = resRegex.find(line)
                    val w = match?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    val h = match?.groupValues?.get(2)?.toIntOrNull() ?: 0
                    val sub = lines.drop(i + 1).firstOrNull { !it.startsWith("#") } ?: continue
                    if (bestSubUrl == null || h > bestH || (h == bestH && w > bestW)) {
                        bestW = w
                        bestH = h
                        bestSubUrl = resolveUrl(first.finalUrl, sub)
                    }
                }
                val subUrl = bestSubUrl ?: return ProbeResult(url, ok = false)
                // Master 已知分辨率但不够 1080p，直接剪枝不拉分片
                if (bestH > 0 && bestH < MIN_HEIGHT_1080P && bestW < MIN_WIDTH_1080P) {
                    return ProbeResult(url, ok = true, width = bestW, height = bestH, latencyMs = System.currentTimeMillis() - startAt)
                }

                val subResp = fetchBytes(subUrl, 128 * 1024) ?: return ProbeResult(url, ok = false)
                if (isHtmlOrJson(subResp.contentType, subResp.data)) return ProbeResult(url, ok = false)
                val subText = subResp.data.toString(Charsets.UTF_8)
                if (!subText.trimStart().startsWith("#EXTM3U")) return ProbeResult(url, ok = false)
                // 拒绝 VOD / 带 ENDLIST 的固定时长短视频假流
                if (isVodPlaylist(subText)) return ProbeResult(url, ok = false)
                val segUrl = firstSegmentUrl(subText, subResp.finalUrl) ?: return ProbeResult(url, ok = false)
                val (seq, fp) = extractPlaylistSnapshot(subText)

                val limit = if (bestH > 0) VERIFY_READ_LIMIT else STREAM_READ_LIMIT
                val segResp = fetchBytes(segUrl, limit) ?: return ProbeResult(url, ok = false)
                if (segResp.data.size < 1024 || isHtmlOrJson(segResp.contentType, segResp.data)) {
                    return ProbeResult(url, ok = false)
                }
                val latency = System.currentTimeMillis() - startAt
                if (bestH > 0) {
                    return ProbeResult(
                        url, ok = true, width = bestW, height = bestH, latencyMs = latency,
                        isHls = true, mediaPlaylistUrl = subResp.finalUrl, mediaSeq = seq, segFingerprint = fp,
                    )
                }
                val dim = detectResolution(segResp.data)
                return ProbeResult(
                    url, ok = true, width = dim?.first ?: 0, height = dim?.second ?: 0, latencyMs = latency,
                    isHls = true, mediaPlaylistUrl = subResp.finalUrl, mediaSeq = seq, segFingerprint = fp,
                )
            }

            // 1B. Media Playlist：拒绝 VOD / 带 ENDLIST 的固定时长假直播
            if (isVodPlaylist(text)) return ProbeResult(url, ok = false)
            val encrypted = lines.any { it.startsWith("#EXT-X-KEY") && !it.uppercase().contains("METHOD=NONE") }
            val segUrl = firstSegmentUrl(text, first.finalUrl) ?: return ProbeResult(url, ok = false)
            val (seq, fp) = extractPlaylistSnapshot(text)
            val segResp = fetchBytes(segUrl, STREAM_READ_LIMIT) ?: return ProbeResult(url, ok = false)
            if (segResp.data.size < 1024 || isHtmlOrJson(segResp.contentType, segResp.data)) {
                return ProbeResult(url, ok = false)
            }
            val latency = System.currentTimeMillis() - startAt
            if (encrypted) {
                return ProbeResult(
                    url, ok = true, width = 0, height = 0, latencyMs = latency,
                    isHls = true, mediaPlaylistUrl = first.finalUrl, mediaSeq = seq, segFingerprint = fp,
                )
            }
            val dim = detectResolution(segResp.data)
            return ProbeResult(
                url, ok = true, width = dim?.first ?: 0, height = dim?.second ?: 0, latencyMs = latency,
                isHls = true, mediaPlaylistUrl = first.finalUrl, mediaSeq = seq, segFingerprint = fp,
            )
        }

        // 2. 直连流 (MPEG-TS / FLV / MP4)
        val dim = detectResolution(first.data)
        if (dim != null) {
            return ProbeResult(url, ok = true, width = dim.first, height = dim.second, latencyMs = System.currentTimeMillis() - startAt)
        }
        return ProbeResult(url, ok = false)
    }

    private data class FetchResp(val finalUrl: String, val contentType: String, val data: ByteArray)

    private fun fetchBytes(url: String, maxBytes: Int): FetchResp? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "*/*")
                .build()
            probeClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body ?: return null
                val ctype = (resp.header("Content-Type") ?: "").lowercase()
                val finalUrl = resp.request.url.toString()
                val out = ByteArrayOutputStream(minOf(maxBytes, 65536))
                val buf = ByteArray(16 * 1024)
                val deadline = System.currentTimeMillis() + 4500L
                body.byteStream().use { input ->
                    var total = 0
                    while (total < maxBytes && System.currentTimeMillis() < deadline) {
                        val toRead = minOf(buf.size, maxBytes - total)
                        val n = input.read(buf, 0, toRead)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        total += n
                    }
                }
                FetchResp(finalUrl, ctype, out.toByteArray())
            }
        } catch (_: Exception) {
            null
        }
    }

    /** 二次拉取 HLS 播放列表，验证 #EXT-X-MEDIA-SEQUENCE 或分片列表确实在滚动，剔除僵死假直播 */
    fun verifyHlsRolling(prev: ProbeResult): Boolean {
        if (!prev.isHls) return true
        val target = prev.mediaPlaylistUrl.ifEmpty { prev.url }
        val second = fetchBytes(target, 128 * 1024) ?: return false
        if (isHtmlOrJson(second.contentType, second.data)) return false
        val text = second.data.toString(Charsets.UTF_8)
        if (!text.trimStart().startsWith("#EXTM3U") || isVodPlaylist(text)) return false
        val (seq2, fp2) = extractPlaylistSnapshot(text)
        return (seq2 >= 0 && prev.mediaSeq >= 0 && seq2 != prev.mediaSeq) || (fp2.isNotEmpty() && fp2 != prev.segFingerprint)
    }

    private fun isVodPlaylist(text: String): Boolean {
        val upper = text.uppercase()
        return upper.contains("#EXT-X-ENDLIST") || upper.contains("#EXT-X-PLAYLIST-TYPE:VOD")
    }

    private fun extractPlaylistSnapshot(text: String): Pair<Long, String> {
        val seq = Regex("""#EXT-X-MEDIA-SEQUENCE:(\d+)""").find(text)?.groupValues?.get(1)?.toLongOrNull() ?: -1L
        val segs = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.take(12).joinToString("|")
        return seq to segs
    }

    private fun isHtmlOrJson(contentType: String, data: ByteArray): Boolean {
        if (contentType.contains("text/html") || contentType.contains("application/json")) return true
        val head = data.copyOfRange(0, minOf(data.size, 128)).toString(Charsets.UTF_8).trimStart().lowercase()
        return head.startsWith("<!doctype") || head.startsWith("<html") || head.startsWith("<?xml") || head.startsWith("{")
    }

    private fun firstSegmentUrl(playlist: String, baseUrl: String): String? {
        for (raw in playlist.lineSequence()) {
            val s = raw.trim()
            if (s.isEmpty() || s.startsWith("#")) continue
            return resolveUrl(baseUrl, s)
        }
        return null
    }

    private fun resolveUrl(baseUrl: String, ref: String): String {
        return try {
            URI(baseUrl).resolve(ref).toString()
        } catch (_: Exception) {
            ref
        }
    }

    // ==================== 视频容器与 SPS 帧头解析 ====================

    internal fun detectResolution(data: ByteArray): Pair<Int, Int>? {
        if (data.size < 64) return null
        if (data[0] == 'F'.code.toByte() && data[1] == 'L'.code.toByte() && data[2] == 'V'.code.toByte()) {
            parseFlvResolution(data)?.let { return it }
        }
        parseMpegTsResolution(data)?.let { return it }
        return extractFromAnnexB(data, null)
    }

    private fun parseMpegTsResolution(data: ByteArray): Pair<Int, Int>? {
        val n = data.size
        if (n < 188 * 3) return null
        var sync = -1
        val maxScan = minOf(376, n - 188 * 3)
        for (i in 0 until maxScan) {
            if (data[i] == 0x47.toByte() && data[i + 188] == 0x47.toByte() && data[i + 376] == 0x47.toByte()) {
                sync = i
                break
            }
        }
        if (sync == -1) return null

        val pmtPids = HashSet<Int>()
        val videoPidCodec = LinkedHashMap<Int, String>()
        val videoPesPids = LinkedHashSet<Int>()
        val pesBuffers = HashMap<Int, ByteArrayOutputStream>()

        var pos = sync
        while (pos + 188 <= n) {
            if (data[pos] != 0x47.toByte()) {
                pos++
                continue
            }
            val b1 = data[pos + 1].toInt() and 0xFF
            val b2 = data[pos + 2].toInt() and 0xFF
            val b3 = data[pos + 3].toInt() and 0xFF
            val pusi = (b1 shr 6) and 1
            val pid = ((b1 and 0x1F) shl 8) or b2
            val afc = (b3 shr 4) and 3

            var payloadStart = pos + 4
            if (afc == 2 || afc == 3) {
                val afl = data[pos + 4].toInt() and 0xFF
                payloadStart = pos + 5 + afl
            }
            val pktEnd = pos + 188
            if ((afc == 1 || afc == 3) && payloadStart < pktEnd) {
                val payloadLen = pktEnd - payloadStart
                if (pid == 0 && pusi == 1 && payloadLen > 12) {
                    val ptr = data[payloadStart].toInt() and 0xFF
                    val secStart = payloadStart + 1 + ptr
                    if (secStart + 12 <= pktEnd && (data[secStart].toInt() and 0xFF) == 0x00) {
                        val secLen = ((data[secStart + 1].toInt() and 0x0F) shl 8) or (data[secStart + 2].toInt() and 0xFF)
                        val secEnd = minOf(pktEnd, secStart + 3 + secLen - 4)
                        var j = secStart + 8
                        while (j + 4 <= secEnd) {
                            val progNum = ((data[j].toInt() and 0xFF) shl 8) or (data[j + 1].toInt() and 0xFF)
                            val progPid = ((data[j + 2].toInt() and 0x1F) shl 8) or (data[j + 3].toInt() and 0xFF)
                            if (progNum != 0) pmtPids.add(progPid)
                            j += 4
                        }
                    }
                } else if (pid in pmtPids && pusi == 1 && payloadLen > 16) {
                    val ptr = data[payloadStart].toInt() and 0xFF
                    val secStart = payloadStart + 1 + ptr
                    if (secStart + 12 <= pktEnd && (data[secStart].toInt() and 0xFF) == 0x02) {
                        val secLen = ((data[secStart + 1].toInt() and 0x0F) shl 8) or (data[secStart + 2].toInt() and 0xFF)
                        val progInfoLen = ((data[secStart + 10].toInt() and 0x0F) shl 8) or (data[secStart + 11].toInt() and 0xFF)
                        var j = secStart + 12 + progInfoLen
                        val secEnd = minOf(pktEnd, secStart + 3 + secLen - 4)
                        while (j + 5 <= secEnd) {
                            val stype = data[j].toInt() and 0xFF
                            val epid = ((data[j + 1].toInt() and 0x1F) shl 8) or (data[j + 2].toInt() and 0xFF)
                            val esInfoLen = ((data[j + 3].toInt() and 0x0F) shl 8) or (data[j + 4].toInt() and 0xFF)
                            if (stype == 0x1B) videoPidCodec[epid] = "h264"
                            else if (stype == 0x24) videoPidCodec[epid] = "hevc"
                            j += 5 + esInfoLen
                        }
                    }
                } else if (pid != 0 && pid != 0x1FFF && pid !in pmtPids) {
                    if (pusi == 1 && payloadLen >= 9 &&
                        data[payloadStart] == 0.toByte() &&
                        data[payloadStart + 1] == 0.toByte() &&
                        data[payloadStart + 2] == 1.toByte()
                    ) {
                        val streamId = data[payloadStart + 3].toInt() and 0xFF
                        if (streamId in 0xE0..0xEF) {
                            videoPesPids.add(pid)
                            val hdrLen = data[payloadStart + 8].toInt() and 0xFF
                            val esStart = payloadStart + 9 + hdrLen
                            if (esStart < pktEnd) {
                                val out = pesBuffers.getOrPut(pid) { ByteArrayOutputStream(32768) }
                                if (out.size() < 196608) out.write(data, esStart, pktEnd - esStart)
                            }
                        }
                    } else if (pid in videoPesPids || pid in videoPidCodec) {
                        val out = pesBuffers.getOrPut(pid) { ByteArrayOutputStream(32768) }
                        if (out.size() < 196608) out.write(data, payloadStart, payloadLen)
                    }
                }
            }
            pos += 188
        }

        val orderedPids = LinkedHashSet<Int>().apply {
            addAll(videoPidCodec.keys)
            addAll(videoPesPids)
        }
        for (pid in orderedPids) {
            val es = pesBuffers[pid]?.toByteArray() ?: continue
            if (es.isEmpty()) continue
            extractFromAnnexB(es, videoPidCodec[pid])?.let { return it }
        }
        return null
    }

    private fun parseFlvResolution(data: ByteArray): Pair<Int, Int>? {
        val n = data.size
        var pos = 9
        while (pos + 15 < n) {
            pos += 4
            if (pos + 11 > n) break
            val tagType = data[pos].toInt() and 0xFF
            val dataSize = ((data[pos + 1].toInt() and 0xFF) shl 16) or
                ((data[pos + 2].toInt() and 0xFF) shl 8) or
                (data[pos + 3].toInt() and 0xFF)
            val bodyStart = pos + 11
            val bodyEnd = bodyStart + dataSize
            if (bodyEnd > n) break
            if (tagType == 9 && dataSize > 10) {
                val codecId = data[bodyStart].toInt() and 0x0F
                val pktType = data[bodyStart + 1].toInt() and 0xFF
                if (codecId == 7 && pktType == 0 && bodyStart + 13 < bodyEnd) {
                    val recStart = bodyStart + 5
                    val numSps = data[recStart + 5].toInt() and 0x1F
                    var off = recStart + 6
                    repeat(numSps) {
                        if (off + 2 > bodyEnd) return@repeat
                        val spsLen = ((data[off].toInt() and 0xFF) shl 8) or (data[off + 1].toInt() and 0xFF)
                        off += 2
                        if (off + spsLen <= bodyEnd) {
                            parseH264Sps(data.copyOfRange(off, off + spsLen))?.let { return it }
                        }
                        off += spsLen
                    }
                } else if (codecId == 12 && pktType == 0 && bodyStart + 28 < bodyEnd) {
                    parseHvccResolution(data.copyOfRange(bodyStart + 5, bodyEnd))?.let { return it }
                }
            }
            pos = bodyEnd
        }
        return null
    }

    private fun parseHvccResolution(rec: ByteArray): Pair<Int, Int>? {
        if (rec.size < 25) return null
        val numArrays = rec[22].toInt() and 0xFF
        var off = 23
        repeat(numArrays) {
            if (off + 3 > rec.size) return null
            val nalType = rec[off].toInt() and 0x3F
            val numNalus = ((rec[off + 1].toInt() and 0xFF) shl 8) or (rec[off + 2].toInt() and 0xFF)
            off += 3
            repeat(numNalus) {
                if (off + 2 > rec.size) return null
                val len = ((rec[off].toInt() and 0xFF) shl 8) or (rec[off + 1].toInt() and 0xFF)
                off += 2
                if (off + len > rec.size) return null
                if (nalType == 33) {
                    parseHevcSps(rec.copyOfRange(off, off + len))?.let { return it }
                }
                off += len
            }
        }
        return null
    }

    private fun extractFromAnnexB(es: ByteArray, codecHint: String?): Pair<Int, Int>? {
        val starts = ArrayList<Int>(32)
        var i = 0
        val limit = es.size - 4
        while (i < limit && starts.size < 160) {
            if (es[i] == 0.toByte() && es[i + 1] == 0.toByte() && es[i + 2] == 1.toByte()) {
                starts.add(i + 3)
                i += 3
            } else {
                i++
            }
        }
        for (k in starts.indices) {
            val s = starts[k]
            var end = if (k + 1 < starts.size) starts[k + 1] - 3 else es.size
            if (end > s && es[end - 1] == 0.toByte()) end--
            val nalLen = minOf(end - s, 256)
            if (nalLen < 4) continue
            val first = es[s].toInt() and 0xFF
            if ((codecHint == null || codecHint == "h264") && (first and 0x1F) == 7) {
                parseH264Sps(es.copyOfRange(s, s + nalLen))?.let { return it }
            }
            if ((codecHint == null || codecHint == "hevc") && ((first shr 1) and 0x3F) == 33) {
                parseHevcSps(es.copyOfRange(s, s + nalLen))?.let { return it }
            }
        }
        return null
    }

    private class BitReader(private val data: ByteArray) {
        private var bytePos = 0
        private var bitPos = 0

        fun readBit(): Int {
            if (bytePos >= data.size) throw IndexOutOfBoundsException()
            val bit = ((data[bytePos].toInt() and 0xFF) shr (7 - bitPos)) and 1
            bitPos++
            if (bitPos == 8) {
                bitPos = 0
                bytePos++
            }
            return bit
        }

        fun readBits(n: Int): Int {
            var v = 0
            repeat(n) { v = (v shl 1) or readBit() }
            return v
        }

        fun skipBits(n: Int) {
            val total = bytePos * 8 + bitPos + n
            if (total > data.size * 8) throw IndexOutOfBoundsException()
            bytePos = total / 8
            bitPos = total % 8
        }

        fun ue(): Int {
            var zeros = 0
            while (readBit() == 0) {
                zeros++
                if (zeros > 31) throw IllegalArgumentException()
            }
            if (zeros == 0) return 0
            return (1 shl zeros) - 1 + readBits(zeros)
        }

        fun se(): Int {
            val v = ue()
            return if ((v and 1) == 1) (v + 1) / 2 else -(v / 2)
        }
    }

    private fun removeEmulationPrevention(src: ByteArray, offset: Int): ByteArray {
        val out = ByteArrayOutputStream(src.size)
        var i = offset
        while (i < src.size) {
            if (i + 2 < src.size && src[i] == 0.toByte() && src[i + 1] == 0.toByte() && src[i + 2] == 3.toByte()) {
                out.write(0)
                out.write(0)
                i += 3
            } else {
                out.write(src[i].toInt())
                i++
            }
        }
        return out.toByteArray()
    }

    private fun parseH264Sps(nal: ByteArray): Pair<Int, Int>? {
        if (nal.size < 4 || (nal[0].toInt() and 0x1F) != 7) return null
        return try {
            val br = BitReader(removeEmulationPrevention(nal, 1))
            val profileIdc = br.readBits(8)
            br.skipBits(16) // constraint flags + level_idc
            br.ue()         // seq_parameter_set_id

            var chromaFormatIdc = 1
            var separateColourPlaneFlag = 0
            if (profileIdc in setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
                chromaFormatIdc = br.ue()
                if (chromaFormatIdc > 3) return null
                if (chromaFormatIdc == 3) separateColourPlaneFlag = br.readBit()
                br.ue()
                br.ue()
                br.skipBits(1)
                if (br.readBit() == 1) {
                    val count = if (chromaFormatIdc != 3) 8 else 12
                    for (i in 0 until count) {
                        if (br.readBit() == 1) {
                            val size = if (i < 6) 16 else 64
                            var lastScale = 8
                            var nextScale = 8
                            repeat(size) {
                                if (nextScale != 0) {
                                    nextScale = (lastScale + br.se() + 256) % 256
                                }
                                lastScale = if (nextScale == 0) lastScale else nextScale
                            }
                        }
                    }
                }
            }
            br.ue() // log2_max_frame_num_minus4
            val pocType = br.ue()
            if (pocType == 0) {
                br.ue()
            } else if (pocType == 1) {
                br.skipBits(1)
                br.se()
                br.se()
                val numRef = br.ue()
                if (numRef > 256) return null
                repeat(numRef) { br.se() }
            } else if (pocType > 2) {
                return null
            }

            br.ue() // max_num_ref_frames
            br.skipBits(1)
            val picWidthInMbsMinus1 = br.ue()
            val picHeightInMapUnitsMinus1 = br.ue()
            val frameMbsOnlyFlag = br.readBit()
            if (frameMbsOnlyFlag == 0) br.skipBits(1)
            br.skipBits(1)

            var cropLeft = 0
            var cropRight = 0
            var cropTop = 0
            var cropBottom = 0
            if (br.readBit() == 1) {
                cropLeft = br.ue()
                cropRight = br.ue()
                cropTop = br.ue()
                cropBottom = br.ue()
            }

            val chromaArrayType = if (separateColourPlaneFlag == 1) 0 else chromaFormatIdc
            val cropUnitX: Int
            val cropUnitY: Int
            if (chromaArrayType == 0) {
                cropUnitX = 1
                cropUnitY = 2 - frameMbsOnlyFlag
            } else {
                val subW = if (chromaFormatIdc == 1 || chromaFormatIdc == 2) 2 else 1
                val subH = if (chromaFormatIdc == 1) 2 else 1
                cropUnitX = subW
                cropUnitY = subH * (2 - frameMbsOnlyFlag)
            }

            val width = (picWidthInMbsMinus1 + 1) * 16 - (cropLeft + cropRight) * cropUnitX
            val height = (2 - frameMbsOnlyFlag) * (picHeightInMapUnitsMinus1 + 1) * 16 - (cropTop + cropBottom) * cropUnitY
            if (width in 160..8192 && height in 120..4320) width to height else null
        } catch (_: Exception) {
            null
        }
    }

    private fun parseHevcSps(nal: ByteArray): Pair<Int, Int>? {
        if (nal.size < 16 || (((nal[0].toInt() and 0xFF) shr 1) and 0x3F) != 33) return null
        return try {
            val br = BitReader(removeEmulationPrevention(nal, 2))
            br.skipBits(4)
            val maxSubLayersMinus1 = br.readBits(3)
            br.skipBits(1)
            br.skipBits(96) // profile_tier_level general fields
            if (maxSubLayersMinus1 > 0) {
                val subProf = IntArray(maxSubLayersMinus1)
                val subLvl = IntArray(maxSubLayersMinus1)
                for (i in 0 until maxSubLayersMinus1) {
                    subProf[i] = br.readBit()
                    subLvl[i] = br.readBit()
                }
                br.skipBits((8 - maxSubLayersMinus1) * 2)
                for (i in 0 until maxSubLayersMinus1) {
                    if (subProf[i] == 1) br.skipBits(88)
                    if (subLvl[i] == 1) br.skipBits(8)
                }
            }
            br.ue()
            val chromaFormatIdc = br.ue()
            if (chromaFormatIdc > 3) return null
            if (chromaFormatIdc == 3) br.skipBits(1)
            var width = br.ue()
            var height = br.ue()
            if (br.readBit() == 1) {
                val cLeft = br.ue()
                val cRight = br.ue()
                val cTop = br.ue()
                val cBottom = br.ue()
                val subW = if (chromaFormatIdc == 1 || chromaFormatIdc == 2) 2 else 1
                val subH = if (chromaFormatIdc == 1) 2 else 1
                width -= (cLeft + cRight) * subW
                height -= (cTop + cBottom) * subH
            }
            if (width in 160..8192 && height in 120..4320) width to height else null
        } catch (_: Exception) {
            null
        }
    }
}
