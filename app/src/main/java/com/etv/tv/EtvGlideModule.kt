package com.etv.tv

import android.content.Context
import com.bumptech.glide.GlideBuilder
import com.bumptech.glide.annotation.GlideModule
import com.bumptech.glide.module.AppGlideModule
import com.bumptech.glide.load.engine.cache.LruResourceCache

/**
 * Glide 全局配置 —— 强制极小内存缓存。
 *
 * 默认 Glide LRU = App heap 的 25%，手机 512MB 堆时就是 128MB。
 * 3200 台 logo 就算只 decode 一份全进 LRU，加播放器的视频 decode buffer，
 * 加上 RecyclerView placeholder bitmap → 必 OOM。
 *
 * 这里硬限：heap≤512MB 手机 → 16MB；更大堆电视 → 32MB。
 * logo 都是 120×100px ≈ 48KB，16MB 可放 340 份，远超过 RecyclerView 滑动缓冲需求。
 */
@GlideModule
class EtvGlideModule : AppGlideModule() {
    override fun applyOptions(context: Context, builder: GlideBuilder) {
        val maxMemory = (Runtime.getRuntime().maxMemory() / 1024 / 1024).toInt()
        val cacheMB = if (maxMemory <= 512) 16 else 32
        builder.setMemoryCache(LruResourceCache((cacheMB * 1024 * 1024).toLong()))
        android.util.Log.d(TAG, "Glide memory cache limited to ${cacheMB}MB (heap=${maxMemory}MB)")
    }

    override fun isManifestParsingEnabled() = false

    companion object {
        private const val TAG = "EtvGlide"
    }
}
