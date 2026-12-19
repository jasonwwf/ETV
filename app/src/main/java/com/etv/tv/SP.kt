package com.etv.tv


import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.etv.tv.data.Global.gson
import com.etv.tv.data.Global.typeSourceList
import com.etv.tv.data.Source

object SP {
    private const val TAG = "SP"

    // If Change channel with up and down in reversed order or not
    private const val KEY_CHANNEL_REVERSAL = "channel_reversal"

    // If use channel num to select channel or not
    private const val KEY_CHANNEL_NUM = "channel_num"

    private const val KEY_TIME = "time"

    // If start app on device boot or not
    private const val KEY_BOOT_STARTUP = "boot_startup"

    // Position in list of the selected channel item
    private const val KEY_POSITION = "position"

    private const val KEY_POSITION_GROUP = "position_group"

    private const val KEY_POSITION_SUB = "position_sub"

    private const val KEY_REPEAT_INFO = "repeat_info"

    private const val KEY_CONFIG_URL = "config"

    private const val KEY_CONFIG_AUTO_LOAD = "config_auto_load"

    private const val KEY_CHANNEL = "channel"

    private const val KEY_DEFAULT_LIKE = "default_like"

    private const val KEY_DISPLAY_SECONDS = "display_seconds"

    private const val KEY_SHOW_ALL_CHANNELS = "show_all_channels"

    private const val KEY_COMPACT_MENU = "compact_menu"

    private const val KEY_LIKE = "like"

    private const val KEY_PROXY = "proxy"

    private const val KEY_EPG = "epg"

    private const val KEY_SOURCES = "sources"

    private const val KEY_SOFT_DECODE = "soft_decode"

    private const val KEY_SUBTITLE = "subtitle"

    // 0=off, -1=auto(native), -2=all, >=0=tracIndex
    private const val KEY_SUBTITLE_TRACK = "subtitle_track"

    // 记录上次本地版本号，用于在覆盖安装后刷新内置频道缓存
    private const val KEY_LAST_VERSION_CODE = "last_version_code"

    // 每日后台无感更新高清源开关与上次更新时间
    private const val KEY_DAILY_HD_UPDATE = "daily_hd_update"
    private const val KEY_LAST_DAILY_HD_UPDATE = "last_daily_hd_update"

    const val DEFAULT_CHANNEL_REVERSAL = false
    const val DEFAULT_CHANNEL_NUM = true   // 默认打开频道号
    const val DEFAULT_TIME = true
    const val DEFAULT_BOOT_STARTUP = false
    const val DEFAULT_DAILY_HD_UPDATE = true
    const val DEFAULT_CONFIG_URL = ""
    const val DEFAULT_PROXY = ""
    const val DEFAULT_EPG =
        "https://cdn.jsdelivr.net/gh/fanmingming/live@main/e.xml,https://cdn.jsdelivr.net/gh/Guovin/iptv-api@gd/output/epg/epg.gz,https://live.zbds.top/e.xml"
    const val DEFAULT_CHANNEL = 0
    const val DEFAULT_SHOW_ALL_CHANNELS = false
    const val DEFAULT_COMPACT_MENU = true
    const val DEFAULT_DISPLAY_SECONDS = true
    const val DEFAULT_SOFT_DECODE = false

    // 字幕默认
    const val DEFAULT_SUBTITLE = true
    const val DEFAULT_SUBTITLE_TRACK = -1  // -1=auto选原生字幕轨

    // 0 favorite; 1 all; 2 first real group (📺 央视频道，首位为 CCTV4K)
    const val DEFAULT_POSITION_GROUP = 2
    const val DEFAULT_POSITION = 0
    const val DEFAULT_REPEAT_INFO = true
    const val DEFAULT_CONFIG_AUTO_LOAD = false
    var DEFAULT_SOURCES = ""

    private lateinit var sp: SharedPreferences

