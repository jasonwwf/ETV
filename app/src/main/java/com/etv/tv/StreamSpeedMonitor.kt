package com.etv.tv

import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.util.concurrent.atomic.AtomicLong

/**
 * 轻量级直播流网络质量快照（供右上角信号图标与实时网速展示）。
 */
data class NetworkQuality(
    /** 0=未连接, 1=卡顿/断流(红), 2=缓冲/波动(橙), 3=良好(黄绿), 4=流畅极佳(翠绿) */
    val level: Int = 0,
    /** 常驻显示的网速或切源状态文字，如 "1.2M/s"、"640K/s"、"0K/s"、"切源2/4" */
    val speedText: String = "0K/s",
)

/**
 * 零额外带宽消耗的真实流媒体流量计数器：直接挂载在 Media3 OkHttpDataSource 上。
 */
@OptIn(UnstableApi::class)
object StreamSpeedMonitor : TransferListener {
    private val totalBytes = AtomicLong(0L)
    private val lastTransferTimeMs = AtomicLong(0L)

    override fun onTransferInitializing(
        source: DataSource,
        dataSpec: DataSpec,
        isNetwork: Boolean,
    ) = Unit

    override fun onTransferStart(
        source: DataSource,
        dataSpec: DataSpec,
        isNetwork: Boolean,
    ) = Unit

    override fun onBytesTransferred(
        source: DataSource,
        dataSpec: DataSpec,
        isNetwork: Boolean,
        bytesTransferred: Int,
    ) {
        if (isNetwork && bytesTransferred > 0) {
            totalBytes.addAndGet(bytesTransferred.toLong())
            lastTransferTimeMs.set(SystemClock.elapsedRealtime())
        }
    }

    override fun onTransferEnd(
        source: DataSource,
        dataSpec: DataSpec,
        isNetwork: Boolean,
    ) = Unit

    fun snapshotTotalBytes(): Long = totalBytes.get()

    fun lastTransferElapsedMs(): Long = lastTransferTimeMs.get()

    fun formatSpeed(bytesPerSec: Long): String {
        val b = bytesPerSec.coerceAtLeast(0L)
        return when {
            b >= 1024L * 1024L -> String.format("%.1fM/s", b / (1024.0 * 1024.0))
            b >= 1024L -> "${b / 1024L}K/s"
            else -> "0K/s"
        }
    }
}
