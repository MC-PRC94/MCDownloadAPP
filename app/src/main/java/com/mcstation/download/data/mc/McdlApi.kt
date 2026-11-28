package com.mcstation.download.data.mc

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 小布のMC版本库（mcdl.xbu.hk）数据接口。
 *
 * 只用于取「去验证包」直链：
 *  - 版本目录：GET https://mcdl.xbu.hk/api/data （公开 JSON，无需登录/验证码）
 *  - 直链格式：https://{cdn}/1846098926/{id}，托管在 123 云盘 CDN
 *  - **防盗链**：不带 `Referer: https://mcdl.xbu.hk/` 会返回 403（code 1032），
 *    所以下载器必须带上这个头（[REFERER]）。
 *
 * 结构（节选）：
 *  - 26.12.2 起：`v8aFiles` 四包可选
 *  {"versions":{"stable":[{"version":"1.26.52.3","v8aFiles":[
 *      {"label":"原版 (APKS)","url":"…"},
 *      {"label":"去验证版","url":"…"}, …]}], "beta":[…]}}
 *  - 26.10 及以下：只有单链接 `v8a`，内容即去验证包
 *  {"versions":{"stable":[{"version":"1.26.10.27","v8a":"…"}]}}
 *
 * 可靠性策略（**失败绝不回退到别的下载渠道**，只在本源内部自愈）：
 *  1. 主站 + v6 镜像两套入口，任一可用即可；
 *  2. 每个入口重试 [ATTEMPTS_PER_HOST] 次，间隔递增；
 *  3. 整体 45 秒超时，避免长时间卡住；
 *  4. 缓存里查不到该版本时，强制刷新一次再找（可能是缓存过期或新版本刚上架）。
 *
 * 缓存 6 小时；取不到时返回 null，由调用方明确报错（不做跨渠道替换）。
 */
object McdlApi {

    /** 小布版本库 CDN 的防盗链要求，所有下载/探测请求都要带 */
    const val REFERER = "https://mcdl.xbu.hk/"

    /** 主站与镜像（v6 内容一致），主站失败换镜像，不涉及渠道切换 */
    private val DATA_HOSTS = listOf("https://mcdl.xbu.hk", "https://v6.mcdl.xbu.hk")
    private const val ATTEMPTS_PER_HOST = 2

    /** 整套拉取流程的总超时，防止网络极差时一直转圈 */
    private const val TOTAL_TIMEOUT_MS = 45_000L

    private const val PREFS = "mcdl_api"
    private const val KEY_MAP = "version_map"
    private const val KEY_ALL = "all_versions"
    private const val KEY_META = "version_meta"
    private const val KEY_TIME = "saved_at"
    private const val MAX_AGE_MS = 6 * 60 * 60 * 1000L
    private const val CONNECT_TIMEOUT = 6_000
    private const val READ_TIMEOUT = 12_000

    /** 去验证包标签（优先按标签匹配，匹配不到取第 2 项） */
    private const val LABEL_DEV_VERIFIED = "去验证"

    /** 26.66.1（2026-11-18）起的新标签：裸 "PE" 即去验证包（"PE 原版"是带谷歌验证的原版） */
    private const val LABEL_PE = "PE"

    @Volatile
    private var cached: Map<String, String>? = null

    /** 最近一次拉取失败的简述，供 UI 提示（成功时清空） */
    @Volatile
    var lastFailure: String? = null
        private set

    // ================= 版本目录（版本列表首选来源） =================

    /**
     * 版本目录条目（来自 /api/data 的 versions 数组）。
     * @param rawVersion 原始版本号，如 "1.26.66.1"（保留 "1." 前缀，与站点一致）
     * @param beta true = 测试版（versions.beta 数组），false = 正式版（versions.stable）
     */
    data class CatalogEntry(val rawVersion: String, val beta: Boolean)

    @Volatile
    private var catalogCache: List<CatalogEntry>? = null

