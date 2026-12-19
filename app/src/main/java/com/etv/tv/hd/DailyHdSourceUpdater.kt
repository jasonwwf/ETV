package com.etv.tv.hd

import android.content.Context
import android.util.Log
import com.etv.tv.R
import com.etv.tv.SP
import com.etv.tv.Utils
import com.etv.tv.bodyAlias
import com.etv.tv.data.Global.gson
import com.etv.tv.data.Global.typeSourceList
import com.etv.tv.data.Source
import com.etv.tv.requests.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 每日后台静默更新 >= 1080p 国内高清频道。
 *
 * 零干扰设计：
 * 1. 纯 IO 后台低并发（最多 2 并发 + 200ms 节流），避免抢占正在播放的直播流带宽；
 * 2. 不创建播放器/不占用硬解，仅通过 StreamHdProbe 解析视频帧头筛选 >=1080p；
 * 3. 先写临时文件再原子替换本地缓存 channels.txt，不强制重载播放器或中断画面。
 */
object DailyHdSourceUpdater {

    private const val TAG = "DailyHdUpdater"
    const val UPDATE_INTERVAL_MS = 24L * 60 * 60 * 1000L
    private const val MAX_CONCURRENT_PROBES = 2
    private const val PROBE_THROTTLE_MS = 200L
    private const val MAX_PROBES_PER_RUN = 180
    private const val MAX_ONLINE_SOURCES_PER_RUN = 2
    private const val TARGET_URLS_PER_CHANNEL = 3
    private const val MAX_URLS_PER_CHANNEL = 5

    data class ChannelEntry(
        val group: String,
        val name: String,
        var logo: String,
        val urls: MutableList<String>,
    )

    data class UpdateOutcome(
        val mergedM3u: String,
        val addedUrlsByChannel: Map<Pair<String, String>, List<String>>,
        val addedUrlCount: Int,
        val addedChannelCount: Int,
    )

