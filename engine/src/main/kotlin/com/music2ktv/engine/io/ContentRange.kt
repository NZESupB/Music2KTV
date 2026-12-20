package com.music2ktv.engine.io

/** HTTP Content-Range 的框架无关表示。 */
data class ContentRange(
    val start: Long,
    val endInclusive: Long,
    val total: Long?,
) {
    init {
        require(start >= 0L && endInclusive >= start && endInclusive - start < Long.MAX_VALUE)
        require(total == null || total > endInclusive)
    }

    val length: Long get() = endInclusive - start + 1L
    val end: Long get() = endInclusive

    companion object {
        private val PATTERN = Regex("(?i)^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$")

        fun parse(header: String?): ContentRange? {
            val match = PATTERN.matchEntire(header?.trim().orEmpty()) ?: return null
            val start = match.groupValues[1].toLongOrNull() ?: return null
            val end = match.groupValues[2].toLongOrNull() ?: return null
            val total = if (match.groupValues[3] == "*") null else match.groupValues[3].toLongOrNull() ?: return null
            return runCatching { ContentRange(start, end, total) }.getOrNull()
        }
    }
}
