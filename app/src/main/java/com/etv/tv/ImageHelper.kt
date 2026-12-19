package com.etv.tv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.util.Log
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.signature.ObjectKey
import com.etv.tv.requests.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Dispatcher
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit


class ImageHelper(private val context: Context) {
    private val cacheDir = context.cacheDir

    private var dir: File = File(cacheDir, LOGO)
    private val files = ConcurrentHashMap<String, File>()
    private val preloaded = ConcurrentHashMap.newKeySet<String>()

    /** 内置台标索引：精确频道名 -> assets/logos/ 下文件名 */
    private val assetLogos = HashMap<String, String>()
    /** 内置台标归一化索引：去符号大写名 -> assets/logos/ 下文件名 */
    private val assetLogosNorm = HashMap<String, String>()

    init {
        if (!dir.exists()) {
            dir.mkdir()
        }
        dir.listFiles()?.forEach { file ->
            files[file.name] = file
            preloaded.add(file.name)
        }
        loadBuiltInLogoIndex()
    }

    private fun loadBuiltInLogoIndex() {
        try {
            context.assets.open("$ASSET_LOGO_DIR/index.txt").bufferedReader(StandardCharsets.UTF_8)
                .useLines { lines ->
                    lines.forEach { raw ->
                        val line = raw.trim()
                        val eq = line.lastIndexOf('=')
                        if (eq > 0 && eq < line.length - 1) {
                            val name = line.substring(0, eq).trim()
                            val fileName = line.substring(eq + 1).trim()
                            if (name.isNotEmpty() && fileName.isNotEmpty()) {
                                assetLogos[name] = fileName
                                assetLogosNorm.putIfAbsent(normalizeLogoKey(name), fileName)
                            }
                        }
                    }
                }
            Log.i(TAG, "loaded built-in logos: ${assetLogos.size}")
        } catch (e: Exception) {
            Log.w(TAG, "built-in logo index not found: ${e.message}")
        }
    }

    private fun normalizeLogoKey(raw: String): String {
        val cleaned = raw.trim()
            .replace(" [真4K]", "")
            .replace("[真4K]", "")
            .replace("（", "(")
            .replace("）", ")")
            .uppercase()
        return NORM_REGEX.replace(cleaned, "")
    }

    private fun resolveAssetUri(key: String, title: String): String? {
        val candidates = ArrayList<String>(4)
        if (key.isNotEmpty()) candidates.add(key)
        if (title.isNotEmpty() && title != key) candidates.add(title)

        for (c in candidates) {
            val exact = assetLogos[c]
            if (exact != null) return "file:///android_asset/$ASSET_LOGO_DIR/$exact"
            val norm = assetLogosNorm[normalizeLogoKey(c)]
            if (norm != null) return "file:///android_asset/$ASSET_LOGO_DIR/$norm"
        }
        return null
    }

    // 高并发OkHttp客户端：预加载logo专用
    private val preloadClient: okhttp3.OkHttpClient by lazy {
        Dispatcher().apply {
            maxRequests = 60
            maxRequestsPerHost = 30
        }.let { dispatcher ->
            HttpClient.okHttpClient.newBuilder()
                .dispatcher(dispatcher)
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(2, TimeUnit.SECONDS)
                .build()
        }
    }

    private suspend fun downloadImage(url: String, file: File): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                val request = okhttp3.Request.Builder()
                    .url(url)
                    .build()

                preloadClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@withContext false
                    response.bodyAlias()?.byteStream()?.copyTo(file.outputStream())
                    true
                }
            } catch (e: Exception) {
                false
            }
        }
    }

    suspend fun preloadImage(
        key: String,
        urlList: List<String>,
    ) {
        if (key in preloaded || resolveAssetUri(key, "") != null) {
            return
        }

        if (urlList.isEmpty()) {
            return
        }

        for (url in urlList) {
            val file = File(cacheDir, "$LOGO/$key")
            if (downloadImage(url, file)) {
                files[file.name] = file
                preloaded.add(file.name)
                break
            }
        }
    }

    /**
     * 生成统一风格的文字徽章占位图（用于加载中或极少数无现成台标的地方台兜底）。
     */
    fun createChannelBadge(title: String, channelNum: Int): Bitmap {
        val width = 240
        val height = 144
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, width.toFloat(), height.toFloat(),
                Color.parseColor("#2A3B5E"),
                Color.parseColor("#182338"),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRoundRect(RectF(4f, 4f, width - 4f, height - 4f), 20f, 20f, bgPaint)

        val label = buildShortBadgeLabel(title, channelNum)
        val textSize = when {
            label.length <= 2 -> 64f
            label.length == 3 -> 52f
            label.length == 4 -> 44f
            else -> 38f
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E6F0FF")
            this.textSize = textSize
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        val x = width / 2f
        val y = height / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(label, x, y, textPaint)

        return bitmap
    }

    private fun buildShortBadgeLabel(rawTitle: String, channelNum: Int): String {
        val t = rawTitle.trim()
            .replace(Regex("""[（(].*?[）)]"""), "")
            .trim()
        if (t.isEmpty()) return channelNum.toString()

        // 英文/数字台名（如 CCTV-1 / RTHK32）保留最多 6 字符
        if (t.all { it.code < 128 }) {
            return if (t.length <= 6) t else t.take(6)
        }

        // 中文频道提取精炼核心简称，避免在缩略徽章里过长
        var shortName = t
        val suffixes = listOf(
            "新闻综合频道", "新闻综合", "公共频道", "影视频道", "文旅频道", "综合频道",
            "广播电视台", "电视台", "频道",
        )
        for (sfx in suffixes) {
            if (shortName.endsWith(sfx) && shortName.length > sfx.length + 1) {
                shortName = shortName.removeSuffix(sfx)
                break
            }
        }
        return if (shortName.length <= 4) shortName else shortName.take(4)
    }

    /**
     * 加载频道台标：
     * 1. 先清理旧 Glide 请求，防止 RecyclerView 复用串图；
     * 2. 优先加载 APK 内置 assets/logos/ 压缩 WebP（0 外网请求、永不失效）；
     * 3. 其次走本地磁盘缓存或在线 URL，且统一绑定 .placeholder() 与 .error() 徽章，彻底杜绝空白框。
     */
    fun loadImage(
        key: String,
        imageView: androidx.appcompat.widget.AppCompatImageView,
        placeholder: Bitmap,
        url: String,
        title: String = "",
    ) {
        val requestManager = Glide.with(imageView)
        requestManager.clear(imageView)

        val placeholderDrawable = BitmapDrawable(context.resources, placeholder)

        val assetUri = resolveAssetUri(key, title)
        if (assetUri != null) {
            requestManager
                .load(assetUri)
                .placeholder(placeholderDrawable)
                .error(placeholderDrawable)
                .skipMemoryCache(true)
                .diskCacheStrategy(DiskCacheStrategy.NONE)
                .fitCenter()
                .into(imageView)
            return
        }

        val file = files[key]
        if (file != null && file.exists()) {
            requestManager
                .load(file)
                .signature(ObjectKey(file.lastModified()))
                .placeholder(placeholderDrawable)
                .error(placeholderDrawable)
                .skipMemoryCache(true)
                .diskCacheStrategy(DiskCacheStrategy.DATA)
                .fitCenter()
                .into(imageView)
            return
        }

        if (url.isNotEmpty()) {
            requestManager
                .load(url)
                .placeholder(placeholderDrawable)
                .error(placeholderDrawable)
                .skipMemoryCache(true)
                .diskCacheStrategy(DiskCacheStrategy.DATA)
                .fitCenter()
                .into(imageView)
            return
        }

        imageView.setImageDrawable(placeholderDrawable)
    }

    fun clearImage() {
        val dir = File(cacheDir, LOGO)
        if (dir.exists()) {
            dir.deleteRecursively()
        }
        files.clear()
        preloaded.clear()
    }

    companion object {
        const val TAG = "ImageHelper"
        const val LOGO = "logo"
        private const val ASSET_LOGO_DIR = "logos"
        private val NORM_REGEX = Regex("""[\s\-_·•.]+""")
    }
}
