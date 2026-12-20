package com.music2ktv.data.source

import okhttp3.HttpUrl
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.IOException
import java.io.StringReader
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.xml.parsers.ParserConfigurationException
import javax.xml.parsers.SAXParserFactory

/**
 * 解析 PROPFIND 207 multistatus，返回 [dir] 的直接子项。
 *
 * href 可为绝对 URL 或绝对路径（百分号编码），按 [baseUrl] 计算源内相对路径；
 * 只采用 status 为 200 的 propstat；跳过请求目录本身。
 * 子项的 response 状态非 200 或没有任何成功的 propstat 时，以 [FsEntry.accessible] = false 返回。
 */
@Throws(IOException::class)
internal fun parseMultistatus(
    xml: String,
    baseUrl: HttpUrl,
    dir: String,
): List<FsEntry> {
    val handler = MultistatusHandler()
    try {
        val reader =
            SAXParserFactory
                .newInstance()
                .apply { isNamespaceAware = true }
                .newSAXParser()
                .xmlReader
        // 禁用外部实体防 XXE；load-external-dtd 仅 Xerces（JVM）识别，Android 的 Expat 不支持时忽略
        reader.setFeature("http://xml.org/sax/features/external-general-entities", false)
        reader.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        try {
            reader.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        } catch (_: SAXException) {
            // Expat 不识别该特性；其外部实体已由上面两项关闭
        }
        reader.setEntityResolver { _, _ -> InputSource(StringReader("")) }
        reader.contentHandler = handler
        reader.parse(InputSource(StringReader(xml)))
    } catch (error: SAXException) {
        throw IOException("WebDAV 响应解析失败", error)
    } catch (error: ParserConfigurationException) {
        throw IOException("WebDAV 响应解析失败", error)
    }
    val baseSegments = baseUrl.pathSegments.filter { it.isNotEmpty() }
    return handler.responses.mapNotNull { response ->
        val href = response.href?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        // resolve 同时处理绝对 URL 与绝对路径；只比较路径，容忍代理改写主机名
        val segments = baseUrl.resolve(href)?.pathSegments?.filter { it.isNotEmpty() } ?: return@mapNotNull null
        if (segments.size <= baseSegments.size || segments.subList(0, baseSegments.size) != baseSegments) return@mapNotNull null
        val path = segments.drop(baseSegments.size).joinToString("/")
        if (path == dir || FsPaths.normalize(path.substringBeforeLast('/', "")) != dir) return@mapNotNull null
        FsEntry(
            path = path,
            name = FsPaths.name(path),
            isDirectory = response.isCollection,
            size = if (response.isCollection) 0 else response.contentLength ?: -1,
            modifiedMs = response.lastModified?.let(::parseHttpDate) ?: 0,
            // 被拒绝的子项（如 403）也要返回，否则扫描器会把其下已有歌曲当作已删除
            accessible = (response.status == null || response.status == 200) && response.hasProps,
        )
    }
}

/** RFC 1123 日期转毫秒；失败返回 0。SimpleDateFormat 非线程安全，每次新建。 */
internal fun parseHttpDate(text: String): Long {
    val format =
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT")
            isLenient = false
        }
    return try {
        format.parse(text.trim())?.time ?: 0
    } catch (_: ParseException) {
        0
    }
}

private class MultistatusHandler : DefaultHandler() {
    class Entry {
        var href: String? = null
        var status: Int? = null
        var hasProps = false
        var isCollection = false
        var contentLength: Long? = null
        var lastModified: String? = null
    }

    val responses = mutableListOf<Entry>()

    private var current: Entry? = null
    private var inPropstat = false
    private var propstatStatus: Int? = null
    private var propCollection = false
    private var propLength: Long? = null
    private var propModified: String? = null
    private var inResourceType = false
    private val text = StringBuilder()

    override fun startElement(
        uri: String?,
        localName: String,
        qName: String?,
        attributes: Attributes?,
    ) {
        text.setLength(0)
        if (uri != DAV) return
        when (localName) {
            "response" -> current = Entry()

            "propstat" -> {
                inPropstat = true
                propstatStatus = null
                propCollection = false
                propLength = null
                propModified = null
            }

            "resourcetype" -> inResourceType = true

            "collection" -> if (inResourceType) propCollection = true
        }
    }

    override fun characters(
        ch: CharArray,
        start: Int,
        length: Int,
    ) {
        text.append(ch, start, length)
    }

    override fun endElement(
        uri: String?,
        localName: String,
        qName: String?,
    ) {
        val entry = current
        if (uri != DAV || entry == null) return
        val value = text.toString().trim()
        when (localName) {
            "href" -> if (!inPropstat) entry.href = value

            "status" -> if (inPropstat) propstatStatus = parseStatus(value) else entry.status = parseStatus(value)

            "resourcetype" -> inResourceType = false

            "getcontentlength" -> propLength = value.toLongOrNull()

            "getlastmodified" -> propModified = value

            "propstat" -> {
                inPropstat = false
                if (propstatStatus == 200) {
                    entry.hasProps = true
                    if (propCollection) entry.isCollection = true
                    propLength?.let { entry.contentLength = it }
                    propModified?.let { entry.lastModified = it }
                }
            }

            "response" -> {
                responses += entry
                current = null
            }
        }
        text.setLength(0)
    }

    /** `HTTP/1.1 200 OK` → 200。 */
    private fun parseStatus(line: String): Int? = line.split(' ', '\t').getOrNull(1)?.toIntOrNull()

    private companion object {
        const val DAV = "DAV:"
    }
}
