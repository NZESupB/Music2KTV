package com.music2ktv.engine.update

/**
 * 语义化版本号（支持 `v0.3.0`、`0.3.0-rc2`、`0.3.0-rc.10`、`1.2.3+6`）。
 *
 * 比较规则：
 * 1. 先比 `major -> minor -> patch`；
 * 2. 正式版（`prerelease == null`）严格大于同主版本号的预发布版；
 * 3. 预发布段按 `.` 逐段比较，对 `rc2` vs `rc10` 这类字母+数字混合段按前缀+数值比较，避免字典序陷阱。
 */
data class AppVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val prerelease: String? = null,
    val buildMetadata: String? = null,
) : Comparable<AppVersion> {
    init {
        require(major >= 0 && minor >= 0 && patch >= 0) { "版本号不能为负：$major.$minor.$patch" }
    }

    override fun compareTo(other: AppVersion): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)
        val a = prerelease
        val b = other.prerelease
        if (a == null && b == null) return 0
        if (a == null) return 1
        if (b == null) return -1
        val partsA = a.split('.')
        val partsB = b.split('.')
        val count = minOf(partsA.size, partsB.size)
        for (i in 0 until count) {
            val cmp = comparePrePart(partsA[i], partsB[i])
            if (cmp != 0) return cmp
        }
        return partsA.size.compareTo(partsB.size)
    }

    /**
     * 判断当前版本（远端）是否严格新于 [current]。
     * 主版本号相等时，若同时提供了远端提示 [remoteVersionCode] 与本地 [currentVersionCode]，
     * 支持同版本号重发（提升 versionCode）的覆盖升级判定。
     */
    fun isNewerThan(
        current: AppVersion,
        remoteVersionCode: Long? = null,
        currentVersionCode: Long? = null,
    ): Boolean {
        val cmp = compareTo(current)
        if (cmp > 0) return true
        if (cmp == 0 && remoteVersionCode != null && currentVersionCode != null) {
            return remoteVersionCode > currentVersionCode
        }
        return false
    }

    override fun toString(): String =
        buildString {
            append(major)
                .append('.')
                .append(minor)
                .append('.')
                .append(patch)
            if (!prerelease.isNullOrEmpty()) append('-').append(prerelease)
            if (!buildMetadata.isNullOrEmpty()) append('+').append(buildMetadata)
        }

    companion object {
        private val ALPHA_NUM_REGEX = Regex("""^([A-Za-z]+)(\d+)$""")

        fun parse(raw: String): AppVersion? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val withoutV =
                if (trimmed.startsWith('v') || trimmed.startsWith('V')) {
                    trimmed.substring(1)
                } else {
                    trimmed
                }
            if (withoutV.isEmpty()) return null
            val plusIdx = withoutV.indexOf('+')
            val beforeBuild = if (plusIdx >= 0) withoutV.substring(0, plusIdx) else withoutV
            val buildMeta = if (plusIdx >= 0) withoutV.substring(plusIdx + 1).takeIf { it.isNotEmpty() } else null
            val dashIdx = beforeBuild.indexOf('-')
            val core = if (dashIdx >= 0) beforeBuild.substring(0, dashIdx) else beforeBuild
            val prerelease = if (dashIdx >= 0) beforeBuild.substring(dashIdx + 1).takeIf { it.isNotEmpty() } else null
            if (dashIdx >= 0 && prerelease == null) return null

            val nums = core.split('.')
            if (nums.size !in 2..3) return null
            val major = nums[0].toIntOrNull()?.takeIf { it >= 0 } ?: return null
            val minor = nums[1].toIntOrNull()?.takeIf { it >= 0 } ?: return null
            val patch =
                if (nums.size == 3) {
                    nums[2].toIntOrNull()?.takeIf { it >= 0 } ?: return null
                } else {
                    0
                }
            return AppVersion(major, minor, patch, prerelease, buildMeta)
        }

        private fun comparePrePart(
            a: String,
            b: String,
        ): Int {
            val numA = a.toLongOrNull()
            val numB = b.toLongOrNull()
            if (numA != null && numB != null) return numA.compareTo(numB)
            // SemVer 2.0: 纯数字标识符优先级低于非数字标识符
            if (numA != null) return -1
            if (numB != null) return 1

            val matchA = ALPHA_NUM_REGEX.matchEntire(a)
            val matchB = ALPHA_NUM_REGEX.matchEntire(b)
            if (matchA != null && matchB != null) {
                val prefixCmp = matchA.groupValues[1].compareTo(matchB.groupValues[1], ignoreCase = true)
                if (prefixCmp != 0) return prefixCmp
                val valA = matchA.groupValues[2].toLongOrNull()
                val valB = matchB.groupValues[2].toLongOrNull()
                if (valA != null && valB != null) return valA.compareTo(valB)
            }
            return a.compareTo(b, ignoreCase = true)
        }
    }
}
