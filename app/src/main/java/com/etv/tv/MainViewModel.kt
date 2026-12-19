package com.etv.tv

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.net.toFile
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.JsonSyntaxException
import com.etv.tv.ImageHelper
import com.etv.tv.EtvApplication
import com.etv.tv.R
import com.etv.tv.SP
import com.etv.tv.Utils.getDateFormat
import com.etv.tv.Utils.getUrls
import com.etv.tv.bodyAlias
import com.etv.tv.codeAlias
import com.etv.tv.headerAlias
import com.etv.tv.appVersionCode
import com.etv.tv.data.EPG
import com.etv.tv.data.Global.gson
import com.etv.tv.data.Global.typeEPGMap
import com.etv.tv.data.Global.typeTvList
import com.etv.tv.data.Source
import com.etv.tv.data.SourceType
import com.etv.tv.data.TV
import com.etv.tv.hd.DailyHdSourceUpdater
import com.etv.tv.models.EPGXmlParser
import com.etv.tv.models.Sources
import com.etv.tv.models.TVGroupModel
import com.etv.tv.models.TVListModel
import com.etv.tv.models.TVModel
import com.etv.tv.requests.HttpClient
import com.etv.tv.showToast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream


class MainViewModel : ViewModel() {
    private var timeFormat = if (SP.displaySeconds) "HH:mm:ss" else "HH:mm"

    private lateinit var appDirectory: File
    private lateinit var appContext: Context
    private var dailyUpdateJob: Job? = null
    var listModel: List<TVModel> = emptyList()
    val groupModel = TVGroupModel()
    private var cacheFile: File? = null
    @Volatile
    private var cacheChannels = ""
    @Volatile
    private var channelsRevision = 0
    private var initialized = false

    private lateinit var cacheEPG: File
    private var epgUrl = SP.epg

    private lateinit var imageHelper: ImageHelper

    val sources = Sources()

    private val _channelsOk = MutableLiveData<Boolean>()
    val channelsOk: LiveData<Boolean>
        get() = _channelsOk

    private val _networkQuality = MutableLiveData(NetworkQuality())
    val networkQuality: LiveData<NetworkQuality>
        get() = _networkQuality

    fun updateNetworkQuality(quality: NetworkQuality) {
        if (_networkQuality.value != quality) {
            _networkQuality.postValue(quality)
        }
    }

    fun setDisplaySeconds(displaySeconds: Boolean) {
        timeFormat = if (displaySeconds) "HH:mm:ss" else "HH:mm"
        SP.displaySeconds = displaySeconds
    }

    fun getTime(): String {
        return getDateFormat(timeFormat)
    }

    fun updateEPG() {
        viewModelScope.launch {
            var success = false
            if (!epgUrl.isNullOrEmpty()) {
                success = updateEPG(epgUrl!!)
            }
            if (!success && !SP.epg.isNullOrEmpty()) {
                updateEPG(SP.epg!!)
            }
        }
    }

    fun updateConfig() {
        if (SP.configAutoLoad) {
            SP.configUrl?.let {
                if (it.startsWith("http")) {
                    viewModelScope.launch {
                        Log.i(TAG, "update config url: $it")
                        importFromUrl(it)
                        updateEPG()
                    }
                }
            }
        }
    }

    private fun getCache(): String {
        return if (cacheFile!!.exists()) {
            cacheFile!!.readText()
        } else {
            ""
        }
    }

