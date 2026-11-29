package com.frederic22.hyperextreme.data

import android.content.Context
import android.util.Log
import com.frederic22.hyperextreme.BuildConfig
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/** 通过分支的 GitHub Releases 检查更新，比较 APK 的 versionCode。 */
object UpdateChecker {

    private const val TAG = "HX-UPDATE"

    private const val REPOSITORY = "XTG-xtg/HyperExtremealive"
    const val REPOSITORY_URL = "https://github.com/" + REPOSITORY
    const val RELEASE_GITHUB = REPOSITORY_URL + "/releases"
    private const val URL_GITHUB_LATEST = RELEASE_GITHUB + "/latest"
    private const val URL_GITHUB_API = "https://api.github.com/repos/" + REPOSITORY + "/releases/latest"

    private const val TIMEOUT_MS = 8000

    /** tag 末尾的 `(123456)`（`1.0Beta5(1050000)`）。 */
    private val TAG_CODE = Regex("\\((\\d+)\\)\\s*$")
    private val NOTES_CODE = Regex("""(?im)^\s*[-*]?\s*[*_`]*versionCode[*_`]*\s*[:=：]?\s*[*_`]*(\d+)\b""")
    private val SEMVER_PREFIX = Regex("""^(\d+(?:\.\d+)*)(?:[._\- ]+(.*))?$""")
    private val SUFFIX_TOKEN = Regex("""\d+|[A-Za-z]+""")
    private val PRERELEASE_TOKENS = setOf("alpha", "a", "beta", "b", "rc", "pre", "preview", "dev", "snapshot")

    /** 检查结果。 */
    sealed interface Result {
        /** 有新版。[versionName] 取自发布名称或标签。 */
        data class Newer(val versionName: String, val versionCode: Int) : Result

        /** 已是最新。 */
        data object Latest : Result

        /** 检测失败（无网 / 无权限 / 超时 / 配置格式不对）。 */
        data object Failed : Result
    }

    /**
     * **同一时刻只允许一个请求在飞**（用户狂点、自动 + 手动撞车）。
     *
     * 撞上就返回 [Result.Failed] —— 调用方（手动）会弹"检测更新失败"，
     * 虽然文案不精确，但概率极低（更新检查包含网络请求）。
     */
    private val inFlight = AtomicBoolean(false)