    /**
     * The method must be invoked as early as possible(At least before using the keys)
     */
    fun init(context: Context) {
        sp = context.getSharedPreferences(
            context.getString(R.string.app_name),
            Context.MODE_PRIVATE
        )

        context.resources.openRawResource(R.raw.sources).bufferedReader()
            .use {
                val str = it.readText()
                if (str.isNotEmpty()) {
                    DEFAULT_SOURCES = gson.toJson(
                        str.trim().split("\n")
                            .map { it.trim() }
                            .filter { it.isNotBlank() && !it.startsWith("#") }
                            .map { i ->
                                Source(
                                    uri = i
                                )
                            }, typeSourceList
                    ) ?: ""
                }
            }

        Log.i(TAG, "group position $positionGroup")
        Log.i(TAG, "list position $position")
        Log.i(TAG, "default channel $channel")
        Log.i(TAG, "proxy $proxy")
    }

    var channelReversal: Boolean
        get() = sp.getBoolean(KEY_CHANNEL_REVERSAL, DEFAULT_CHANNEL_REVERSAL)
        set(value) = sp.edit().putBoolean(KEY_CHANNEL_REVERSAL, value).apply()

    var channelNum: Boolean
        get() = sp.getBoolean(KEY_CHANNEL_NUM, DEFAULT_CHANNEL_NUM)
        set(value) = sp.edit().putBoolean(KEY_CHANNEL_NUM, value).apply()

    var time: Boolean
        get() = sp.getBoolean(KEY_TIME, DEFAULT_TIME)
        set(value) = sp.edit().putBoolean(KEY_TIME, value).apply()

    var bootStartup: Boolean
        get() = sp.getBoolean(KEY_BOOT_STARTUP, DEFAULT_BOOT_STARTUP)
        set(value) = sp.edit().putBoolean(KEY_BOOT_STARTUP, value).apply()

    var positionGroup: Int
        get() = sp.getInt(KEY_POSITION_GROUP, DEFAULT_POSITION_GROUP)
        set(value) = sp.edit().putInt(KEY_POSITION_GROUP, value).apply()

    var position: Int
        get() = sp.getInt(KEY_POSITION, DEFAULT_POSITION)
        set(value) = sp.edit().putInt(KEY_POSITION, value).apply()

    var positionSub: Int
        get() = sp.getInt(KEY_POSITION_SUB, 0)
        set(value) = sp.edit().putInt(KEY_POSITION_SUB, value).apply()

    var repeatInfo: Boolean
        get() = sp.getBoolean(KEY_REPEAT_INFO, DEFAULT_REPEAT_INFO)
        set(value) = sp.edit().putBoolean(KEY_REPEAT_INFO, value).apply()

    var configUrl: String?
        get() = sp.getString(KEY_CONFIG_URL, DEFAULT_CONFIG_URL)
        set(value) = sp.edit().putString(KEY_CONFIG_URL, value).apply()

    var configAutoLoad: Boolean
        get() = sp.getBoolean(KEY_CONFIG_AUTO_LOAD, DEFAULT_CONFIG_AUTO_LOAD)
        set(value) = sp.edit().putBoolean(KEY_CONFIG_AUTO_LOAD, value).apply()

    var channel: Int
        get() = sp.getInt(KEY_CHANNEL, DEFAULT_CHANNEL)
        set(value) = sp.edit().putInt(KEY_CHANNEL, value).apply()

    var compactMenu: Boolean
        get() = sp.getBoolean(KEY_COMPACT_MENU, DEFAULT_COMPACT_MENU)
        set(value) = sp.edit().putBoolean(KEY_COMPACT_MENU, value).apply()

    var showAllChannels: Boolean
        get() = sp.getBoolean(KEY_SHOW_ALL_CHANNELS, DEFAULT_SHOW_ALL_CHANNELS)
        set(value) = sp.edit().putBoolean(KEY_SHOW_ALL_CHANNELS, value).apply()