    /**
     * 拉取小布版本库的全量版本目录（stable + beta，含没有直链的新版本）。
     *
     * 2026-11-21 起作为版本列表的**首选来源**：mcapks 列表收录滞后
     * （实测缺 26.63.1 / 26.65.1 / 26.66.1），小布版本库 /api/data 上架即有。
     * 合并与兜底逻辑见 [VersionRepository.loadVersions]。
     *
     * @param force true = 跳过进程内缓存重新拉取
     */
    suspend fun fetchVersionCatalog(force: Boolean = false): List<CatalogEntry> {
        catalogCache?.let { if (!force && it.isNotEmpty()) return it }
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            var lastError: String? = null
            for ((hostIndex, host) in DATA_HOSTS.withIndex()) {
                for (attempt in 1..ATTEMPTS_PER_HOST) {
                    try {
                        val list = fetchCatalogFrom("$host/api/data")
                        if (list.isNotEmpty()) {
                            catalogCache = list
                            lastFailure = null
                            return@withContext list
                        }
                        lastError = "接口返回空数据（$host）"
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        lastError = "${e.message}（$host 第 $attempt/$ATTEMPTS_PER_HOST 次）"
                        val hasNext = attempt < ATTEMPTS_PER_HOST || hostIndex < DATA_HOSTS.lastIndex
                        if (hasNext) kotlinx.coroutines.delay(400L * attempt * (hostIndex + 1))
                    }
                }
            }
            lastFailure = lastError
            emptyList()
        }
    }

    /** 拉取单个入口的版本目录（stable + beta 只取版本号，直链/标签由下载流程另行处理） */
    private fun fetchCatalogFrom(url: String): List<CatalogEntry> {
        val origin = url.substringBefore("/api/data")
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT
            readTimeout = READ_TIMEOUT
            setRequestProperty("Referer", "$origin/")
            setRequestProperty("Accept", "application/json")
        }
        val body = try {
            if (conn.responseCode !in 200..299) throw java.io.IOException("HTTP ${conn.responseCode}")
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
        val versions = JSONObject(body).optJSONObject("versions") ?: return emptyList()
        val out = ArrayList<CatalogEntry>()
        for (key in listOf("stable", "beta")) {
            val arr = versions.optJSONArray(key) ?: continue
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val ver = item.optString("version").trim()
                if (ver.isNotEmpty()) out.add(CatalogEntry(ver, beta = key == "beta"))
            }
        }
        return out
    }

    /**
     * 最近一次可用版本表的大小。
     * 0 = 一个版本都没拿到（接口/网络彻底不可用）；
     * >0 但查不到目标版本 = 接口正常、只是没有这个版本的去验证包。
     * 用来区分「源挂了」和「这个版本没有去验证包」两种情况。
     */
    @Volatile
    var lastMapSize: Int = 0
        private set

    /**
     * 接口里的**全量版本号**（含拿不到直链的新版本）。
     * 改版后新版本只有标签没有直链，不会进 [cached]，但换下载授权时要用它的原始版本号。
     */
    @Volatile
    private var allVersions: List<String> = emptyList()

    /**
     * 版本 → 换下载授权时要提交的 meta（分表 + 包体标签）。
     *
     * 服务端 `/api/turnstile/verify` 是**按 meta 精确查文件**的：查不到就返回 404。
     * 网页端点击的按钮决定 meta：
     *  - 26.12.2 起有四包体面板，点「去验证版」子按钮 → `label="去验证版"`；
     *  - 更老的版本只有一个 `data-dl-arch` 主链接 → `label=""`。
     * 所以标签必须按版本取站点数据里的原始文字，不能写死。
     */
    private data class VerifyMeta(val type: String, val label: String)

    @Volatile
    private var metaByVersion: Map<String, VerifyMeta> = emptyMap()

    /**
     * "接口返回空数据"只在进程内报一次。
     * 站点改版后 /api/data 本来就不含直链，空 map 是**常态而非故障**；下载是 12 线程并发，
     * 每线程都各自拉接口重试，不节流的话这条日志一次下载能刷几百行，排查时全是噪音。
     */
    private val emptyDataLogged = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 把 App 内的版本号（26.60.4）换成接口里的原始写法（1.26.60.4）。
     * 换不到时返回 null（说明接口里确实没有这个版本）。
     */
    suspend fun rawVersionOf(context: Context, version: String): String? {
        // loadMap 会顺带刷新 allVersions
        loadMap(context)
        val n = norm(version)
        allVersions.firstOrNull { norm(it) == n }?.let { return it }
        loadMap(context, force = true)
        return allVersions.firstOrNull { norm(it) == n }
    }

    /**
     * 取某版本换下载授权所需的 [分表, 包体标签]，与网页端按钮发出的 meta 完全一致。
     *
     * 标签取值规则（照抄站点渲染逻辑）：
     *  - 该版本有 `v8aFiles`：取标签里含「去验证」那一项的文字（通常是「去验证版」）；
     *  - 没有 `v8aFiles`（26.10 及更老的版本，网页端是单个下载按钮）：空串。
     * 传错标签服务端会返回 404（查不到文件），所以这里必须精确。
     */
    suspend fun verifyMetaOf(context: Context, version: String): Pair<String, String> {
        loadMap(context)
        metaByVersion.entries.firstOrNull { norm(it.key) == norm(version) }?.let {
            return it.value.type to it.value.label
        }
        // 缓存里没有：强制刷新一次再找（可能缓存过期或版本刚上架）
        loadMap(context, force = true)
        metaByVersion.entries.firstOrNull { norm(it.key) == norm(version) }?.let {
            return it.value.type to it.value.label
        }
        // 查不到该版本：按新版形态猜（有四包体面板）
        return "stable" to LABEL_DEV_VERIFIED
    }

    /**
     * 取某版本的「去验证包」直链；没有该版本或网络失败返回 null。
     * @param force true = 忽略 6 小时缓存强制刷新
     */
    suspend fun devVerifiedUrl(context: Context, version: String, force: Boolean = false): String? {
        val key = version.trim()
        lookup(loadMap(context, force), key)?.let { return it }
        // 缓存里没有：可能缓存过期 / 该版本刚上架，强制刷新一次再找
        if (!force) {
            AppLogHolder.i("McdlApi", "缓存中无 $key 的去验证包，强制刷新重试")
            lookup(loadMap(context, force = true), key)?.let { return it }
        }
        return null
    }

    /** 精确匹配优先，再按归一化版本号匹配 */
    private fun lookup(map: Map<String, String>, key: String): String? {
        map[key]?.let { return it }
        val n = norm(key)
        return map.entries.firstOrNull { norm(it.key) == n }?.value
    }

    /** 版本号归一化：去掉开头的 "1."，让 1.26.52.3 与 26.52.3 视为同一版本 */
    private fun norm(v: String) = v.trim().removePrefix("1.").lowercase()

    /** 版本号 → 去验证包直链（缓存优先） */
    suspend fun loadMap(context: Context, force: Boolean = false): Map<String, String> {
        cached?.let { if (!force && it.isNotEmpty()) return it }

        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!force) {
            val savedAt = prefs.getLong(KEY_TIME, 0L)
            if (System.currentTimeMillis() - savedAt < MAX_AGE_MS) {
                val fromPrefs = decode(prefs.getString(KEY_MAP, null))
                if (fromPrefs.isNotEmpty()) {
                    cached = fromPrefs
                    lastMapSize = fromPrefs.size
                    if (allVersions.isEmpty()) {
                        allVersions = decodeList(prefs.getString(KEY_ALL, null))
                    }
                    if (metaByVersion.isEmpty()) {
                        metaByVersion = decodeMeta(prefs.getString(KEY_META, null))
                    }
                    return fromPrefs
                }
            }
        }

        // 阻塞式 HttpURLConnection 必须切到 IO 线程：调用方是 viewModelScope（Main），
        // 直接在 Main 上跑会抛 NetworkOnMainThreadException
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val fetched = kotlinx.coroutines.withTimeoutOrNull(TOTAL_TIMEOUT_MS) { fetchWithRetry() }
                ?: emptyMap()
            if (fetched.isNotEmpty()) {
                lastFailure = null
                cached = fetched
                lastMapSize = fetched.size
                prefs.edit()
                    .putString(KEY_MAP, encode(fetched))
                    .putString(KEY_ALL, org.json.JSONArray(allVersions).toString())
                    .putString(KEY_META, encodeMeta(metaByVersion))
                    .putLong(KEY_TIME, System.currentTimeMillis())
                    .apply()
                fetched
            } else {
                // 失败/空结果**不写 cached**：写过一次空 map 后，本进程后续请求会直接返回空、不再重试
                decode(prefs.getString(KEY_MAP, null)).also { lastMapSize = it.size }
            }
        }
    }

    /** 主站 → 镜像，每个入口重试若干次 */
    private suspend fun fetchWithRetry(): Map<String, String> {
        var lastError: String? = null
        for ((hostIndex, host) in DATA_HOSTS.withIndex()) {
            for (attempt in 1..ATTEMPTS_PER_HOST) {
                try {
                    val map = fetchAndParse("$host/api/data")
                    if (map.isNotEmpty()) return map
                    lastError = "接口返回空数据（$host）"
                    if (emptyDataLogged.compareAndSet(false, true)) {
                        AppLogHolder.e("McdlApi", lastError)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = "${e.message}（$host 第 $attempt/$ATTEMPTS_PER_HOST 次）"
                    AppLogHolder.e("McdlApi", "拉取失败：$lastError", e)
                    val hasNext = attempt < ATTEMPTS_PER_HOST || hostIndex < DATA_HOSTS.lastIndex
                    if (hasNext) kotlinx.coroutines.delay(400L * attempt * (hostIndex + 1))
                }
            }
        }
        lastFailure = lastError
        return emptyMap()
    }

    private fun fetchAndParse(url: String): Map<String, String> {
        val origin = url.substringBefore("/api/data")
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT
            readTimeout = READ_TIMEOUT
            setRequestProperty("Referer", "$origin/")
            setRequestProperty("Accept", "application/json")
        }
        val body = try {
            if (conn.responseCode !in 200..299) {
                throw java.io.IOException("HTTP ${conn.responseCode}")
            }
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }

        val root = JSONObject(body)
        val versions = root.optJSONObject("versions") ?: return emptyMap()
        val result = HashMap<String, String>()
        // 全量版本号单独收集：改版后新版本只有标签没有直链，换授权时仍需要它的原始写法
        val all = ArrayList<String>()
        // 版本 → 换授权 meta（分表 + 包体标签），见 verifyMetaOf
        val meta = HashMap<String, VerifyMeta>()

        for (key in listOf("stable", "beta")) {
            val arr = versions.optJSONArray(key) ?: continue
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val ver = item.optString("version").trim()
                if (ver.isEmpty()) continue
                all.add(ver)
                meta[ver] = VerifyMeta(key, pickDevVerifiedLabel(item))
                val url = pickDevVerifiedUrl(item) ?: continue
                result[ver] = url
            }
        }
        if (all.isNotEmpty()) allVersions = all
        if (meta.isNotEmpty()) metaByVersion = meta
        return result
    }

    /**
     * 找该版本的「去验证包」直链。三种数据形态：
     *  1. 26.12.2~26.62：`v8aFiles` 有 4 项（原版 APKS / 去验证版 / 去音乐包 / 路径修改去音乐），
     *     按标签取「去验证版」；
     *  2. 2026-11-18 上架的 26.66.1 起改用新标签：["PE","PE 路径修改去音乐包","PE 去音乐包","PE 原版"]，
     *     站点「版本类型说明」只有 4 种类型，裸 "PE" = 去验证版（"PE 原版"是带谷歌验证的原版，
     *     其余两个是去验证版的变体）；
     *  3. 26.10 及以下：**只有 `v8a` 单链接**，没有 v8aFiles。站点在那一时期只放改包，
     *     实测该链接内容即去验证包（文件名 `Minecraft PEB <版本> v8a.apk`，内含 `@zihao_il` 声明），
     *     所以直接用 `v8a`，而不是当成“没有去验证包”。
     * 都没有才返回 null。
     */
    private fun pickDevVerifiedUrl(item: JSONObject): String? {
        val files = item.optJSONArray("v8aFiles")
        if (files != null && files.length() > 0) {
            var fallback: String? = null
            for (i in 0 until files.length()) {
                val f = files.optJSONObject(i) ?: continue
                val url = f.optString("url").trim().trimEnd('#')
                if (url.isEmpty()) continue
                val label = f.optString("label")
                if (isDevVerifiedLabel(label)) return url
                if (i == 1) fallback = url
            }
            return fallback
        }
        // 旧版本：单链接 v8a 即去验证包
        return item.optString("v8a").trim().trimEnd('#').takeIf { it.isNotEmpty() }
    }

    /**
     * 判断包体标签是否为「去验证版」：
     *  - 旧标签：文字含「去验证」（去验证版）；
     *  - 26.66.1 起的新标签：裸 "PE"（注意 "PE 原版" 是带谷歌验证的原版，不算）。
     */
    private fun isDevVerifiedLabel(label: String): Boolean =
        label.contains(LABEL_DEV_VERIFIED) || label == LABEL_PE

    /**
     * 取该版本「去验证版」包体的标签文字（服务端按它查文件）。
     * 没有 `v8aFiles`（老版本，网页端是单个下载按钮，label 为空）时返回空串。
     */
    private fun pickDevVerifiedLabel(item: JSONObject): String {
        val files = item.optJSONArray("v8aFiles") ?: return ""
        if (files.length() == 0) return ""
        for (i in 0 until files.length()) {
            val f = files.optJSONObject(i) ?: continue
            val label = f.optString("label")
            if (isDevVerifiedLabel(label)) return label
        }
        // 标签文案变体（如「原版(APKS)」写法不一）时退回第 2 项，与 pickDevVerifiedUrl 的兜底一致
        return files.optJSONObject(1)?.optString("label").orEmpty()
    }

    // ---- 去验证包的文件大小 ----

    /**
     * 用 Range: bytes=0-0 探测去验证包的真实大小（只读 1 字节，不下载内容）。
     * 必须带 Referer，否则 CDN 直接 403。失败返回 0。
     */
    suspend fun devVerifiedSize(context: Context, version: String): Long {
        val url = devVerifiedUrl(context, version) ?: return 0L
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            probeSize(url)
        }
    }

    private fun probeSize(url: String): Long {
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT
                readTimeout = READ_TIMEOUT
                setRequestProperty("Referer", REFERER)
                setRequestProperty("Range", "bytes=0-0")
            }
            try {
                when {
                    conn.responseCode !in 200..299 -> 0L
                    else -> {
                        // Content-Range: bytes 0-0/1073741824 → 取斜杠后的总长度
                        val range = conn.getHeaderField("Content-Range")
                        val total = range?.substringAfter('/', "")?.trim()?.toLongOrNull()
                        total?.takeIf { it > 0 }
                            ?: conn.getHeaderField("Content-Length")?.trim()?.toLongOrNull()?.takeIf { it > 0 }
                            ?: 0L
                    }
                }
            } finally {
                conn.disconnect()
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogHolder.e("McdlApi", "探测去验证包大小失败：${e.message}", e)
            0L
        }
    }

    // ---- 简单缓存序列化（避免引额外依赖） ----

    private fun encode(map: Map<String, String>): String =
        JSONObject(map as Map<*, *>).toString()

    private fun decode(json: String?): Map<String, String> {
        if (json.isNullOrEmpty()) return emptyMap()
        return try {
            val obj = JSONObject(json)
            val out = HashMap<String, String>(obj.length())
            obj.keys().forEach { k -> out[k] = obj.optString(k) }
            out
        } catch (e: Exception) {
            emptyMap()
        }
    }

    /** 换授权 meta 的持久化：{ "1.26.62.1": {"t":"stable","l":"去验证版"} } */
    private fun encodeMeta(map: Map<String, VerifyMeta>): String {
        val obj = JSONObject()
        map.forEach { (v, m) ->
            obj.put(v, JSONObject().put("t", m.type).put("l", m.label))
        }
        return obj.toString()
    }

    private fun decodeMeta(json: String?): Map<String, VerifyMeta> {
        if (json.isNullOrEmpty()) return emptyMap()
        return try {
            val obj = JSONObject(json)
            val out = HashMap<String, VerifyMeta>(obj.length())
            obj.keys().forEach { k ->
                val e = obj.optJSONObject(k) ?: return@forEach
                out[k] = VerifyMeta(e.optString("t", "stable"), e.optString("l"))
            }
            out
        } catch (e: Exception) {
            emptyMap()
        }
    }

    private fun decodeList(json: String?): List<String> {
        if (json.isNullOrEmpty()) return emptyList()
        return try {
            val arr = org.json.JSONArray(json)
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotEmpty() } }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** 日志门面：避免每个调用点写全限定名 */
    private object AppLogHolder {
        fun i(tag: String, msg: String) =
            com.mcstation.download.data.log.AppLog.i(tag, msg)

        fun e(tag: String, msg: String, e: Throwable? = null) =
            com.mcstation.download.data.log.AppLog.e(tag, msg, e)
    }
}