    /** 当前已安装 APK 的 versionCode。 */
    fun localVersionCode(context: Context): Int = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode.toInt()
    }.getOrDefault(0)

    /**
     * 同步检查 —— **必须在 IO 线程调用**（`HttpURLConnection` 会阻塞）。
     *
     * @param localCode 本机 versionCode，见 [localVersionCode]
     */
    fun check(localCode: Int, localVersionName: String = BuildConfig.VERSION_NAME): Result {
        if (!inFlight.compareAndSet(false, true)) {
            Log.i(TAG, "已有一次检查在飞，本次忽略")
            return Result.Failed
        }
        try {
            return githubApi(localCode, localVersionName)
                ?: githubRedirect(localCode, localVersionName)
                ?: Result.Failed
        } finally {
            inFlight.set(false)
        }
    }

    private fun githubApi(localCode: Int, localVersionName: String): Result? = runCatching {
        val conn = open(URL_GITHUB_API) ?: return@runCatching null
        try {
            val status = conn.responseCode
            if (status != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "GitHub Releases API 返回 $status")
                return@runCatching null
            }
            val release = JSONObject(conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
            val tag = release.optString("tag_name")
            val rawName = release.optString("name").ifBlank { displayTag(tag) }
            val remoteCode = readCode(TAG_CODE, tag)
                ?: readCode(NOTES_CODE, release.optString("body"))
            if (remoteCode != null) {
                compare(localCode, remoteCode, rawName)
            } else {
                compareVersionNames(localVersionName, tag, rawName)
            }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    /** API 不可用时，通过同一仓库的 Releases 跳转读取标签（优先比对 versionCode，缺失时按语义版本号兜底）。 */
    private fun githubRedirect(localCode: Int, localVersionName: String): Result? = runCatching {
        val conn = open(URL_GITHUB_LATEST) ?: return@runCatching null
        try {
            if (conn.responseCode !in 300..399) return@runCatching null
            val location = conn.getHeaderField("Location") ?: return@runCatching null
            val path = URI(location).path ?: return@runCatching null
            if (!path.contains("/releases/tag/")) return@runCatching null
            val tag = path.substringAfter("/releases/tag/").trim()
            if (tag.isEmpty()) return@runCatching null
            val remoteCode = readCode(TAG_CODE, tag)
            if (remoteCode != null) {
                compare(localCode, remoteCode, displayTag(tag))
            } else {
                compareVersionNames(localVersionName, tag, displayTag(tag))
            }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun readCode(pattern: Regex, source: String): Int? =
        pattern.find(source)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }

    private fun normalizeVersionLabel(raw: String): String =
        raw.replace(TAG_CODE, "").trim().trimStart('v', 'V').trim().ifEmpty { "新版本" }

    private fun displayTag(tag: String): String = normalizeVersionLabel(tag)

    private fun compare(localCode: Int, remoteCode: Int, name: String): Result =
        if (remoteCode > localCode) Result.Newer(normalizeVersionLabel(name), remoteCode) else Result.Latest

    private data class ParsedVersion(val core: List<Int>, val suffix: List<String>)

    private fun parseVersion(raw: String): ParsedVersion? {
        val cleaned = raw.replace(TAG_CODE, "").trim().trimStart('v', 'V').trim()
        val match = SEMVER_PREFIX.matchEntire(cleaned) ?: return null
        val core = match.groupValues[1].split('.').map { it.toIntOrNull() ?: return null }
        val tail = match.groupValues[2]
        val suffix = if (tail.isBlank()) emptyList() else SUFFIX_TOKEN.findAll(tail).map { it.value }.toList()
        return ParsedVersion(core, suffix)
    }

    private fun compareVersionNames(localRaw: String, remoteTag: String, displayName: String): Result? {
        val local = parseVersion(localRaw) ?: return null
        val remote = parseVersion(remoteTag) ?: return null
        val diff = compareParsedVersions(remote, local)
        return if (diff > 0) Result.Newer(normalizeVersionLabel(displayName), 0) else Result.Latest
    }

    private fun compareParsedVersions(a: ParsedVersion, b: ParsedVersion): Int {
        val maxCore = maxOf(a.core.size, b.core.size)
        for (i in 0 until maxCore) {
            val av = a.core.getOrElse(i) { 0 }
            val bv = b.core.getOrElse(i) { 0 }
            if (av != bv) return av.compareTo(bv)
        }
        if (a.suffix.isEmpty() && b.suffix.isEmpty()) return 0
        if (a.suffix.isEmpty()) {
            return if (b.suffix.first().lowercase() in PRERELEASE_TOKENS) 1 else -1
        }
        if (b.suffix.isEmpty()) {
            return if (a.suffix.first().lowercase() in PRERELEASE_TOKENS) -1 else 1
        }
        val maxSuffix = maxOf(a.suffix.size, b.suffix.size)
        for (i in 0 until maxSuffix) {
            val at = a.suffix.getOrNull(i) ?: return -1
            val bt = b.suffix.getOrNull(i) ?: return 1
            val an = at.toIntOrNull()
            val bn = bt.toIntOrNull()
            val cmp = when {
                an != null && bn != null -> an.compareTo(bn)
                an != null -> 1
                bn != null -> -1
                else -> at.compareTo(bt, ignoreCase = true)
            }
            if (cmp != 0) return cmp
        }
        return 0
    }

    private fun open(url: String): HttpURLConnection? = runCatching {
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            instanceFollowRedirects = false
            requestMethod = "GET"
            // 有些 CDN 对空 UA 更严格；带上自己的名字，也方便对方识别流量来源
            setRequestProperty("User-Agent", "HyperExtreme-Alive-UpdateChecker")
            if (url == URL_GITHUB_API) {
                setRequestProperty("Accept", "application/vnd.github+json")
            }
        }
    }.getOrNull()
}