    var defaultLike: Boolean
        get() = sp.getBoolean(KEY_DEFAULT_LIKE, false)
        set(value) = sp.edit().putBoolean(KEY_DEFAULT_LIKE, value).apply()

    var displaySeconds: Boolean
        get() = sp.getBoolean(KEY_DISPLAY_SECONDS, DEFAULT_DISPLAY_SECONDS)
        set(value) = sp.edit().putBoolean(KEY_DISPLAY_SECONDS, value).apply()

    var softDecode: Boolean
        get() = sp.getBoolean(KEY_SOFT_DECODE, DEFAULT_SOFT_DECODE)
        set(value) = sp.edit().putBoolean(KEY_SOFT_DECODE, value).apply()

    /** 收藏 key：用 "group||name" 而非 id，避免换源后频道 ID 重排导致收藏错乱 */
    private fun favKey(group: String, name: String): String = "${group}||${name}"

    fun getLike(group: String, name: String): Boolean {
        val stringSet = sp.getStringSet(KEY_LIKE, emptySet())
        val key = favKey(group, name)
        if (stringSet?.contains(key) == true) return true
        // Migration: 老版本存的是纯数字 ID (Int.toString())，回退匹配
        // 老收藏在换源后大概率已失效，但至少不崩溃
        return false
    }

    fun setLike(group: String, name: String, liked: Boolean) {
        val stringSet = sp.getStringSet(KEY_LIKE, emptySet())?.toMutableSet() ?: mutableSetOf()
        val key = favKey(group, name)
        if (liked) {
            stringSet.add(key)
        } else {
            stringSet.remove(key)
            // 同时清理可能遗留的老格式 key
            stringSet.removeIf { !it.contains("||") }
        }
        sp.edit().putStringSet(KEY_LIKE, stringSet).apply()
    }

    fun getLikeSet(): Set<String> {
        return sp.getStringSet(KEY_LIKE, emptySet()) ?: emptySet()
    }

    fun deleteLike() {
        sp.edit().remove(KEY_LIKE).apply()
    }

    var proxy: String?
        get() = sp.getString(KEY_PROXY, DEFAULT_PROXY)
        set(value) = sp.edit().putString(KEY_PROXY, value).apply()

    var epg: String?
        get() = sp.getString(KEY_EPG, DEFAULT_EPG)
        set(value) = sp.edit().putString(KEY_EPG, value).apply()

    var sources: String?
        get() = sp.getString(KEY_SOURCES, DEFAULT_SOURCES)
        set(value) = sp.edit().putString(KEY_SOURCES, value).apply()

    var subtitle: Boolean
        get() = sp.getBoolean(KEY_SUBTITLE, DEFAULT_SUBTITLE)
        set(value) = sp.edit().putBoolean(KEY_SUBTITLE, value).apply()

    // -1=auto (prefer native), >=0=selected track index
    var subtitleTrack: Int
        get() = sp.getInt(KEY_SUBTITLE_TRACK, DEFAULT_SUBTITLE_TRACK)
        set(value) = sp.edit().putInt(KEY_SUBTITLE_TRACK, value).apply()

    var lastVersionCode: Long
        get() = sp.getLong(KEY_LAST_VERSION_CODE, 0L)
        set(value) = sp.edit().putLong(KEY_LAST_VERSION_CODE, value).apply()

    var dailyHdUpdate: Boolean
        get() = sp.getBoolean(KEY_DAILY_HD_UPDATE, DEFAULT_DAILY_HD_UPDATE)
        set(value) = sp.edit().putBoolean(KEY_DAILY_HD_UPDATE, value).apply()

    var lastDailyHdUpdate: Long
        get() = sp.getLong(KEY_LAST_DAILY_HD_UPDATE, 0L)
        set(value) = sp.edit().putLong(KEY_LAST_DAILY_HD_UPDATE, value).apply()
}