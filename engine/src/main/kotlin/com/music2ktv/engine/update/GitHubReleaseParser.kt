package com.music2ktv.engine.update

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * GitHub Release 元数据容错解析器（基于 `Json.parseToJsonElement`，零反射、无 R8 风险）。
 *
 * 同时防护“伪 200 HTML 拦截页”（实测部分公益镜像对网页路由返回 HTTP 200 HTML 首页）。
 */
object GitHubReleaseParser {
    private val json = Json { ignoreUnknownKeys = true }
    private val SHA256_REGEX = Regex("""(?i)sha256:([0-9a-f]{64})""")
    private val VERSION_CODE_HINT_REGEX = Regex("""(?i)\bversionCode\s*[:=\s]\s*(\d{1,9})\b""")
    private val EXPANDED_APK_HREF_REGEX =
        Regex(
            """href=["']/(?:${MirrorUrlRewriter.REPO_OWNER}/${MirrorUrlRewriter.REPO_NAME})/releases/download/([^/"'\s]+)/([^/"'\s]+\.apk)["']""",
            RegexOption.IGNORE_CASE,
        )

    /**
     * 解析 GitHub REST API `/releases` 数组 JSON。
     * 遇到 HTML 拦截页、非数组 JSON（例如限流错误对象）或非法格式时显式抛出 [IllegalArgumentException]，
     * 以便上层立即触发镜像故障转移。
     */
    fun parseApiReleases(rawText: String): List<UpdateRelease> {
        val trimmed = rawText.trim()
        require(trimmed.isNotEmpty() && !looksLikeHtml(trimmed)) { "Release 元数据响应非 JSON（疑似拦截页）" }
        val root =
            try {
                json.parseToJsonElement(trimmed)
            } catch (e: Exception) {
                throw IllegalArgumentException("Release JSON 解析失败", e)
            }
        val array = root as? JsonArray ?: throw IllegalArgumentException("Release 响应不是数组结构")
        val releases = ArrayList<UpdateRelease>(array.size)
        for (item in array) {
            val obj = item as? JsonObject ?: continue
            parseReleaseObject(obj)?.let { releases += it }
        }
        return releases
    }

    /**
     * 解析 Web 兜底 `GET /releases/latest` (`Accept: application/json`) 返回的 `tag_name`。
     */
    fun parseWebLatestTag(rawText: String): String {
        val trimmed = rawText.trim()
        require(trimmed.isNotEmpty() && !looksLikeHtml(trimmed)) { "Web Latest 响应非 JSON（疑似伪 200 拦截页）" }
        val root =
            try {
                json.parseToJsonElement(trimmed)
            } catch (e: Exception) {
                throw IllegalArgumentException("Web Latest JSON 解析失败", e)
            }
        val obj = root as? JsonObject ?: throw IllegalArgumentException("Web Latest 响应不是 JSON 对象")
        val tag =
            obj.stringField("tag_name")?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw IllegalArgumentException("Web Latest 缺少 tag_name")
        require(AppVersion.parse(tag) != null) { "Web Latest tag_name 非法：$tag" }
        return tag
    }