    private val sourceFetchClient by lazy {
        HttpClient.getClientWithProxy().newBuilder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private val PROVINCES = listOf(
        "北京", "上海", "天津", "重庆",
        "广东", "浙江", "江苏", "四川", "湖南", "湖北", "河南", "河北", "山东", "福建",
        "安徽", "辽宁", "吉林", "黑龙江", "陕西", "山西", "江西", "广西", "云南", "贵州",
        "海南", "甘肃", "内蒙古", "新疆", "宁夏", "青海",
    )

    private val INTERNATIONAL_PREFIXES = listOf(
        "🇺🇸", "🇬🇧", "🇯🇵", "🇰🇷", "🇩🇪", "🇫🇷", "🇮🇹", "🇪🇸", "🇷🇺", "🇦🇺", "🇳🇿",
    )

    private const val GROUP_CCTV = "📺 央视频道"
    private const val GROUP_SATELLITE = "📡 卫视频道"
    private const val GROUP_LOCAL = "🏙️ 地方频道"

    private val GROUP_PRIORITY = mapOf(
        GROUP_CCTV to 1,
        GROUP_SATELLITE to 2,
        "🌏 港澳台" to 3,
        "🏀 体育频道" to 4,
        "🎬 影视剧场" to 5,
        GROUP_LOCAL to 6,
    )

    private val LOCAL_ONLY_DOMAINS = listOf(
        "voc.com.cn", "cztv.com", "cztvcloud.com", "hebtv.com", "gztv.com",
        "shaoxing.com.cn", "hugd.com", "kan0512.com", "51kandianshi.com", "yunxya.com",
    )

    private val CCTV_URL_TOKEN_REGEX = Regex("""cctv[\-_]?(4k|8k|5p|5plus|5\+|\d{1,2})(?![0-9])""", RegexOption.IGNORE_CASE)

    private val CHANNEL_ALIAS = mapOf(
        "高尔夫·网球" to "高尔夫网球",
        "苏州4k" to "苏州4K",
        "无线星河" to "TVB星河",
        "浙江教科" to "浙江教科影视",
    )

    private val CCTV_REGEX = Regex(
        """^CCTV[\s\-]*(\d+\+?)(?:[\s\-]*(?:综合|财经|综艺|中文国际|体育赛事|体育|电影|国防军事|电视剧|纪录|科教|戏曲|社会与法|新闻|少儿|音乐|奥林匹克|农业农村|HD|高清))?$""",
        RegexOption.IGNORE_CASE,
    )
    private val CETV_REGEX = Regex("""^CETV[\s\-]*(\d+)$""", RegexOption.IGNORE_CASE)
    private val DATE_NAME_REGEX = Regex("""^20\d{2}-\d{2}-\d{2}""")

    fun isDue(now: Long = System.currentTimeMillis()): Boolean {
        if (!SP.dailyHdUpdate) return false
        return now - SP.lastDailyHdUpdate >= UPDATE_INTERVAL_MS
    }

    /**
     * 在 IO 线程执行一次低速后台高清源更新。
     * 返回 null 表示暂无可更新的高清流或网络不可用（不会改动现有缓存）。
     */
    suspend fun runOnce(
        context: Context,
        currentChannelsText: String,
        cacheFile: File,
        canCommit: () -> Boolean = { true },
    ): UpdateOutcome? = withContext(Dispatchers.IO) {
        if (!SP.dailyHdUpdate) return@withContext null

        val sourceUrls = loadConfiguredSourceUrls(context)
        if (sourceUrls.isEmpty()) {
            Log.i(TAG, "no configured online sources, skip daily HD update")
            return@withContext null
        }

        // 1. 拉取在线订阅源（最多拉 2 个有效源，减少流量占用）
        val fetchedCandidates = LinkedHashMap<Pair<String, String>, ChannelEntry>()
        var fetchedSources = 0
        for (srcUrl in sourceUrls) {
            val text = fetchSourceText(srcUrl) ?: continue
            parseChannelsInto(text, fetchedCandidates)
            fetchedSources++
            Log.i(TAG, "fetched source #$fetchedSources: $srcUrl, candidates=${fetchedCandidates.size}")
            if (fetchedSources >= MAX_ONLINE_SOURCES_PER_RUN) break
        }
        if (fetchedCandidates.isEmpty()) {
            Log.w(TAG, "no valid online source fetched")
            return@withContext null
        }

        // 2. 解析当前本地播放列表
        val currentMap = LinkedHashMap<Pair<String, String>, ChannelEntry>()
        parseChannelsInto(currentChannelsText, currentMap)
        if (currentMap.isEmpty()) return@withContext null

        // 3. 构建待探测的候选 URL 任务（央视频道含 CCTV4K 最高优先级，其次卫视/港澳台等）
        data class ProbeTask(
            val key: Pair<String, String>,
            val logo: String,
            val url: String,
            val priority: Int,
        )

        val tasks = ArrayList<ProbeTask>()
        val seenCandidateUrl = HashSet<String>()
        for ((key, cand) in fetchedCandidates) {
            val existing = currentMap[key]
            val existingUrls = existing?.urls?.toSet() ?: emptySet()
            val isCctv4k = key.first == GROUP_CCTV && (key.second.startsWith("CCTV4K") || key.second.startsWith("CCTV8K"))
            if (!isCctv4k && existing != null && existing.urls.size >= TARGET_URLS_PER_CHANNEL) {
                continue
            }
            val groupPrio = GROUP_PRIORITY[key.first] ?: 20
            val basePrio = when {
                isCctv4k -> 0
                existing != null -> groupPrio
                else -> 50 + groupPrio
            }

            var perChannelAdded = 0
            for (u in cand.urls) {
                if (u in existingUrls || !seenCandidateUrl.add(u)) continue
                if (!isUrlConsistentWithChannel(key.first, key.second, u)) continue
                tasks.add(ProbeTask(key, cand.logo, u, basePrio))
                perChannelAdded++
                if (perChannelAdded >= 3) break
            }
        }

        if (tasks.isEmpty()) {
            SP.lastDailyHdUpdate = System.currentTimeMillis()
            Log.i(TAG, "all channels already have enough HD streams")
            return@withContext null
        }

        tasks.sortBy { it.priority }
        val limitedTasks = tasks.take(MAX_PROBES_PER_RUN)
        Log.i(TAG, "starting low-impact HD probe: ${limitedTasks.size} candidate streams")

        // 4. 低并发 + 节流探测（最多 2 并发，每条间隔 200ms，不影响正在播放的直播流）
        val semaphore = Semaphore(MAX_CONCURRENT_PROBES)
        val perChannelFound = HashMap<Pair<String, String>, AtomicInteger>()
        val probeResults = coroutineScope {
            limitedTasks.map { task ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        val existingSize = currentMap[task.key]?.urls?.size ?: 0
                        val foundSoFar = synchronized(perChannelFound) {
                            perChannelFound.getOrPut(task.key) { AtomicInteger(0) }
                        }
                        if (existingSize + foundSoFar.get() >= TARGET_URLS_PER_CHANNEL) {
                            return@withPermit null
                        }
                        delay(PROBE_THROTTLE_MS)
                        val res = StreamHdProbe.probe(task.url)
                        if (res.isHd1080p) {
                            foundSoFar.incrementAndGet()
                            task to res
                        } else {
                            null
                        }
                    }
                }
            }.awaitAll().filterNotNull()
        }

