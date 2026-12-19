package com.etv.tv

import android.content.res.Resources
import android.util.TypedValue
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Utils {
    const val TAG = "Utils"

    fun getDateFormat(format: String): String {
        return SimpleDateFormat(
            format,
            Locale.CHINA
        ).format(Date(System.currentTimeMillis()))
    }

    fun getDateFormat(format: String, seconds: Int): String {
        return SimpleDateFormat(
            format,
            Locale.CHINA
        ).format(Date(seconds * 1000L))
    }

    fun getDateTimestamp(): Long {
        return System.currentTimeMillis() / 1000
    }

    fun dpToPx(dp: Float): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, dp, Resources.getSystem().displayMetrics
        ).toInt()
    }

    fun dpToPx(dp: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, dp.toFloat(), Resources.getSystem().displayMetrics
        ).toInt()
    }

    fun formatUrl(url: String): String {
        if (url.startsWith("http://") || url.startsWith("https://") || url.startsWith("file://") || url.startsWith(
                "socks://"
            ) || url.startsWith("socks5://")
        ) {
            return url
        }

        if (url.startsWith("//")) {
            return "http:$url"
        }

        return "http://$url"
    }

    fun getUrls(url: String): List<String> {
        return if (url.startsWith("https://raw.githubusercontent.com") || url.startsWith("https://github.com")) {
            listOf(
                "https://cdn.jsdelivr.net/",
                "https://ghfast.top/https://",
                "https://gh.llkk.cc/",
                "https://github.moeyy.xyz/",
                "https://mirror.ghproxy.com/",
                "https://ghproxy.cn/",
                "https://ghproxy.net/",
                "https://ghproxy.click/",
                "https://ghproxy.com/",
                "https://github.moeyy.cn/",
                "https://gh-proxy.llyke.com/",
                "https://www.ghproxy.cc/",
                "https://cf.ghproxy.cc/",
                "https://ghp.ci/"
            ).map {
                if (it.endsWith("/https://")) {
                    "$it${url.substringAfter("https://")}"
                } else {
                    "$it$url"
                }
            }
        } else {
            listOf(url)
        }
    }
}