    /**
     * 解析 Web 兜底 `GET /releases/expanded_assets/<tag>` HTML 片段，提取官方 APK 资产与对应 SHA-256。
     */
    fun parseExpandedAssetsHtml(
        tagName: String,
        html: String,
    ): UpdateRelease {
        val version = AppVersion.parse(tagName) ?: throw IllegalArgumentException("无效版本标签：$tagName")
        val matches = EXPANDED_APK_HREF_REGEX.findAll(html).toList()
        require(matches.isNotEmpty()) { "expanded_assets 未包含官方 APK 资产（疑似拦截页）" }

        val assets = ArrayList<UpdateAsset>(matches.size)
        val seenNames = HashSet<String>()
        for (i in matches.indices) {
            val match = matches[i]
            val matchedTag = match.groupValues[1]
            if (!matchedTag.equals(tagName, ignoreCase = false)) continue
            val fileName = match.groupValues[2]
            if (!seenNames.add(fileName)) continue
            val url = MirrorUrlRewriter.officialDownloadUrl(tagName, fileName) ?: continue
            // 仅在当前资产条目到下一条资产之间查找 sha256 摘要，避免错配给相邻 APK
            val sliceStart = match.range.last + 1
            val sliceEnd = if (i + 1 < matches.size) matches[i + 1].range.first else minOf(html.length, sliceStart + 4_000)
            val window = if (sliceStart < sliceEnd) html.substring(sliceStart, sliceEnd) else ""
            val sha256 =
                SHA256_REGEX
                    .find(window)
                    ?.groupValues
                    ?.get(1)
                    ?.lowercase()
            assets +=
                UpdateAsset(
                    name = fileName,
                    downloadUrl = url,
                    sizeBytes = -1L,
                    sha256 = sha256,
                    abi = AbiSelector.extractAbi(fileName),
                )
        }
        require(assets.isNotEmpty()) { "expanded_assets 中无匹配标签 $tagName 的合法 APK 资产" }
        return UpdateRelease(
            tagName = tagName,
            version = version,
            title = tagName,
            body = "",
            htmlUrl = "https://github.com/${MirrorUrlRewriter.REPO_OWNER}/${MirrorUrlRewriter.REPO_NAME}/releases/tag/$tagName",
            publishedAt = null,
            prerelease = version.prerelease != null,
            draft = false,
            hintedVersionCode = null,
            assets = assets,
        )
    }

    internal fun extractSha256(digest: String?): String? {
        if (digest.isNullOrBlank()) return null
        return SHA256_REGEX
            .matchEntire(digest.trim())
            ?.groupValues
            ?.get(1)
            ?.lowercase()
    }

    internal fun extractVersionCodeHint(body: String?): Long? {
        if (body.isNullOrBlank()) return null
        return VERSION_CODE_HINT_REGEX
            .find(body)
            ?.groupValues
            ?.get(1)
            ?.toLongOrNull()
            ?.takeIf { it > 0L }
    }

    private fun parseReleaseObject(obj: JsonObject): UpdateRelease? {
        val tagName = obj.stringField("tag_name")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val version = AppVersion.parse(tagName) ?: return null
        val draft = obj.booleanField("draft") ?: false
        val prerelease = obj.booleanField("prerelease") ?: false
        val title = obj.stringField("name")?.trim().takeUnless { it.isNullOrEmpty() } ?: tagName
        val body = obj.stringField("body").orEmpty()
        val htmlUrl = obj.stringField("html_url")?.takeIf { MirrorUrlRewriter.isAllowedOfficialUrl(it) }
        val publishedAt = obj.stringField("published_at")?.trim()?.takeIf { it.isNotEmpty() }
        val assetsArray = obj["assets"] as? JsonArray
        val assets =
            assetsArray?.mapNotNull { elem ->
                val a = elem as? JsonObject ?: return@mapNotNull null
                parseAsset(a)
            } ?: emptyList()

        return UpdateRelease(
            tagName = tagName,
            version = version,
            title = title,
            body = body,
            htmlUrl = htmlUrl,
            publishedAt = publishedAt,
            prerelease = prerelease,
            draft = draft,
            hintedVersionCode = extractVersionCodeHint(body),
            assets = assets,
        )
    }

    private fun parseAsset(obj: JsonObject): UpdateAsset? {
        val name = obj.stringField("name")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val url = obj.stringField("browser_download_url")?.trim() ?: return null
        if (!MirrorUrlRewriter.isAllowedOfficialUrl(url)) return null
        val size = obj.longField("size") ?: -1L
        val sha256 = extractSha256(obj.stringField("digest"))
        return UpdateAsset(
            name = name,
            downloadUrl = url,
            sizeBytes = size,
            sha256 = sha256,
            abi = AbiSelector.extractAbi(name),
        )
    }

    private fun looksLikeHtml(trimmed: String): Boolean = trimmed.startsWith("<") || trimmed.startsWith("<!DOCTYPE", ignoreCase = true)

    private fun JsonObject.stringField(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun JsonObject.booleanField(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.longField(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
}