        // 4B. 对通过 1080p 的 HLS 流等待 8 秒后做二次滚动复核，彻底拦截僵死假直播
        val hlsPassed = probeResults.filter { it.second.isHls }
        val verifiedProbes = if (hlsPassed.isNotEmpty()) {
            delay(8_000L)
            coroutineScope {
                probeResults.map { pair ->
                    async(Dispatchers.IO) {
                        if (!pair.second.isHls) return@async pair
                        semaphore.withPermit {
                            if (StreamHdProbe.verifyHlsRolling(pair.second)) pair else null
                        }
                    }
                }.awaitAll().filterNotNull()
            }
        } else {
            probeResults
        }

        // 记录本次每日任务已完成（即便当天没有比本地更好的新流，也避免频繁重复跑）
        SP.lastDailyHdUpdate = System.currentTimeMillis()

        if (verifiedProbes.isEmpty()) {
            Log.i(TAG, "daily HD probe finished: no new live >=1080p streams found")
            return@withContext null
        }

        // 5. 更高清流优先置顶，其次按延迟升序将新 >=1080p 真直播流合并到现有列表
        val addedByChannel = LinkedHashMap<Pair<String, String>, MutableList<String>>()
        val upgradedUltraHdKeys = HashSet<Pair<String, String>>()
        var addedUrlCount = 0
        var addedChannelCount = 0

        val sortedProbes = verifiedProbes.sortedWith(
            compareByDescending<Pair<ProbeTask, StreamHdProbe.ProbeResult>> { it.second.isTrue4k }
                .thenByDescending { it.second.height }
                .thenBy { it.second.latencyMs },
        )

        for ((task, res) in sortedProbes) {
            if (res.isTrue4k) upgradedUltraHdKeys.add(task.key)
            val existing = currentMap[task.key]
            if (existing != null) {
                if (task.url !in existing.urls) {
                    if (res.isTrue4k) {
                        existing.urls.add(0, task.url)
                        if (existing.urls.size > MAX_URLS_PER_CHANNEL) {
                            existing.urls.removeAt(existing.urls.lastIndex)
                        }
                    } else if (existing.urls.size < MAX_URLS_PER_CHANNEL) {
                        existing.urls.add(task.url)
                    } else {
                        continue
                    }
                    if (existing.logo.isEmpty() && task.logo.isNotEmpty()) existing.logo = task.logo
                    addedByChannel.getOrPut(task.key) { mutableListOf() }.add(task.url)
                    addedUrlCount++
                }
            } else {
                val entry = ChannelEntry(
                    group = task.key.first,
                    name = task.key.second,
                    logo = task.logo,
                    urls = mutableListOf(task.url),
                )
                currentMap[task.key] = entry
                addedByChannel.getOrPut(task.key) { mutableListOf() }.add(task.url)
                addedChannelCount++
                addedUrlCount++
            }
        }

        if (addedUrlCount == 0) return@withContext null
        if (!canCommit()) {
            Log.i(TAG, "user changed channels during background probe, abort write")
            return@withContext null
        }

        // 6. 按 6 大组顺序整理（央视首位且 CCTV4K/CCTV8K 置顶；其他组新发现更高清流自动前置）并原子写入 channels.txt
        val orderedEntries = currentMap.values.sortedWith(
            compareBy<ChannelEntry> { GROUP_PRIORITY[it.group] ?: 99 }
                .thenBy { cctvOrderRank(it) }
                .thenBy {
                    if (it.group != GROUP_CCTV && (it.group to it.name) in upgradedUltraHdKeys) 0 else 1
                },
        )
        val mergedM3u = buildM3u(orderedEntries)
        val tmpFile = File(cacheFile.parentFile, "${cacheFile.name}.daily.tmp")
        tmpFile.writeText(mergedM3u, StandardCharsets.UTF_8)
        if (cacheFile.exists()) cacheFile.delete()
        if (!tmpFile.renameTo(cacheFile)) {
            cacheFile.writeText(mergedM3u, StandardCharsets.UTF_8)
            tmpFile.delete()
        }

