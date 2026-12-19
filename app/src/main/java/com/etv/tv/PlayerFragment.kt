package com.etv.tv

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Player.DISCONTINUITY_REASON_AUTO_TRANSITION
import androidx.media3.common.Player.REPEAT_MODE_ALL
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import com.etv.tv.data.SourceType
import com.etv.tv.databinding.PlayerBinding
import com.etv.tv.models.TVModel


class PlayerFragment : Fragment() {
    private var _binding: PlayerBinding? = null
    private val binding get() = _binding!!

    private var player: ExoPlayer? = null
    private var trackSelector: DefaultTrackSelector? = null

    private var tvModel: TVModel? = null
    private var mainViewModel: MainViewModel? = null
    private val aspectRatio = 16f / 9f

    private val handler = Handler(Looper.myLooper()!!)
    private val delayHideVolume = 2 * 1000L
    private val delayHideSubPanel = 4 * 1000L

    // 实时网速、信号等级评估与缓冲卡死自动快切备用源状态
    private var lastBytesTotal = 0L
    private var lastSampleElapsedMs = 0L
    private val recentBytesWindow = ArrayDeque<Long>()
    private val rebufferTimestamps = ArrayDeque<Long>()
    private var bufferingSeconds = 0
    private var stablePlaySeconds = 0
    private var hasStartedPlayingCurrent = false
    private var hasPlaybackError = false
    private var currentChannelId = -1
    private var autoSwitchCount = 0
    private var switchHintText = ""
    private var switchHintUntilMs = 0L