    fun init(context: Context) {
        val application = context.applicationContext as EtvApplication
        appContext = application
        imageHelper = application.imageHelper

        groupModel.addTVListModel(TVListModel("我的收藏", 0))
        groupModel.addTVListModel(TVListModel("全部频道", 1))

        appDirectory = context.filesDir
        cacheFile = File(appDirectory, CACHE_FILE_NAME)

        // === 版本变更清理：覆盖安装新版本时刷新本地旧缓存 ===
        val currentVersion = context.appVersionCode
        val cachedVersion = SP.lastVersionCode
        val needClearCache = cachedVersion > 0 && cachedVersion < currentVersion
        Log.i(TAG, "init: currentVersion=$currentVersion cachedVersion=$cachedVersion needClearCache=$needClearCache")

        if (needClearCache && cacheFile!!.exists()) {
            Log.i(TAG, "init: 版本变更 → 清除旧缓存 channels.txt，使用内置源")
            cacheFile!!.delete()
        }
        SP.lastVersionCode = currentVersion

        if (!cacheFile!!.exists()) {
            cacheFile!!.createNewFile()
        }

        cacheChannels = getCache()

        if (cacheChannels.isEmpty()) {
            Log.i(TAG, "cacheChannels isEmpty")
            cacheChannels =
                context.resources.openRawResource(DEFAULT_CHANNELS_FILE).bufferedReader()
                    .use { it.readText() }
        }

        Log.i(TAG, "cacheChannels $cacheFile ${cacheChannels.length} bytes")

        try {
            str2Channels(cacheChannels)
        } catch (e: Exception) {
            Log.e(TAG, "init", e)
            cacheFile!!.deleteOnExit()
            R.string.channel_read_error.showToast()
        }

        viewModelScope.launch {
            cacheEPG = File(appDirectory, CACHE_EPG)
            if (!cacheEPG.exists()) {
                cacheEPG.createNewFile()
            } else {
                Log.i(TAG, "cacheEPG exists")
                if (readEPG(cacheEPG.readText())) {
                    Log.i(TAG, "cacheEPG success")
                } else {
                    Log.i(TAG, "cacheEPG failure")
                }
            }
        }

        initialized = true

        _channelsOk.value = true

        startDailyHdUpdater()
    }

