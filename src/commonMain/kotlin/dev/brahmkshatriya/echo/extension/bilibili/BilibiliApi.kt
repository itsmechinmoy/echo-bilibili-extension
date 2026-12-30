@file:OptIn(kotlin.time.ExperimentalTime::class)

package dev.brahmkshatriya.echo.extension.bilibili

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.encodeURLQueryComponent
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

internal class BilibiliApi(
    private val http: HttpClient,
    private val json: Json,
) {
    private val cookieStore = mutableMapOf<String, String>()
    private var userCookie: String? = null
    private var cachedMixinKey: String? = null
    private var mixinKeyFetchedAt: Long = 0L

    fun setUserCookie(raw: String?) {
        userCookie = raw?.takeIf { it.isNotBlank() }
        if (!raw.isNullOrBlank()) {
            raw.split(";").forEach { part ->
                val eq = part.indexOf('=')
                if (eq > 0) {
                    val k = part.substring(0, eq).trim()
                    val v = part.substring(eq + 1).trim()
                    if (k.isNotEmpty() && v.isNotEmpty()) cookieStore[k] = v
                }
            }
        }
    }

    private fun cookieHeader(): String {
        userCookie?.let { return it }
        return cookieStore.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    suspend fun getJson(url: String): JsonObject {
        val cookie = cookieHeader()
        val response = http.get(url) {
            header("User-Agent", USER_AGENT)
            header("Referer", REFERER)
            if (cookie.isNotBlank()) header("Cookie", cookie)
        }
        response.headers.getAll(HttpHeaders.SetCookie)?.forEach { sc ->
            val pair = sc.substringBefore(';').trim()
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = pair.substring(0, eq).trim()
                val v = pair.substring(eq + 1).trim()
                if (k.isNotEmpty() && v.isNotEmpty()) cookieStore[k] = v
            }
        }
        val body = response.bodyAsText()
        check(body.isNotBlank()) { "Empty response from $url" }
        return json.parseToJsonElement(body).jsonObject
    }

    private suspend fun ensureGuestIdentity() {
        if ("buvid3" in cookieStore) return
        try {
            val obj = getJson("https://api.bilibili.com/x/frontend/finger/spi")
            if (obj.int("code") == 0) {
                val data = obj.obj("data")
                data?.str("b_3")?.takeIf { it.isNotEmpty() }?.let { cookieStore["buvid3"] = it }
                data?.str("b_4")?.takeIf { it.isNotEmpty() }?.let { cookieStore["buvid4"] = it }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private suspend fun getMixinKey(forceRefresh: Boolean = false): String {
        val now = Clock.System.now().toEpochMilliseconds()
        if (!forceRefresh && cachedMixinKey != null && now - mixinKeyFetchedAt < 3_600_000L) {
            return cachedMixinKey!!
        }
        ensureGuestIdentity()
        val obj = getJson("https://api.bilibili.com/x/web-interface/nav")
        val wbi = obj.obj("data")?.obj("wbi_img") ?: error("Nav response has no wbi_img")
        val imgKey = wbi.str("img_url").substringAfterLast('/').substringBefore('.')
        val subKey = wbi.str("sub_url").substringAfterLast('/').substringBefore('.')
        val raw = imgKey + subKey
        check(raw.length >= 64) { "Combined WBI key too short" }
        val key = buildString {
            for (i in 0 until 32) append(raw[MIXIN_KEY_ENC_TAB[i]])
        }
        cachedMixinKey = key
        mixinKeyFetchedAt = now
        return key
    }

    private suspend fun signWbi(params: Map<String, String>): String {
        val mixinKey = getMixinKey()
        val sorted = params.toMutableMap().apply {
            put("wts", Clock.System.now().epochSeconds.toString())
        }.entries.sortedBy { it.key }

        val queryStr = sorted.joinToString("&") { (k, v) ->
            val cleanVal = v.filter { it !in "!'()*" }
            "${k.encodeURLQueryComponent()}=${cleanVal.encodeURLQueryComponent()}"
        }
        val wRid = Md5.hex((queryStr + mixinKey).encodeToByteArray())
        return "$queryStr&w_rid=$wRid"
    }

    suspend fun searchVideos(keyword: String, page: Int = 1, order: String = "totalrank"): JsonObject {
        ensureGuestIdentity()
        val q = signWbi(
            mapOf(
                "keyword" to keyword,
                "search_type" to "video",
                "page" to page.toString(),
                "order" to order,
            )
        )
        return getJson("https://api.bilibili.com/x/web-interface/wbi/search/type?$q")
    }

    suspend fun getMusicRanking(): JsonObject {
        ensureGuestIdentity()
        return getJson("https://api.bilibili.com/x/web-interface/ranking/v2?rid=3&type=all")
    }

    suspend fun getRegionRanking(rid: Int, day: Int = 3): JsonObject {
        ensureGuestIdentity()
        return getJson("https://api.bilibili.com/x/web-interface/ranking/region?rid=$rid&day=$day")
    }

    suspend fun getPreciousVideos(): JsonObject {
        ensureGuestIdentity()
        return getJson("https://api.bilibili.com/x/web-interface/popular/precious")
    }

    suspend fun getRecommendFeed(): JsonObject {
        ensureGuestIdentity()
        return getJson("https://api.bilibili.com/x/web-interface/index/top/feed/rcmd?fresh_type=4&feed_version=V8&brush=0")
    }

    suspend fun getNewVideos(rid: Int = 3, page: Int = 1, pageSize: Int = 20): JsonObject {
        ensureGuestIdentity()
        return getJson("https://api.bilibili.com/x/web-interface/newlist?rid=$rid&pn=$page&ps=$pageSize")
    }

    suspend fun getPopularVideos(page: Int = 1, pageSize: Int = 20): JsonObject {
        ensureGuestIdentity()
        return getJson("https://api.bilibili.com/x/web-interface/popular?ps=$pageSize&pn=$page")
    }

    suspend fun getVideoView(bvid: String): JsonObject {
        ensureGuestIdentity()
        val q = signWbi(mapOf("bvid" to bvid))
        return getJson("https://api.bilibili.com/x/web-interface/wbi/view?$q")
    }

    suspend fun getPlayUrl(bvid: String, cid: Long, fnval: Int = 4048): JsonObject {
        ensureGuestIdentity()
        val q = signWbi(
            mapOf(
                "bvid" to bvid,
                "cid" to cid.toString(),
                "fnval" to fnval.toString(),
                "fnver" to "0",
                "qn" to "80",
            )
        )
        return getJson("https://api.bilibili.com/x/player/wbi/playurl?$q")
    }

    suspend fun getRelatedVideos(bvid: String): JsonObject {
        ensureGuestIdentity()
        return getJson("https://api.bilibili.com/x/web-interface/archive/related?bvid=$bvid")
    }

    suspend fun getUpInfo(mid: Long): JsonObject {
        ensureGuestIdentity()
        val q = signWbi(mapOf("mid" to mid.toString()))
        return getJson("https://api.bilibili.com/x/space/wbi/acc/info?$q")
    }

    suspend fun getUpVideos(mid: Long, page: Int = 1, pageSize: Int = 30): JsonObject {
        ensureGuestIdentity()
        val q = signWbi(
            mapOf(
                "mid" to mid.toString(),
                "pn" to page.toString(),
                "ps" to pageSize.toString(),
                "order" to "pubdate",
            )
        )
        return getJson("https://api.bilibili.com/x/space/wbi/arc/search?$q")
    }

    suspend fun getUserFavoriteFolders(mid: Long): JsonObject {
        ensureGuestIdentity()
        return getJson("https://api.bilibili.com/x/v3/fav/folder/created/list-all?up_mid=$mid")
    }

    suspend fun getFavoriteFolderItems(mediaId: Long, page: Int = 1, pageSize: Int = 20): JsonObject {
        ensureGuestIdentity()
        return getJson("https://api.bilibili.com/x/v3/fav/resource/list?media_id=$mediaId&pn=$page&ps=$pageSize&platform=web&order=mtime&type=0")
    }

    suspend fun getSubtitles(bvid: String, cid: Long): JsonObject {
        ensureGuestIdentity()
        return getJson("https://api.bilibili.com/x/player/v2?cid=$cid&bvid=$bvid")
    }

    suspend fun getUserProfile(): JsonObject {
        ensureGuestIdentity()
        return getJson("https://api.bilibili.com/x/web-interface/nav")
    }

    companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        const val REFERER = "https://www.bilibili.com/"

        private val MIXIN_KEY_ENC_TAB = intArrayOf(
            46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35, 27, 43, 5, 49, 33, 9, 42, 19, 29,
            28, 14, 39, 12, 38, 41, 13, 37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4, 22, 25,
            54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52,
        )
    }
}

internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
internal fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray
internal fun JsonObject.str(key: String, default: String = ""): String =
    (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull ?: default
internal fun JsonObject.strOrNull(key: String): String? =
    (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
internal fun JsonObject.int(key: String, default: Int = 0): Int =
    (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull ?: default
internal fun JsonObject.long(key: String, default: Long = 0L): Long =
    (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.longOrNull ?: default
internal fun JsonObject.double(key: String, default: Double = 0.0): Double =
    (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.doubleOrNull ?: default
internal fun JsonObject.bool(key: String, default: Boolean = false): Boolean =
    (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.booleanOrNull ?: default
internal fun JsonElement?.asObj(): JsonObject? = this as? JsonObject