    // 所有检测到的字幕轨 (tracks.groups 里的 groupIdx)
    private var subtitleGroups: MutableList<Int> = mutableListOf()
    private var currentSubtitleIndex: Int = -1  // 在 subtitleGroups 里的位置，-1=off

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = PlayerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        mainViewModel = ViewModelProvider(requireActivity())[MainViewModel::class.java]
        updatePlayer()
        setupSubtitlePanel()
        (activity as MainActivity).ready(TAG)
    }

    @OptIn(UnstableApi::class)
    fun updatePlayer() {
        if (context == null) { Log.e(TAG, "context == null"); return }
        val ctx = requireContext()
        val playerView = binding.playerView

        val renderersFactory = DefaultRenderersFactory(ctx).apply {
            setMediaCodecSelector(PlayerMediaCodecSelector())
            setExtensionRendererMode(
                if (SP.softDecode) DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                else DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
            )
        }

        trackSelector = DefaultTrackSelector(ctx)

        if (player != null) player?.release()

        player = ExoPlayer.Builder(ctx)
            .setRenderersFactory(renderersFactory)
            .setTrackSelector(trackSelector!!)
            .build()

        player?.repeatMode = REPEAT_MODE_ALL
        player?.playWhenReady = true

        player?.addListener(object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                val ratio = playerView.measuredWidth.div(playerView.measuredHeight)
                val layoutParams = playerView.layoutParams
                if (ratio < aspectRatio) {
                    layoutParams?.height =
                        (playerView.measuredWidth.div(aspectRatio)).toInt()
                    playerView.layoutParams = layoutParams
                } else if (ratio > aspectRatio) {
                    layoutParams?.width =
                        (playerView.measuredHeight.times(aspectRatio)).toInt()
                    playerView.layoutParams = layoutParams
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                super.onPlaybackStateChanged(playbackState)
                if (playbackState == Player.STATE_BUFFERING && hasStartedPlayingCurrent) {
                    rebufferTimestamps.addLast(SystemClock.elapsedRealtime())
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                super.onIsPlayingChanged(isPlaying)
                if (tvModel == null) return
                val tv = tvModel!!
                if (isPlaying) {
                    hasStartedPlayingCurrent = true
                    hasPlaybackError = false
                    bufferingSeconds = 0
                    tv.confirmSourceType()
                    tv.confirmVideoIndex()
                    tv.setErrInfo("")
                    tv.retryTimes = 0
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                super.onTracksChanged(tracks)
                scanSubtitleTracks(tracks)
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (reason == DISCONTINUITY_REASON_AUTO_TRANSITION) {
                    (activity as MainActivity).onPlayEnd()
                }
                super.onPositionDiscontinuity(oldPosition, newPosition, reason)
            }

            override fun onPlayerError(error: PlaybackException) {
                super.onPlayerError(error)
                if (tvModel == null) return
                val tv = tvModel!!
                if (tv.retryTimes < tv.retryMaxTimes) {
                    var last = true
                    if (tv.getSourceTypeDefault() == SourceType.UNKNOWN) {
                        last = tv.nextSourceType()
                    }
                    tv.setReady(true)
                    if (last) { tv.retryTimes++ }
                } else {
                    if (!trySwitchNextSource(tv, "播放出错")) {
                        hasPlaybackError = true
                        mainViewModel?.updateNetworkQuality(NetworkQuality(level = 1, speedText = "0K/s"))
                        tv.setErrInfo(R.string.play_error.getString())
                    }
                }
            }
        })

        playerView.player = player
        tvModel?.let { play(it) }
    }

    // ========== 字幕 ==========

    private fun setupSubtitlePanel() {
        val b = _binding ?: return
        b.subtitleToggle.setOnClickListener {
            toggleSubtitle(); showSubtitlePanel()
        }
        b.subtitleTrackUp.setOnClickListener {
            selectPrevTrack(); showSubtitlePanel()
        }
        b.subtitleTrackDown.setOnClickListener {
            selectNextTrack(); showSubtitlePanel()
        }
    }

    private fun scanSubtitleTracks(tracks: Tracks) {
        subtitleGroups.clear()
        for (groupIdx in tracks.groups.indices) {
            val group = tracks.groups[groupIdx]
            if (group.type == C.TRACK_TYPE_TEXT && group.isSupported) {
                subtitleGroups.add(groupIdx)
                val fmt = group.mediaTrackGroup.getFormat(0)
                val lang = fmt?.language ?: "?"
                val label = fmt?.label ?: lang
                Log.i(TAG, "字幕轨 [${subtitleGroups.size - 1}] groupIdx=$groupIdx lang=$lang label=$label")
            }
        }
        Log.i(TAG, "字幕轨总数：${subtitleGroups.size}")
        currentSubtitleIndex = -1
        updateSubtitleUI()
        applySubtitlePref()
    }

    fun applySubtitlePref() {
        if (!SP.subtitle) { setSubtitleOff(); return }
        val trackIndex = SP.subtitleTrack
        when {
            trackIndex in subtitleGroups.indices -> applyTrack(trackIndex)
            trackIndex == -1 -> {
                val auto = autoPickTrack()
                if (auto >= 0) applyTrack(auto) else setSubtitleOff()
            }
            else -> {
                if (subtitleGroups.isNotEmpty()) applyTrack(0) else setSubtitleOff()
            }
        }
    }

    private fun autoPickTrack(): Int {
        if (subtitleGroups.isEmpty()) return -1
        val tracks = player?.currentTracks ?: return 0
        for ((i, groupIdx) in subtitleGroups.withIndex()) {
            val l = (tracks.groups[groupIdx].mediaTrackGroup.getFormat(0)?.language ?: "").lowercase()
            if (l.startsWith("zh")) return i
        }
        for ((i, groupIdx) in subtitleGroups.withIndex()) {
            val l = (tracks.groups[groupIdx].mediaTrackGroup.getFormat(0)?.language ?: "").lowercase()
            if (l.startsWith("en")) return i
        }
        return 0
    }

    private fun toggleSubtitle() {
        if (currentSubtitleIndex >= 0) setSubtitleOff()
        else {
            val auto = autoPickTrack()
            if (auto >= 0) applyTrack(auto)
        }
    }

    @OptIn(UnstableApi::class)
    fun setSubtitleOff() {
        currentSubtitleIndex = -1
        val builder = DefaultTrackSelector.Parameters.Builder(requireContext())
        builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        trackSelector?.parameters = builder.build()
        SP.subtitle = false
        updateSubtitleUI()
    }

    @OptIn(UnstableApi::class)
    private fun applyTrack(indexInList: Int) {
        if (indexInList !in subtitleGroups.indices) return
        currentSubtitleIndex = indexInList

        val groupIdx = subtitleGroups[indexInList]
        val tracks = player?.currentTracks ?: return
        val group = tracks.groups[groupIdx]
        val mediaGroup = group.mediaTrackGroup

        val builder = DefaultTrackSelector.Parameters.Builder(requireContext())
        builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
        builder.addOverride(TrackSelectionOverride(mediaGroup, 0))
        trackSelector?.parameters = builder.build()

        SP.subtitle = true
        SP.subtitleTrack = indexInList
        updateSubtitleUI()
    }

    private fun selectNextTrack() {
        if (subtitleGroups.isEmpty()) return
        val next = if (currentSubtitleIndex < 0) 0
                   else (currentSubtitleIndex + 1) % subtitleGroups.size
        applyTrack(next)
    }

    private fun selectPrevTrack() {
        if (subtitleGroups.isEmpty()) return
        val next = if (currentSubtitleIndex < 0) subtitleGroups.size - 1
                   else (currentSubtitleIndex - 1 + subtitleGroups.size) % subtitleGroups.size
        applyTrack(next)
    }

    private fun trackDisplayName(indexInList: Int): String {
        val tracks = player?.currentTracks ?: return "?"
        val groupIdx = subtitleGroups[indexInList]
        val fmt = tracks.groups[groupIdx].mediaTrackGroup.getFormat(0)
        val lang = fmt?.language ?: ""
        val label = fmt?.label ?: ""
        return when {
            !label.isNullOrBlank() -> label
            !lang.isNullOrBlank() -> lang
            else -> "字幕$groupIdx"
        }
    }

    private fun updateSubtitleUI() {
        val ctx = context ?: return
        val b = _binding ?: return
        val status = b.subtitleStatus
        val trackLabel = b.subtitleTrackLabel

        if (currentSubtitleIndex >= 0) {
            status.text = "ON"
            status.setTextColor(ContextCompat.getColor(ctx, android.R.color.holo_green_light))
            trackLabel.text = "${currentSubtitleIndex + 1}/${subtitleGroups.size}\n${trackDisplayName(currentSubtitleIndex)}"
        } else {
            status.text = if (subtitleGroups.isEmpty()) "无轨" else "OFF"
            status.setTextColor(ContextCompat.getColor(ctx, android.R.color.darker_gray))
            trackLabel.text = if (subtitleGroups.isEmpty()) "无字幕" else "${subtitleGroups.size}轨可用"
        }
    }

    private val hideSubtitlePanelRunnable = Runnable {
        _binding?.subtitlePanel?.visibility = View.GONE
    }

    private fun showSubtitlePanel() {
        val b = _binding ?: return
        handler.removeCallbacks(hideSubtitlePanelRunnable)
        b.subtitlePanel.visibility = View.VISIBLE
        handler.postDelayed(hideSubtitlePanelRunnable, delayHideSubPanel)
    }

    fun onSubtitleKey() { showSubtitlePanel(); toggleSubtitle() }
    fun onSubtitleNextTrack() { showSubtitlePanel(); selectNextTrack() }
    fun onSubtitlePrevTrack() { showSubtitlePanel(); selectPrevTrack() }

    // ========== 播放与网络质量监测 ==========

    private fun trySwitchNextSource(tv: TVModel, reason: String): Boolean {
        val total = tv.tv.uris.size
        if (total <= 1 || autoSwitchCount >= total - 1) {
            return false
        }
        autoSwitchCount++
        tv.nextVideo()
        tv.retryTimes = 0
        bufferingSeconds = 0
        val idx = tv.videoIndexValue + 1
        switchHintText = "切源$idx/$total"
        switchHintUntilMs = SystemClock.elapsedRealtime() + SWITCH_HINT_DURATION_MS
        Log.i(TAG, "${tv.tv.title} $reason -> 自动切备用源 $idx/$total")
        mainViewModel?.updateNetworkQuality(NetworkQuality(level = 2, speedText = switchHintText))
        tv.setReady(true)
        return true
    }

    private val qualityMonitorRunnable = object : Runnable {
        override fun run() {
            sampleNetworkQuality()
            handler.postDelayed(this, QUALITY_SAMPLE_INTERVAL_MS)
        }
    }

    private fun startQualityMonitor() {
        handler.removeCallbacks(qualityMonitorRunnable)
        lastBytesTotal = StreamSpeedMonitor.snapshotTotalBytes()
        lastSampleElapsedMs = SystemClock.elapsedRealtime()
        handler.postDelayed(qualityMonitorRunnable, QUALITY_SAMPLE_INTERVAL_MS)
    }

    private fun stopQualityMonitor() {
        handler.removeCallbacks(qualityMonitorRunnable)
    }

    private fun sampleNetworkQuality() {
        val p = player ?: return
        val now = SystemClock.elapsedRealtime()
        val curTotal = StreamSpeedMonitor.snapshotTotalBytes()
        val elapsedMs = (now - lastSampleElapsedMs).coerceAtLeast(1L)
        val deltaBytes = (curTotal - lastBytesTotal).coerceAtLeast(0L)
        lastBytesTotal = curTotal
        lastSampleElapsedMs = now

        val instantBps = deltaBytes * 1000L / elapsedMs
        recentBytesWindow.addLast(instantBps)
        while (recentBytesWindow.size > SPEED_WINDOW_SECONDS) {
            recentBytesWindow.removeFirst()
        }
        val avgBps = if (recentBytesWindow.isEmpty()) 0L else recentBytesWindow.sum() / recentBytesWindow.size

        // 清理 30 秒前的二次卡顿记录
        while (rebufferTimestamps.isNotEmpty() && now - rebufferTimestamps.first() > REBUFFER_WINDOW_MS) {
            rebufferTimestamps.removeFirst()
        }

        val state = p.playbackState
        val isPlaying = p.isPlaying

        if (state == Player.STATE_BUFFERING) {
            bufferingSeconds++
            stablePlaySeconds = 0
            // 连续缓冲超过 8 秒自动快切该频道下一条备用线路
            val tv = tvModel
            if (tv != null && bufferingSeconds >= BUFFER_SWITCH_TIMEOUT_SEC) {
                if (trySwitchNextSource(tv, "缓冲超时${bufferingSeconds}s")) {
                    return
                }
            }
        } else if (state == Player.STATE_READY && isPlaying) {
            bufferingSeconds = 0
            stablePlaySeconds++
            if (stablePlaySeconds >= 15) {
                autoSwitchCount = 0
            }
        } else {
            bufferingSeconds = 0
            stablePlaySeconds = 0
        }

        // 切源提示期优先展示 "切源2/4"
        if (now < switchHintUntilMs && switchHintText.isNotEmpty()) {
            mainViewModel?.updateNetworkQuality(NetworkQuality(level = 2, speedText = switchHintText))
            return
        }

        val sinceLastDataMs = now - StreamSpeedMonitor.lastTransferElapsedMs()

        val quality = when {
            hasPlaybackError || state == Player.STATE_IDLE || state == Player.STATE_ENDED -> {
                NetworkQuality(level = 1, speedText = "0K/s")
            }

            state == Player.STATE_BUFFERING -> {
                // 缓冲中：若超 2 秒无字节则如实掉回 0K/s；否则展示正在拉流的实时速率
                val displayBps = if (sinceLastDataMs > 2000L) 0L else maxOf(instantBps, avgBps)
                val level = if (bufferingSeconds >= 5 && displayBps < 30L * 1024L) 1 else 2
                NetworkQuality(level = level, speedText = StreamSpeedMonitor.formatSpeed(displayBps))
            }

            state == Player.STATE_READY && isPlaying -> {
                val bufferAheadMs = (p.bufferedPosition - p.currentPosition).coerceAtLeast(0L)
                val rebuffers = rebufferTimestamps.size
                val displayBps = if (sinceLastDataMs > 6000L) 0L else avgBps
                val level = when {
                    rebuffers >= 3 -> 2
                    avgBps >= 450L * 1024L || (bufferAheadMs >= 4000L && rebuffers == 0) -> 4
                    avgBps >= 180L * 1024L || bufferAheadMs >= 2000L -> 3
                    else -> 2
                }
                NetworkQuality(level = level, speedText = StreamSpeedMonitor.formatSpeed(displayBps))
            }

            else -> {
                NetworkQuality(level = 2, speedText = StreamSpeedMonitor.formatSpeed(avgBps))
            }
        }

        mainViewModel?.updateNetworkQuality(quality)
    }

    @OptIn(UnstableApi::class)
    fun play(tvModel: TVModel) {
        this.tvModel = tvModel
        subtitleGroups.clear()
        currentSubtitleIndex = -1

        if (tvModel.tv.id != currentChannelId) {
            currentChannelId = tvModel.tv.id
            autoSwitchCount = 0
            switchHintText = ""
            switchHintUntilMs = 0L
        }
        bufferingSeconds = 0
        stablePlaySeconds = 0
        hasStartedPlayingCurrent = false
        hasPlaybackError = false
        rebufferTimestamps.clear()
        recentBytesWindow.clear()
        lastBytesTotal = StreamSpeedMonitor.snapshotTotalBytes()
        lastSampleElapsedMs = SystemClock.elapsedRealtime()

        val now = SystemClock.elapsedRealtime()
        if (now < switchHintUntilMs && switchHintText.isNotEmpty()) {
            mainViewModel?.updateNetworkQuality(NetworkQuality(level = 2, speedText = switchHintText))
        } else {
            mainViewModel?.updateNetworkQuality(NetworkQuality(level = 2, speedText = "0K/s"))
        }

        player?.run {
            tvModel.getVideoUrl() ?: return

            while (true) {
                val last = tvModel.isLastVideo()
                val mediaItem = tvModel.getMediaItem()
                if (mediaItem == null) {
                    if (last) { tvModel.setErrInfo(R.string.play_error.getString()); break }
                    tvModel.nextVideo()
                    continue
                }
                val mediaSource = tvModel.getMediaSource()
                if (mediaSource != null) setMediaSource(mediaSource) else setMediaItem(mediaItem)
                prepare()
                break
            }
        }
    }

    @OptIn(UnstableApi::class)
    class PlayerMediaCodecSelector : MediaCodecSelector {
        override fun getDecoderInfos(
            mimeType: String,
            requiresSecureDecoder: Boolean,
            requiresTunnelingDecoder: Boolean
        ): MutableList<androidx.media3.exoplayer.mediacodec.MediaCodecInfo> {
            val infos = MediaCodecUtil.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
            if (mimeType == MimeTypes.VIDEO_H265 && !requiresSecureDecoder && !requiresTunnelingDecoder) {
                infos.find { it.name == "c2.android.hevc.decoder" }?.let { return mutableListOf(it) }
            }
            return infos
        }
    }

    fun showVolume(visibility: Int) {
        val b = _binding ?: return
        b.icon.visibility = visibility
        b.volume.visibility = visibility
        hideVolume()
    }
    fun setVolumeMax(volume: Int) { _binding?.volume?.max = volume }
    fun setVolume(progress: Int, volume: Boolean = false) {
        val context = context ?: return
        val b = _binding ?: return
        b.volume.progress = progress
        b.icon.setImageDrawable(
            ContextCompat.getDrawable(context,
                if (volume) { if (progress > 0) R.drawable.volume_up_24px else R.drawable.volume_off_24px }
                else R.drawable.light_mode_24px
            )
        )
    }
    fun hideVolume() {
        handler.removeCallbacks(hideVolumeRunnable)
        handler.postDelayed(hideVolumeRunnable, delayHideVolume)
    }
    fun hideVolumeNow() {
        handler.removeCallbacks(hideVolumeRunnable)
        handler.postDelayed(hideVolumeRunnable, 0)
    }
    private val hideVolumeRunnable = Runnable {
        _binding?.let {
            it.icon.visibility = View.GONE
            it.volume.visibility = View.GONE
        }
    }

    override fun onResume() {
        super.onResume()
        if (player?.isPlaying == false) { player?.prepare(); player?.play() }
        startQualityMonitor()
    }
    override fun onPause() {
        super.onPause()
        stopQualityMonitor()
        if (player?.isPlaying == true) player?.stop()
    }
    override fun onDestroy() {
        super.onDestroy()
        stopQualityMonitor()
        player?.release()
    }
    override fun onDestroyView() {
        super.onDestroyView()
        stopQualityMonitor()
        _binding = null
    }

    companion object {
        private const val TAG = "PlayerFragment"
        private const val QUALITY_SAMPLE_INTERVAL_MS = 1000L
        private const val SPEED_WINDOW_SECONDS = 4
        private const val REBUFFER_WINDOW_MS = 30_000L
        private const val BUFFER_SWITCH_TIMEOUT_SEC = 8
        private const val SWITCH_HINT_DURATION_MS = 2500L
    }
}