    /**
     * 启动后台每日高清源更新调度器：
     * - 首启延迟 30 秒再检查，避开首台起播阶段；
     * - 满 24 小时后在后台低并发探测 >=1080p 国内高清流；
     * - 更新过程绝不重建播放器或重置当前播放频道，不影响观看。
     */
    fun startDailyHdUpdater() {
        dailyUpdateJob?.cancel()
        if (!SP.dailyHdUpdate || !this::appContext.isInitialized) return

        dailyUpdateJob = viewModelScope.launch(Dispatchers.IO) {
            delay(30_000L)
            while (isActive && SP.dailyHdUpdate) {
                if (DailyHdSourceUpdater.isDue()) {
                    val file = cacheFile
                    if (file != null) {
                        val revBefore = channelsRevision
                        val snapshot = cacheChannels
                        try {
                            val outcome = DailyHdSourceUpdater.runOnce(appContext, snapshot, file) {
                                // 若探测期间用户手动切换/导入了新源，则放弃写盘避免覆盖用户配置
                                channelsRevision == revBefore
                            }
                            if (outcome != null) {
                                withContext(Dispatchers.Main) {
                                    if (channelsRevision == revBefore) {
                                        applySilentHdUpdate(outcome)
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "daily HD update skipped: ${e.message}")
                        }
                    }
                }
                delay(60 * 60 * 1000L)
            }
        }
    }

    fun onDailyHdUpdateChanged(enabled: Boolean) {
        SP.dailyHdUpdate = enabled
        if (enabled) {
            startDailyHdUpdater()
        } else {
            dailyUpdateJob?.cancel()
            dailyUpdateJob = null
        }
    }

    /**
     * 无感热合并新增高清 URL：
     * 仅向已有频道的 uris 尾部追加新流，绝不修改当前正在播放的 videoIndex 或触发切台。
     * 新增频道已原子持久化到 channels.txt，将在下次启动时生效。
     */
    private fun applySilentHdUpdate(outcome: DailyHdSourceUpdater.UpdateOutcome) {
        cacheChannels = outcome.mergedM3u
        var hotAppended = 0
        for (tvModel in listModel) {
            val key = tvModel.tv.group to tvModel.tv.name
            val extra = outcome.addedUrlsByChannel[key] ?: continue
            val currentUris = tvModel.tv.uris
            val toAdd = extra.filter { it !in currentUris }
            if (toAdd.isNotEmpty()) {
                tvModel.tv.uris = currentUris + toAdd
                hotAppended += toAdd.size
            }
        }
        Log.i(
            TAG,
            "silent HD update applied: hotAppended=$hotAppended, totalAddedUrls=${outcome.addedUrlCount}, newChannels=${outcome.addedChannelCount}",
        )
    }

    suspend fun readEPG(input: InputStream): Boolean = withContext(Dispatchers.IO) {
        try {
            val res = EPGXmlParser().parse(input)

            withContext(Dispatchers.Main) {
                val e1 = mutableMapOf<String, List<EPG>>()
                val normRegex = Regex("[^a-z0-9]")
                // 候选源里可能同一台有多个别名 → 用 list 收集所有 episode，聚合
                val epgList: MutableList<Pair<String, List<EPG>>> = mutableListOf()
                for ((k, epg) in res) {
                    epgList.add(normRegex.replace(k.lowercase(), "") to epg)
                }
                for (m in listModel) {
                    val name = m.tv.name.ifEmpty { m.tv.title }.lowercase()
                    if (name.isEmpty()) {
                        continue
                    }
                    val nameNorm = normRegex.replace(name, "")

                    // 聚合所有匹配项，而非 find + break
                    val matches = epgList
                        .filter { (n, _) -> nameNorm.contains(n) || n.contains(nameNorm) }
                        .flatMap { (_, epg) -> epg }
                        .distinctBy { it.beginTime to it.title }
                        .sortedBy { it.beginTime }
                    if (matches.isNotEmpty()) {
                        m.setEpg(matches)
                        e1[nameNorm] = matches
                    }
                }
                cacheEPG.writeText(gson.toJson(e1))
            }
            Log.i(TAG, "readEPG success")
            true
        } catch (e: Exception) {
            Log.e(TAG, "readEPG", e)
            false
        }
    }

    private suspend fun readEPG(str: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val res: Map<String, List<EPG>> = gson.fromJson(str, typeEPGMap)

            withContext(Dispatchers.Main) {
                val normRegex = Regex("[^a-z0-9]")
                for (m in listModel) {
                    val name = m.tv.name.ifEmpty { m.tv.title }.lowercase()
                    if (name.isEmpty()) {
                        continue
                    }
                    val nameNorm = normRegex.replace(name, "")

                    val epg = res[nameNorm]
                    if (epg != null) {
                        m.setEpg(epg)
                    }
                }
            }
            Log.i(TAG, "readEPG success")
            true
        } catch (e: Exception) {
            Log.e(TAG, "readEPG", e)
            false
        }
    }

    private suspend fun updateEPG(url: String): Boolean {
        val urls = url.split(",").flatMap { u -> getUrls(u) }

        var success = false
        for (a in urls) {
            Log.i(TAG, "request $a")
            withContext(Dispatchers.IO) {
                try {
                    val request = okhttp3.Request.Builder().url(a).build()
                    val response = HttpClient.okHttpClient.newCall(request).execute()

                    if (response.isSuccessful) {
                        var stream = response.bodyAlias()!!.byteStream()
                        // 自动解压 gzip (Guovin 默认 .epg.gz, 也检查 Content-Encoding)
                        val contentEncoding = response.headerAlias("Content-Encoding", "")
                        val isGzip = a.endsWith(".gz", ignoreCase = true) ||
                                contentEncoding.equals("gzip", ignoreCase = true)
                        if (isGzip) {
                            stream = java.util.zip.GZIPInputStream(stream)
                            Log.i(TAG, "EPG gzip detected, decompressing")
                        }
                        if (readEPG(stream)) {
                            Log.i(TAG, "EPG $a success")
                            success = true
                        }
                    } else {
                        Log.e(TAG, "EPG $a ${response.codeAlias()}")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "EPG $a error: ${e.message}")
                }
            }

            if (success) {
                break
            }
        }

        return success
    }

    private suspend fun importFromUrl(url: String, id: String = "") {
        val urls = getUrls(url).map { Pair(it, url) }

        var err = 0
        var shouldBreak = false
        for ((a, b) in urls) {
            Log.i(TAG, "request $a")
            withContext(Dispatchers.IO) {
                try {
                    val request = okhttp3.Request.Builder().url(a).build()
                    val response = HttpClient.okHttpClient.newCall(request).execute()

                    if (response.isSuccessful) {
                        val str = response.bodyAlias()?.string() ?: ""
                        withContext(Dispatchers.Main) {
                            tryStr2Channels(str, null, b, id)
                        }
                        err = 0
                        shouldBreak = true
                    } else {
                        Log.e(TAG, "Request status ${response.codeAlias()}")
                        err = R.string.channel_status_error
                    }
                } catch (e: JsonSyntaxException) {
                    e.printStackTrace()
                    Log.e(TAG, "JSON Parse Error", e)
                    err = R.string.channel_format_error
                    shouldBreak = true
                } catch (e: NullPointerException) {
                    e.printStackTrace()
                    Log.e(TAG, "Null Pointer Error", e)
                    err = R.string.channel_read_error
                } catch (e: Exception) {
                    e.printStackTrace()
                    Log.e(TAG, "Request error $e")
                    err = R.string.channel_request_error
                }
            }
            if (shouldBreak) break
        }

        if (err != 0) {
            err.showToast()
        }
    }

    fun reset(context: Context) {
        val str = context.resources.openRawResource(DEFAULT_CHANNELS_FILE).bufferedReader()
            .use { it.readText() }

        try {
            if (str2Channels(str)) {
                cacheChannels = str
                channelsRevision++
            }
        } catch (e: Exception) {
            e.printStackTrace()
            R.string.channel_read_error.showToast()
        }
    }

    fun importFromUri(uri: Uri, id: String = "") {
        if (uri.scheme == "file") {
            val file = uri.toFile()
            Log.i(TAG, "file $file")
            val str = if (file.exists()) {
                file.readText()
            } else {
                R.string.file_not_exist.showToast()
                return
            }

            tryStr2Channels(str, file, uri.toString(), id)
        } else {
            viewModelScope.launch {
                importFromUrl(uri.toString(), id)
            }
        }
    }

    fun tryStr2Channels(str: String, file: File?, url: String, id: String = "") {
        try {
            if (str2Channels(str)) {
                Log.i(TAG, "write to cacheFile $cacheFile $str")
                cacheFile!!.writeText(str)
                Log.i(TAG, "cacheFile ${getCache()}")
                cacheChannels = str
                channelsRevision++
                if (url.isNotEmpty()) {
                    SP.configUrl = url
                    val source = Source(
                        id = id,
                        uri = url
                    )
                    sources.addSource(
                        source
                    )
                }
                _channelsOk.value = true
                R.string.channel_import_success.showToast()
                Log.i(TAG, "channel import success")
            } else {
                R.string.channel_import_error.showToast()
                Log.w(TAG, "channel import error")
            }
        } catch (e: Exception) {
            Log.e(TAG, "tryStr2Channels", e)
            file?.deleteOnExit()
            R.string.channel_read_error.showToast()
        }
    }

    private fun str2Channels(str: String): Boolean {
        val string = str
        if (string.isEmpty()) {
            Log.w(TAG, "channels is empty")
            return false
        }

        if (initialized && string == cacheChannels) {
            Log.w(TAG, "same channels")
            return true
        }

        val list: List<TV>

        when (string[0]) {
            '[' -> {
                try {
                    list = gson.fromJson(string, typeTvList)
                    Log.i(TAG, "导入频道 ${list.size} $list")
                } catch (e: Exception) {
                    Log.e(TAG, "str2Channels", e)
                    return false
                }
            }

            '#' -> {
                val lines = string.lines()
                val nameRegex = Regex("""tvg-name="([^"]+)"""")
                val logRegex = Regex("""tvg-logo="([^"]+)"""")
                val numRegex = Regex("""tvg-chno="([^"]+)"""")
                val epgRegex = Regex("""x-tvg-url="([^"]+)"""")
                val groupRegex = Regex("""group-title="([^"]+)"""")

                val l = mutableListOf<TV>()
                val tvMap = mutableMapOf<String, List<TV>>()

                var tv = TV()
                for (line in lines) {
                    val trimmedLine = line.trim()
                    if (trimmedLine.isEmpty()) {
                        continue
                    }
                    if (trimmedLine.startsWith("#EXTM3U")) {
                        epgUrl = epgRegex.find(trimmedLine)?.groupValues?.get(1)?.trim()
                    } else if (trimmedLine.startsWith("#EXTINF")) {
                        val key = tv.group + tv.name
                        if (key.isNotEmpty()) {
                            tvMap[key] =
                                if (!tvMap.containsKey(key)) listOf(tv) else tvMap[key]!! + tv
                        }
                        tv = TV()
                        val info = trimmedLine.split(",")
                        tv.title = info.last().trim()
                        var name = nameRegex.find(info.first())?.groupValues?.get(1)?.trim()
                        tv.name = if (name.isNullOrEmpty()) tv.title else name
                        tv.logo = logRegex.find(info.first())?.groupValues?.get(1)?.trim() ?: ""
                        tv.number =
                            numRegex.find(info.first())?.groupValues?.get(1)?.trim()?.toInt() ?: -1
                        tv.group = normalizeGroup(groupRegex.find(info.first())?.groupValues?.get(1)?.trim() ?: "")
                    } else if (trimmedLine.startsWith("#EXTVLCOPT:http-")) {
                        val keyValue =
                            trimmedLine.substringAfter("#EXTVLCOPT:http-").split("=", limit = 2)
                        if (keyValue.size == 2) {
                            tv.headers = if (tv.headers == null) {
                                mapOf<String, String>(keyValue[0] to keyValue[1])
                            } else {
                                tv.headers!!.toMutableMap().apply {
                                    this[keyValue[0]] = keyValue[1]
                                }
                            }
                        }
                    } else if (!trimmedLine.startsWith("#")) {
                        tv.uris = if (tv.uris.isEmpty()) {
                            listOf(trimmedLine)
                        } else {
                            tv.uris.toMutableList().apply {
                                this.add(trimmedLine)
                            }
                        }
                    }
                }
                val key = tv.group + tv.name
                if (key.isNotEmpty()) {
                    tvMap[key] = if (!tvMap.containsKey(key)) listOf(tv) else tvMap[key]!! + tv
                }
                for ((_, tv) in tvMap) {
                    val uris = tv.map { t -> t.uris }.flatten()
                    val t0 = tv[0]
                    val t1 = TV(
                        -1,
                        t0.name,
                        t0.title,
                        "",
                        t0.logo,
                        "",
                        uris,
                        0,
                        t0.headers,
                        t0.group,
                        SourceType.UNKNOWN,
                        t0.number,
                        emptyList(),
                    )
                    l.add(t1)
                }
                list = l
                Log.i(TAG, "导入频道 ${list.size} $list")
            }

            else -> {
                val lines = string.lines()
                var group = ""
                val l = mutableListOf<TV>()
                val tvMap = mutableMapOf<String, List<String>>()
                for (line in lines) {
                    val trimmedLine = line.trim()
                    if (trimmedLine.isNotEmpty()) {
                        if (trimmedLine.contains("#genre#")) {
                            group = trimmedLine.split(',', limit = 2)[0].trim()
                        } else {
                            if (!trimmedLine.contains(",")) {
                                continue
                            }
                            val arr = trimmedLine.split(',').map { it.trim() }
                            val title = arr.first().trim()
                            val uris = arr.drop(1)

                            val key = group + title
                            if (!tvMap.containsKey(key)) {
                                tvMap[key] = listOf(group)
                            }
                            tvMap[key] = tvMap[key]!! + uris
                        }
                    }
                }
                for ((title, uris) in tvMap) {
                    val channelGroup = uris.first();
                    uris.drop(1);
                    val tv = TV(
                        -1,
                        "",
                        title.removePrefix(channelGroup),
                        "",
                        "",
                        "",
                        uris,
                        0,
                        emptyMap(),
                        channelGroup,
                        SourceType.UNKNOWN,
                        -1,
                        emptyList(),
                    )
                    tv.group = normalizeGroup(channelGroup)

                    l.add(tv)
                }
                list = l
                Log.d(TAG, "导入频道 $list")
                Log.i(TAG, "导入频道 ${list.size}")
            }
        }

        // === 连贯频道号后处理 ===
        // 原始tvg-chno有gap（如CCTV-5+=6插中间，卫视有202这种大数字）→ 全部清空按list顺序重排
        // list排序由finalize_sources.py保证：央视1-18 → CETV19-22 → 卫视23起 → 省市 → 国际
        for (tv in list) tv.number = -1
        var seq = 0
        for (tv in list) {
            seq++
            tv.number = seq
        }
        Log.i(TAG, "频道号连贯: ${list.size}个频道, 号1-$seq")

        groupModel.initTVGroup()

        val map: MutableMap<String, MutableList<TVModel>> = mutableMapOf()
        for (v in list) {
            if (v.group !in map) {
                map[v.group] = mutableListOf()
            }
            map[v.group]?.add(TVModel(v))
        }

        val listModelNew: MutableList<TVModel> = mutableListOf()
        var groupIndex = 2
        var id = 0
        for ((k, v) in map) {
            val listTVModel = TVListModel(k.ifEmpty { "未知" }, groupIndex)
            for ((listIndex, v1) in v.withIndex()) {
                v1.tv.id = id
                v1.setLike(SP.getLike(v1.tv.group, v1.tv.name))
                v1.setGroupIndex(groupIndex)
                v1.listIndex = listIndex
                listTVModel.addTVModel(v1)
                listModelNew.add(v1)
                id++
            }
            groupModel.addTVListModel(listTVModel)
            groupIndex++
        }

        listModel = listModelNew

        // 全部频道
        groupModel.tvGroupValue[1].setTVListModel(listModel)

        if (string != cacheChannels) {
            groupModel.initPosition()
        } else if ((!SP.showAllChannels && groupModel.positionValue == 1) ||
            groupModel.positionValue >= groupModel.tvGroupValue.size
        ) {
            groupModel.initPosition()
        }

        groupModel.setChange()

        // preloadLogo 已关闭 —— 对 3529 台并发 OkHttp 下载 logo 会导致 GC 风暴
        // (堆从 25MB 暴涨到 340MB，5秒内 GC 跑 20+ 次)
        // logo 改为 Glide 按需加载（磁盘缓存 + skipMemoryCache），只加载 RecyclerView 可见的 item
        Log.i(TAG, "channels loaded (${listModel.size}), preloadLogo SKIPPED — GC storm issue")

        return true
    }

    companion object {
        private const val TAG = "MainViewModel"
        const val CACHE_FILE_NAME = "channels.txt"
        const val CACHE_EPG = "epg.xml"
        val DEFAULT_CHANNELS_FILE = R.raw.channels

        /** 候选源原始group-title → 7 大组规范名 */
        private val GROUP_NORMALIZE = mapOf(
            // 4K 超高清（置顶第 1 组）
            "⚡ 4K超高清" to "⚡ 4K超高清",
            "⚡ 4K高清" to "⚡ 4K超高清",
            "4K频道" to "⚡ 4K超高清",
            "4K超高清" to "⚡ 4K超高清",
            // CCTV
            "📺央视频道" to "📺 央视频道",
            "📺央视频道1" to "📺 央视频道",
            "央视频道" to "📺 央视频道",
            "📺 央视频道" to "📺 央视频道",
            // 卫视
            "📡卫视频道" to "📡 卫视频道",
            "卫视频道" to "📡 卫视频道",
            "📡 卫视频道" to "📡 卫视频道",
            // 港澳台
            "🌊港·澳·台" to "🌏 港澳台",
            "🌊港澳台" to "🌏 港澳台",
            "港·澳·台" to "🌏 港澳台",
            "港澳台" to "🌏 港澳台",
            "🌏 港澳台" to "🌏 港澳台",
            // 体育
            "🏀体育频道" to "🏀 体育频道",
            "体育频道" to "🏀 体育频道",
            "🏀 体育频道" to "🏀 体育频道",
            // 影视剧场
            "🎬 影视剧场" to "🎬 影视剧场",
            "🎬电影频道" to "🎬 影视剧场",
            "🎬 电影频道" to "🎬 影视剧场",
            "🎬 影视" to "🎬 影视剧场",
            "电影频道" to "🎬 影视剧场",
            "🏛经典剧场" to "🎬 影视剧场",
            "🏛 经典剧场" to "🎬 影视剧场",
            "🎥 解说频道" to "🎬 影视剧场",
            // 地方频道（合并省市台）
            "🏙️ 地方频道" to "🏙️ 地方频道",
            "☘️地方频道" to "🏙️ 地方频道",
            "地方频道" to "🏙️ 地方频道",
        )

        private fun normalizeGroup(group: String): String {
            val trimmed = group.trim()
            val mapped = GROUP_NORMALIZE[trimmed]
            if (mapped != null) return mapped
            if (trimmed.startsWith("☘️") && trimmed.endsWith("频道")) return "🏙️ 地方频道"
            val provinces = listOf(
                "上海", "云南", "内蒙古", "北京", "吉林", "四川", "天津",
                "宁夏", "安徽", "山东", "山西", "广东", "广西", "新疆", "江苏", "河北", "河南",
                "浙江", "海南", "湖北", "湖南", "甘肃", "福建", "贵州", "辽宁", "重庆", "陕西",
                "青海", "黑龙江"
            )
            for (p in provinces) {
                val name = p + "频道"
                val nameSp = p + " 频道"
                if (trimmed == name || trimmed == nameSp) return "🏙️ 地方频道"
            }
            return trimmed
        }
    }
}