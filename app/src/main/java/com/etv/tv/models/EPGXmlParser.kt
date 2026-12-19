package com.etv.tv.models

import android.util.Xml
import com.etv.tv.Utils.getDateTimestamp
import com.etv.tv.data.EPG
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Locale


class EPGXmlParser {

    private val ns: String? = null
    private val epg = mutableMapOf<String, MutableList<EPG>>()
    private val dateFormat = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.getDefault())
    private val now = getDateTimestamp()

    private fun formatFTime(s: String): Int {
        return dateFormat.parse(s)?.time?.div(1000)?.toInt() ?: 0
    }

    fun parse(inputStream: InputStream): Map<String, List<EPG>> {
        inputStream.use { input ->
            val parser: XmlPullParser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(input, null)
            parser.nextTag()
            while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType != XmlPullParser.START_TAG) {
                    parser.next()
                    continue
                }
                if (parser.name == CHANNEL_TAG) {
                    val idAttr = parser.getAttributeValue(ns, "id")
                    parser.nextTag()
                    val displayName = parser.nextText()
                    // 用programme会引用的channel id作为key（优先）
                    val key = idAttr ?: displayName
                    if (key.isNotEmpty() && !epg.containsKey(key)) {
                        epg[key] = mutableListOf()
                    }
                } else if (parser.name == PROGRAMME_TAG) {
                    val chanId = parser.getAttributeValue(ns, "channel") ?: continue
                    val start = parser.getAttributeValue(ns, START_ATTRIBUTE)
                    val stop = parser.getAttributeValue(ns, STOP_ATTRIBUTE)
                    parser.nextTag()
                    val title = parser.nextText()
                    // 不再按>now过滤——保留所有历史/当前/未来节目
                    val list = epg.getOrPut(chanId) { mutableListOf() }
                    list.add(EPG(title, formatFTime(start), formatFTime(stop)))
                }
                parser.next()
            }
        }

        // 过滤掉空的channel
        return epg.filter { it.value.isNotEmpty() }
    }

    companion object {
        private const val CHANNEL_TAG = "channel"
        private const val PROGRAMME_TAG = "programme"
        private const val START_ATTRIBUTE = "start"
        private const val STOP_ATTRIBUTE = "stop"
    }
}