        Log.i(
            TAG,
            "daily HD update succeeded: +$addedUrlCount HD urls, +$addedChannelCount new channels",
        )
        UpdateOutcome(
            mergedM3u = mergedM3u,
            addedUrlsByChannel = addedByChannel,
            addedUrlCount = addedUrlCount,
            addedChannelCount = addedChannelCount,
        )
    }

    private fun loadConfiguredSourceUrls(context: Context): List<String> {
        val result = LinkedHashSet<String>()
        val rawJson = SP.sources
        if (!rawJson.isNullOrBlank()) {
            try {
                val list: List<Source> = gson.fromJson(rawJson, typeSourceList) ?: emptyList()
                for (s in list) {
                    val u = s.uri.trim()
                    if (u.startsWith("http://") || u.startsWith("https://")) result.add(u)
                }
            } catch (_: Exception) {
            }
        }
        if (result.isEmpty()) {
            try {
                context.resources.openRawResource(R.raw.sources)
                    .bufferedReader(StandardCharsets.UTF_8)
                    .use { it.readText() }
                    .lineSequence()
                    .map { it.trim() }
                    .filter { it.startsWith("http://") || it.startsWith("https://") }
                    .forEach { result.add(it) }
            } catch (_: Exception) {
            }
        }
        return result.toList()
    }

    private fun fetchSourceText(url: String): String? {
        for (candidate in Utils.getUrls(url)) {
            try {
                val req = Request.Builder().url(candidate).build()
                sourceFetchClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val body = resp.bodyAlias()?.string() ?: return@use
                    if (body.length > 200 && (body.contains("#EXTM3U") || body.contains("#genre#"))) {
                        return body
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "fetch source failed $candidate: ${e.message}")
            }
        }
        return null
    }

    private fun parseChannelsInto(text: String, target: LinkedHashMap<Pair<String, String>, ChannelEntry>) {
        val trimmed = text.trimStart()
        if (trimmed.isEmpty()) return

        if (trimmed.startsWith("#")) {
            val groupRegex = Regex("""group-title="([^"]+)"""")
            val logoRegex = Regex("""tvg-logo="([^"]+)"""")
            var curGroup = ""
            var curName = ""
            var curLogo = ""
            val curUrls = mutableListOf<String>()

            fun flush() {
                if (curName.isNotEmpty() && curUrls.isNotEmpty()) {
                    addDomesticChannel(curGroup, curName, curLogo, curUrls, target)
                }
                curUrls.clear()
            }

            for (rawLine in trimmed.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                if (line.startsWith("#EXTINF")) {
                    flush()
                    curGroup = groupRegex.find(line)?.groupValues?.get(1)?.trim().orEmpty()
                    curLogo = logoRegex.find(line)?.groupValues?.get(1)?.trim().orEmpty()
                    curName = line.substringAfterLast(',').trim()
                } else if (!line.startsWith("#") && (line.startsWith("http://") || line.startsWith("https://"))) {
                    curUrls.add(line)
                }
            }
            flush()
        } else {
            var curGroup = ""
            for (rawLine in trimmed.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                if (line.contains("#genre#")) {
                    curGroup = line.substringBefore(',').trim()
                } else if (line.contains(",")) {
                    val name = line.substringBefore(',').trim()
                    val urls = line.substringAfter(',').split('#')
                        .map { it.trim() }
                        .filter { it.startsWith("http://") || it.startsWith("https://") }
                    if (name.isNotEmpty() && urls.isNotEmpty()) {
                        addDomesticChannel(curGroup, name, "", urls, target)
                    }
                }
            }
        }
    }

    private fun addDomesticChannel(
        rawGroup: String,
        rawName: String,
        logo: String,
        urls: List<String>,
        target: LinkedHashMap<Pair<String, String>, ChannelEntry>,
    ) {
        val group = normalizeDomesticGroup(rawGroup, rawName) ?: return
        val name = normalizeChannelName(rawName)
        val key = group to name
        val entry = target.getOrPut(key) { ChannelEntry(group, name, logo, mutableListOf()) }
        if (entry.logo.isEmpty() && logo.isNotEmpty()) entry.logo = logo
        for (u in urls) {
            if (u !in entry.urls) entry.urls.add(u)
        }
    }

    private fun normalizeDomesticGroup(rawGroup: String, rawName: String): String? {
        val g = rawGroup.trim()
        val name = rawName.trim()
        if (name.isEmpty() || g == "🕘️更新时间" || g == "更新时间" || name == "支持作者") return null
        if (DATE_NAME_REGEX.containsMatchIn(name)) return null
        if (g == "国际" || INTERNATIONAL_PREFIXES.any { g.startsWith(it) }) return null

        val upperName = name.uppercase()
        if (upperName.startsWith("CCTV") || upperName.startsWith("CETV") || upperName.startsWith("CGTN")) {
            return GROUP_CCTV
        }
        if (name.contains("卫视")) {
            return GROUP_SATELLITE
        }

        return when (g) {
            "📺 央视频道", "📺央视频道", "📺央视频道1", "央视频道" -> GROUP_CCTV
            "📡 卫视频道", "📡卫视频道", "卫视频道" -> GROUP_SATELLITE
            "🌏 港澳台", "🌊港·澳·台", "🌊港澳台", "港·澳·台", "港澳台" -> "🌏 港澳台"
            "🏀 体育频道", "🏀体育频道", "体育频道" -> "🏀 体育频道"
            "🎬 影视剧场", "🎬 电影频道", "🎬电影频道", "🎬 影视", "电影频道", "🏛经典剧场", "🏛 经典剧场" -> "🎬 影视剧场"
            GROUP_LOCAL, "☘️地方频道", "地方频道", "⚡ 4K超高清", "⚡ 4K高清" -> GROUP_LOCAL
            else -> {
                if (g.startsWith("☘️") && g.endsWith("频道")) return GROUP_LOCAL
                for (p in PROVINCES) {
                    if (g == "${p}频道" || g == "$p 频道") {
                        return GROUP_LOCAL
                    }
                }
                null
            }
        }
    }

    /** 校验 URL 语义与频道名是否冲突，防止地方台/他台流串台 */
    private fun isUrlConsistentWithChannel(group: String, channelName: String, url: String): Boolean {
        val lowerUrl = url.lowercase()
        if (group == GROUP_CCTV) {
            if (LOCAL_ONLY_DOMAINS.any { lowerUrl.contains(it) }) return false
            val expected = expectedCctvToken(channelName)
            val urlToken = CCTV_URL_TOKEN_REGEX.find(lowerUrl)?.groupValues?.get(1)?.lowercase()
            if (expected != null && urlToken != null) {
                val normUrlToken = if (urlToken == "5plus" || urlToken == "5+") "5p" else urlToken
                if (normUrlToken != expected) return false
            }
        } else if (group == GROUP_SATELLITE) {
            if (lowerUrl.contains("cztvcloud.com/") && !channelName.contains("浙江")) return false
        }
        return true
    }

    private fun expectedCctvToken(name: String): String? {
        val clean = name.uppercase().replace("-", "").replace(" ", "")
        return when {
            clean.startsWith("CCTV4K") -> "4k"
            clean.startsWith("CCTV8K") -> "8k"
            clean.startsWith("CCTV5+") -> "5p"
            else -> Regex("""^CCTV(\d{1,2})$""").find(clean)?.groupValues?.get(1)
        }
    }

    private fun cctvOrderRank(entry: ChannelEntry): Int {
        if (entry.group != GROUP_CCTV) return 0
        val clean = entry.name.uppercase().replace("-", "").replace(" ", "")
        return when {
            clean.startsWith("CCTV4K") -> 0
            clean.startsWith("CCTV8K") -> 1
            clean == "CCTV5+" -> 106
            else -> {
                val num = Regex("""^CCTV(\d{1,2})$""").find(clean)?.groupValues?.get(1)?.toIntOrNull()
                if (num != null) 100 + num * 2 else 200
            }
        }
    }

    private fun normalizeChannelName(rawName: String): String {
        val cleaned = rawName.trim().replace(" [真4K]", "").replace("[真4K]", "").trim()
        val s = CHANNEL_ALIAS[cleaned] ?: cleaned
        CCTV_REGEX.matchEntire(s)?.let { return "CCTV-${it.groupValues[1]}" }
        CETV_REGEX.matchEntire(s)?.let { return "CETV-${it.groupValues[1]}" }
        return s
    }

    private fun buildM3u(entries: List<ChannelEntry>): String {
        val sb = StringBuilder()
        sb.appendLine("""#EXTM3U x-tvg-url="https://cdn.jsdelivr.net/gh/fanmingming/live@main/e.xml"""")
        entries.forEachIndexed { idx, ch ->
            val logoAttr = if (ch.logo.isNotEmpty()) """ tvg-logo="${ch.logo}"""" else ""
            sb.appendLine(
                """#EXTINF:-1 tvg-id="${ch.name}" tvg-name="${ch.name}"$logoAttr tvg-chno="${idx + 1}" group-title="${ch.group}",${ch.name}""",
            )
            for (u in ch.urls) {
                sb.appendLine(u)
            }
        }
        return sb.toString()
    }
}
