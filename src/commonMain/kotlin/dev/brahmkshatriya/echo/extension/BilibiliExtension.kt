package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.Extension
import dev.brahmkshatriya.echo.dsl.extension
import dev.brahmkshatriya.echo.extension.bilibili.BilibiliApi
import dev.brahmkshatriya.echo.extension.bilibili.arr
import dev.brahmkshatriya.echo.extension.bilibili.asObj
import dev.brahmkshatriya.echo.extension.bilibili.bool
import dev.brahmkshatriya.echo.extension.bilibili.double
import dev.brahmkshatriya.echo.extension.bilibili.int
import dev.brahmkshatriya.echo.extension.bilibili.long
import dev.brahmkshatriya.echo.extension.bilibili.obj
import dev.brahmkshatriya.echo.extension.bilibili.str
import dev.brahmkshatriya.echo.extension.bilibili.strOrNull
import dev.brahmkshatriya.echo.models.Account
import dev.brahmkshatriya.echo.models.Album
import dev.brahmkshatriya.echo.models.Artist
import dev.brahmkshatriya.echo.models.AuthResult
import dev.brahmkshatriya.echo.models.ByteChunkReader
import dev.brahmkshatriya.echo.models.FormField
import dev.brahmkshatriya.echo.models.ItemAction
import dev.brahmkshatriya.echo.models.Lyrics
import dev.brahmkshatriya.echo.models.Playlist
import dev.brahmkshatriya.echo.models.Radio
import dev.brahmkshatriya.echo.models.SeekableByteStream
import dev.brahmkshatriya.echo.models.StandardFeedItem
import dev.brahmkshatriya.echo.models.StreamMedia
import dev.brahmkshatriya.echo.models.Streamable
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.toFeedPage
import dev.brahmkshatriya.echo.models.toImageSource
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

@Extension("bilibili")
val bilibili = extension {
    val showVideoVariant by settings.switch(
        key = "show_video_variant",
        title = "Include Video Variant",
        default = true,
        summary = "Include Music Video variant in track streams",
    )

    val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    val creds = credentials
    val httpClient = http
    val api = BilibiliApi(http, json)

    suspend fun rawMedia(url: String, mimeType: String, isVideo: Boolean = false): StreamMedia.Raw {
        val reqHeaders = mapOf(
            "User-Agent" to BilibiliApi.USER_AGENT,
            "Referer" to BilibiliApi.REFERER,
            "Origin" to "https://www.bilibili.com",
        )
        // Probe total size with a 1-byte Range GET (Akamai rejects HEAD with 403).
        val totalLength = runCatching {
            val probe = httpClient.get(url) {
                reqHeaders.forEach { (k, v) -> header(k, v) }
                header(HttpHeaders.Range, "bytes=0-0")
            }
            val cr = probe.headers[HttpHeaders.ContentRange]
            cr?.substringAfterLast('/')?.toLongOrNull()
                ?: probe.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        }.getOrNull()

        return StreamMedia.Raw(
            stream = HttpRangeByteStream(httpClient, url, reqHeaders, totalLength),
            mimeType = mimeType,
            isVideo = isVideo,
        )
    }

    onStart {
        api.setUserCookie(creds.get("bili_cookie"))
    }

    fun cleanTitle(raw: String): String = raw
        .replace(HTML_TAG_REGEX, "")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .trim()

    fun normalizeCover(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return if (url.startsWith("//")) "https:$url" else url
    }

    fun parseDuration(raw: JsonObject): Long? {
        val elem = raw["duration"] as? JsonPrimitive ?: return null
        elem.longOrNull?.let { return it * 1000L }
        val str = elem.contentOrNull?.trim() ?: return null
        val parts = str.split(":").mapNotNull { it.toLongOrNull() }
        return when (parts.size) {
            2 -> (parts[0] * 60 + parts[1]) * 1000L
            3 -> (parts[0] * 3600 + parts[1] * 60 + parts[2]) * 1000L
            else -> str.toLongOrNull()?.times(1000L)
        }
    }

    fun toTrack(obj: JsonObject): Track? {
        val bvid = obj.strOrNull("bvid") ?: return null
        val title = cleanTitle(obj.str("title", "Unknown Title"))
        val pic = normalizeCover(obj.strOrNull("pic") ?: obj.strOrNull("cover"))
        val owner = obj.obj("owner")
        val authorName = cleanTitle(
            obj.strOrNull("author") ?: owner?.strOrNull("name") ?: "Bilibili Artist"
        )
        val mid = obj.long("mid", owner?.long("mid") ?: 0L)
        val artist = Artist(
            id = mid.toString(),
            name = authorName,
            cover = normalizeCover(owner?.strOrNull("face"))?.toImageSource(),
        )
        return Track(
            id = bvid,
            title = title,
            type = Track.Type.Song,
            cover = pic?.toImageSource(),
            artists = listOf(artist),
            durationMs = parseDuration(obj),
            actions = setOf(ItemAction.Share),
        )
    }

    fun extractTracks(obj: JsonObject?): List<Track> {
        if (obj == null) return emptyList()
        val dataObj = obj.obj("data")
        val array = dataObj?.arr("list")
            ?: dataObj?.arr("item")
            ?: dataObj?.arr("archives")
            ?: obj.arr("data")
            ?: return emptyList()
        return array.mapNotNull { it.asObj()?.let(::toTrack) }.distinctBy { it.id }
    }

    fun section(id: String, title: String, tracks: List<Track>): StandardFeedItem.TrackList? =
        if (tracks.isEmpty()) null else StandardFeedItem.TrackList(id = id, title = title, tracks = tracks)

    home {
        feed {
            tabs("ranking" to "Music Charts", "popular" to "Popular & Trending")
            page { tab, _ ->
                val items = coroutineScope {
                    if (tab?.id == "popular") {
                        val trending = async { runCatching { api.getPopularVideos(1, 20) }.getOrNull() }
                        val rcmd = async { runCatching { api.getRecommendFeed() }.getOrNull() }
                        val precious = async { runCatching { api.getPreciousVideos() }.getOrNull() }
                        listOfNotNull(
                            section("trending", "Trending Now", extractTracks(trending.await())),
                            section("recommended", "Recommended For You", extractTracks(rcmd.await())),
                            section("classics", "All-Time Classics", extractTracks(precious.await())),
                        )
                    } else {
                        val top = async { runCatching { api.getMusicRanking() }.getOrNull() }
                        val origin = async { runCatching { api.getRegionRanking(28) }.getOrNull() }
                        val covers = async { runCatching { api.getRegionRanking(31) }.getOrNull() }
                        val vocaloid = async { runCatching { api.getRegionRanking(30) }.getOrNull() }
                        val live = async { runCatching { api.getRegionRanking(130) }.getOrNull() }
                        val fresh = async { runCatching { api.getNewVideos(3, 1, 20) }.getOrNull() }
                        listOfNotNull(
                            section("top_ranking", "Top Music Ranking", extractTracks(top.await())),
                            section("origin_ranking", "Original Music", extractTracks(origin.await())),
                            section("covers_ranking", "Top Covers", extractTracks(covers.await())),
                            section("vocaloid_ranking", "Vocaloid & Virtual Singer", extractTracks(vocaloid.await())),
                            section("live_ranking", "Live Performances", extractTracks(live.await())),
                            section("new_releases", "Latest Releases", extractTracks(fresh.await())),
                        )
                    }
                }
                items.toFeedPage()
            }
        }
    }

    search {
        feed { query ->
            page { _, cursor ->
                val trimmed = query.trim()
                if (trimmed.isEmpty()) {
                    val items = coroutineScope {
                        val ranking = async { runCatching { api.getMusicRanking() }.getOrNull() }
                        val origin = async { runCatching { api.getRegionRanking(28) }.getOrNull() }
                        val covers = async { runCatching { api.getRegionRanking(31) }.getOrNull() }
                        val classics = async { runCatching { api.getPreciousVideos() }.getOrNull() }
                        listOfNotNull(
                            section("search_trending", "Trending Music", extractTracks(ranking.await())),
                            section("search_origin", "Original Music", extractTracks(origin.await())),
                            section("search_covers", "Top Covers", extractTracks(covers.await())),
                            section("search_classics", "All-Time Classics", extractTracks(classics.await())),
                        )
                    }
                    items.toFeedPage()
                } else {
                    val page = cursor?.toIntOrNull() ?: 1
                    val resp = api.searchVideos(trimmed, page)
                    val results = resp.obj("data")?.arr("result").orEmpty()
                    val tracks = results.mapNotNull { elem ->
                        val item = elem.asObj() ?: return@mapNotNull null
                        val type = item.strOrNull("type") ?: item.strOrNull("result_type")
                        if (type == "video" || item.strOrNull("bvid") != null) toTrack(item) else null
                    }.distinctBy { it.id }
                    val items = tracks.map { StandardFeedItem.Media(it) }
                    items.toFeedPage(nextCursor = if (tracks.isNotEmpty() && page < 20) (page + 1).toString() else null)
                }
            }
        }
    }

    tracks {
        load { track ->
            val bvid = track.id.substringBefore(":")
            val data = api.getVideoView(bvid).obj("data") ?: return@load track
            val title = cleanTitle(data.str("title", track.title))
            val pic = normalizeCover(data.strOrNull("pic"))
            val owner = data.obj("owner")
            val artist = Artist(
                id = (owner?.long("mid") ?: 0L).toString(),
                name = cleanTitle(owner?.strOrNull("name") ?: "Bilibili Artist"),
                cover = normalizeCover(owner?.strOrNull("face"))?.toImageSource(),
            )
            val pages = data.arr("pages")
            val defaultCid = track.id.substringAfter(":", "").toLongOrNull()
                ?: pages?.firstOrNull()?.asObj()?.long("cid")
                ?: data.long("cid")

            val playDash = runCatching { api.getPlayUrl(bvid, defaultCid).obj("data")?.obj("dash") }.getOrNull()
            val streamables = mutableListOf<Streamable>()

            if (playDash != null) {
                playDash.obj("flac")?.obj("audio")?.let { flac ->
                    val kbps = (flac.long("bandwidth") / 1000L).toInt().takeIf { it > 0 } ?: 1411
                    streamables.add(
                        Streamable(
                            id = "$bvid:$defaultCid:${flac.int("id", 30251)}",
                            quality = 1000,
                            label = "Hi-Res Lossless (FLAC)",
                            bitrate = kbps,
                        )
                    )
                }
                playDash.obj("dolby")?.arr("audio")?.firstOrNull()?.asObj()?.let { dolby ->
                    val kbps = (dolby.long("bandwidth") / 1000L).toInt().takeIf { it > 0 } ?: 256
                    streamables.add(
                        Streamable(
                            id = "$bvid:$defaultCid:${dolby.int("id", 30250)}",
                            quality = 900,
                            label = "Dolby Atmos",
                            bitrate = kbps,
                        )
                    )
                }
                playDash.arr("audio").orEmpty().mapNotNull { it.asObj() }.forEach { audio ->
                    val id = audio.int("id")
                    val kbps = (audio.long("bandwidth") / 1000L).toInt().takeIf { it > 0 }
                    val (qualityScore, label) = when (id) {
                        30280 -> 800 to "High Quality"
                        30232 -> 500 to "Standard"
                        30216 -> 300 to "Data Saver"
                        else -> (kbps ?: 128) to "Audio ${kbps ?: ""}kbps".trim()
                    }
                    streamables.add(
                        Streamable(
                            id = "$bvid:$defaultCid:$id",
                            quality = qualityScore,
                            label = label,
                            bitrate = kbps ?: when (id) {
                                30280 -> 192
                                30232 -> 132
                                30216 -> 64
                                else -> 128
                            },
                        )
                    )
                }
            }

            if (streamables.isEmpty()) {
                streamables.add(Streamable(id = "$bvid:$defaultCid:30280", quality = 800, label = "High Quality", bitrate = 192))
                streamables.add(Streamable(id = "$bvid:$defaultCid:30232", quality = 500, label = "Standard", bitrate = 132))
                streamables.add(Streamable(id = "$bvid:$defaultCid:30216", quality = 300, label = "Data Saver", bitrate = 64))
            }

            if (showVideoVariant.value) {
                val videoKbps = (playDash?.arr("video")?.firstOrNull()?.asObj()?.long("bandwidth") ?: 0L)
                    .let { (it / 1000L).toInt().takeIf { k -> k > 0 } }
                streamables.add(
                    Streamable(
                        id = "$bvid:$defaultCid:video",
                        kind = Streamable.Kind.Video,
                        quality = 100, // Keep below all audio streams so audio is always auto-selected.
                        label = "Music Video",
                        bitrate = videoKbps,
                    )
                )
            }

            val album = if (pages != null && pages.size > 1) {
                Album(
                    id = bvid,
                    title = title,
                    cover = pic?.toImageSource(),
                    artists = listOf(artist),
                    trackCount = pages.size.toLong(),
                )
            } else null

            track.copy(
                title = title,
                cover = pic?.toImageSource() ?: track.cover,
                artists = listOf(artist),
                durationMs = data.long("duration") * 1000L,
                album = album,
                streamables = streamables.distinctBy { it.id },
                actions = setOf(ItemAction.Share),
            )
        }
        stream { _, streamable ->
            val parts = streamable.id.split(":")
            val bvid = parts[0]
            var cid = parts.getOrNull(1)?.toLongOrNull() ?: 0L
            if (cid == 0L) {
                val data = api.getVideoView(bvid).obj("data")
                cid = data?.arr("pages")?.firstOrNull()?.asObj()?.long("cid") ?: data?.long("cid") ?: 0L
            }
            val requested = parts.getOrNull(2)
            val playData = api.getPlayUrl(bvid, cid).obj("data")
                ?: error("Failed to load stream URLs for $bvid")
            val dash = playData.obj("dash")
            if (requested == "video") {
                val videoObj = dash?.arr("video")?.firstOrNull()?.asObj()
                val videoUrl = videoObj?.let { it.strOrNull("baseUrl") ?: it.strOrNull("base_url") }
                if (!videoUrl.isNullOrEmpty()) {
                    val mime = videoObj.strOrNull("mimeType") ?: videoObj.strOrNull("mime_type") ?: "video/mp4"
                    return@stream rawMedia(videoUrl, mime, isVideo = true)
                }
            }

            val audios = buildList {
                dash?.obj("flac")?.obj("audio")?.let(::add)
                dash?.obj("dolby")?.arr("audio")?.forEach { it.asObj()?.let(::add) }
                dash?.arr("audio")?.forEach { it.asObj()?.let(::add) }
            }
            val targetId = requested?.toIntOrNull()
            val selected = targetId?.let { id -> audios.firstOrNull { it.int("id") == id } }
                ?: audios.maxByOrNull { it.long("bandwidth") }
            val audioUrl = selected?.let { it.strOrNull("baseUrl") ?: it.strOrNull("base_url") }
            if (!audioUrl.isNullOrEmpty()) {
                val mime = selected.strOrNull("mimeType") ?: selected.strOrNull("mime_type") ?: "audio/mp4"
                return@stream rawMedia(audioUrl, mime, isVideo = false)
            }

            val durl = playData.arr("durl")?.firstOrNull()?.asObj()?.strOrNull("url")
            if (!durl.isNullOrEmpty()) {
                return@stream rawMedia(durl, "video/mp4", isVideo = false)
            }

            error("No playable audio stream returned by Bilibili")
        }
        feed { track ->
            page { _, _ ->
                val tracks = runCatching {
                    extractTracks(api.getRelatedVideos(track.id.substringBefore(":")))
                }.getOrDefault(emptyList())
                listOfNotNull(section("related", "Recommended / Similar", tracks)).toFeedPage()
            }
        }
    }

    albums {
        load { album ->
            val data = api.getVideoView(album.id).obj("data") ?: return@load album
            val pages = data.arr("pages")
            album.copy(
                title = cleanTitle(data.str("title", album.title)),
                cover = normalizeCover(data.strOrNull("pic"))?.toImageSource() ?: album.cover,
                trackCount = pages?.size?.toLong(),
            )
        }
        tracks { album, _ ->
            val data = api.getVideoView(album.id).obj("data") ?: return@tracks emptyList<Track>().toFeedPage()
            val pages = data.arr("pages") ?: return@tracks emptyList<Track>().toFeedPage()
            val pic = normalizeCover(data.strOrNull("pic"))?.toImageSource()
            val owner = data.obj("owner")
            val artist = Artist(
                id = (owner?.long("mid") ?: 0L).toString(),
                name = cleanTitle(owner?.strOrNull("name") ?: "Bilibili Artist"),
                cover = normalizeCover(owner?.strOrNull("face"))?.toImageSource(),
            )
            pages.mapIndexedNotNull { idx, elem ->
                val p = elem.asObj() ?: return@mapIndexedNotNull null
                val cid = p.long("cid")
                Track(
                    id = "${album.id}:$cid",
                    title = cleanTitle(p.str("part", "Part ${idx + 1}")),
                    cover = pic,
                    artists = listOf(artist),
                    album = album,
                    durationMs = p.long("duration") * 1000L,
                    actions = setOf(ItemAction.Share),
                )
            }.toFeedPage()
        }
    }

    playlists {
        load { it }
        tracks { playlist, cursor ->
            val mediaId = playlist.id.toLongOrNull() ?: return@tracks emptyList<Track>().toFeedPage()
            val page = cursor?.toIntOrNull() ?: 1
            val data = api.getFavoriteFolderItems(mediaId, page).obj("data")
            val tracks = data?.arr("medias").orEmpty().mapNotNull { it.asObj()?.let(::toTrack) }
            val hasMore = data?.bool("has_more") == true
            tracks.toFeedPage(nextCursor = if (hasMore) (page + 1).toString() else null)
        }
    }

    artists {
        load { artist ->
            val mid = artist.id.toLongOrNull() ?: return@load artist
            val data = runCatching { api.getUpInfo(mid).obj("data") }.getOrNull() ?: return@load artist
            artist.copy(
                name = cleanTitle(data.str("name", artist.name)),
                cover = normalizeCover(data.strOrNull("face"))?.toImageSource() ?: artist.cover,
                bio = data.strOrNull("sign"),
            )
        }
        feed { artist ->
            page { _, cursor ->
                val mid = artist.id.toLongOrNull() ?: return@page emptyList<StandardFeedItem>().toFeedPage()
                val page = cursor?.toIntOrNull() ?: 1
                val data = api.getUpVideos(mid, page).obj("data")
                val vlist = data?.obj("list")?.arr("vlist").orEmpty()
                val tracks = vlist.mapNotNull { it.asObj()?.let(::toTrack) }
                val count = data?.obj("page")?.int("count") ?: 0
                val hasMore = tracks.isNotEmpty() && page * 30 < count
                listOfNotNull(section("up_videos_$page", "Uploads - Page $page", tracks))
                    .toFeedPage(nextCursor = if (hasMore) (page + 1).toString() else null)
            }
        }
    }

    radio {
        from { item, _ ->
            val cover = when (item) {
                is Track -> item.cover
                is Album -> item.cover
                is Artist -> item.cover
                is Playlist -> item.cover
                else -> null
            }
            Radio(id = item.id, title = "${item.title} Radio", cover = cover)
        }
        tracks { radio, _ ->
            extractTracks(api.getRelatedVideos(radio.id.substringBefore(":"))).toFeedPage()
        }
    }

    lyrics {
        forTrack { track, _ ->
            listOf(
                Lyrics(
                    id = track.id,
                    title = track.title,
                    subtitle = track.artists.firstOrNull()?.name,
                )
            ).toFeedPage()
        }
        load { lyrics ->
            val bvid = lyrics.id.substringBefore(":")
            val cid = lyrics.id.substringAfter(":", "").toLongOrNull()
                ?: api.getVideoView(bvid).obj("data")?.long("cid")
                ?: 0L
            if (cid == 0L) return@load lyrics

            val subtitleCandidates = runCatching {
                api.getSubtitles(bvid, cid)
                    .obj("data")?.obj("subtitle")?.arr("subtitles")
                    .orEmpty()
                    .mapNotNull { it.asObj() }
                    .filter { !it.strOrNull("subtitle_url").isNullOrBlank() }
                    .sortedWith(
                        compareByDescending<JsonObject> {
                            val lan = it.str("lan").lowercase()
                            when {
                                lan.startsWith("zh-cn") || lan.startsWith("zh-hans") -> 4
                                lan.startsWith("en") -> 3
                                lan.startsWith("ai-") -> 1
                                else -> 2
                            }
                        }
                    )
            }.getOrDefault(emptyList())

            for (candidate in subtitleCandidates) {
                val normalized = normalizeCover(candidate.strOrNull("subtitle_url")) ?: continue
                val bodyArray = runCatching { api.getJson(normalized).arr("body") }.getOrNull() ?: continue
                val lines = bodyArray.mapNotNull { elem ->
                    val item = elem.asObj() ?: return@mapNotNull null
                    val text = item.strOrNull("content") ?: return@mapNotNull null
                    val fromMs = (item.double("from") * 1000).toLong()
                    val toMs = (item.double("to", item.double("from") + 2.0) * 1000).toLong()
                    Lyrics.LineLyric(fromMs, maxOf(toMs, fromMs + 500), text)
                }
                if (lines.isNotEmpty()) {
                    return@load lyrics.copy(content = Lyrics.Line(lines))
                }
            }
            lyrics
        }
    }

    library {
        feed {
            page { _, _ ->
                val nav = runCatching { api.getUserProfile().obj("data") }.getOrNull()
                if (nav?.bool("isLogin") != true) return@page emptyList<StandardFeedItem>().toFeedPage()
                val mid = nav.long("mid")
                val list = api.getUserFavoriteFolders(mid).obj("data")?.arr("list").orEmpty()
                val playlists = list.mapNotNull { elem ->
                    val f = elem.asObj() ?: return@mapNotNull null
                    Playlist(
                        id = f.long("id").toString(),
                        title = cleanTitle(f.str("title", "Favorites")),
                        isEditable = false,
                        trackCount = f.long("media_count"),
                    )
                }
                if (playlists.isEmpty()) emptyList<StandardFeedItem>().toFeedPage()
                else listOf(
                    StandardFeedItem.Section(
                        id = "user_favorites",
                        title = "My Favorite Playlists",
                        items = playlists,
                    )
                ).toFeedPage()
            }
        }
    }

    auth {
        onAccountChanged { account ->
            if (account == null) {
                api.setUserCookie(null)
            } else {
                api.setUserCookie(creds.get("bili_cookie"))
            }
        }
        formLogin("cookie_login", "Login via SESSDATA Cookie") {
            field("sessdata", "SESSDATA Cookie Value", FormField.FieldType.Password, required = true)
            onSubmit { values ->
                val sessdata = values["sessdata"]?.trim()?.takeIf { it.isNotEmpty() }
                    ?: error("SESSDATA is required")
                val cookie = "SESSDATA=$sessdata"
                api.setUserCookie(cookie)
                val navData = api.getUserProfile().obj("data")
                    ?: error("Invalid SESSDATA or failed to get profile")
                check(navData.bool("isLogin")) { "Bilibili rejected this SESSDATA token" }
                val account = Account(
                    id = navData.long("mid").toString(),
                    name = navData.str("uname", "Bilibili User"),
                    avatar = normalizeCover(navData.strOrNull("face"))?.toImageSource(),
                )
                AuthResult(account, secrets = mapOf("bili_cookie" to cookie))
            }
        }
    }

    actions {
        share { item ->
            "https://www.bilibili.com/video/${item.id.substringBefore(":")}"
        }
    }
}

private class HttpRangeByteStream(
    private val http: HttpClient,
    private val url: String,
    private val requestHeaders: Map<String, String>,
    override val contentLength: Long?,
) : SeekableByteStream {
    override val seekable: Boolean = true

    override suspend fun open(offset: Long, length: Long?): ByteChunkReader {
        val endLimit = when {
            length != null && contentLength != null -> minOf(offset + length, contentLength)
            length != null -> offset + length
            else -> contentLength
        }
        return object : ByteChunkReader {
            private var pos = offset.coerceAtLeast(0L)
            private var chunk: ByteArray = ByteArray(0)
            private var chunkPos = 0
            private var eof = false

            override suspend fun read(maxBytes: Int): ByteArray? {
                if (eof) return null
                if (chunkPos >= chunk.size) {
                    if (endLimit != null && pos >= endLimit) return null
                    val requestEnd = if (endLimit != null) {
                        minOf(pos + CHUNK_FETCH_BYTES, endLimit) - 1L
                    } else {
                        pos + CHUNK_FETCH_BYTES - 1L
                    }
                    if (requestEnd < pos) return null

                    val response = http.get(url) {
                        requestHeaders.forEach { (k, v) -> header(k, v) }
                        header(HttpHeaders.Range, "bytes=$pos-$requestEnd")
                    }
                    if (response.status.value == 416) {
                        eof = true
                        return null
                    }
                    check(response.status.value in 200..299) { "HTTP ${response.status.value} for stream" }
                    val channel = response.bodyAsChannel()
                    val expected = (requestEnd - pos + 1).toInt()
                    val buffer = ByteArray(expected)
                    var filled = 0
                    while (filled < expected) {
                        val n = channel.readAvailable(buffer, filled, expected - filled)
                        if (n <= 0) break
                        filled += n
                    }
                    if (filled == 0) {
                        eof = true
                        return null
                    }
                    chunk = if (filled == buffer.size) buffer else buffer.copyOf(filled)
                    chunkPos = 0
                    pos += filled
                    if (response.status.value == 200 || filled < expected) {
                        eof = true
                    }
                }
                val take = minOf(maxBytes.coerceIn(1, 64 * 1024), chunk.size - chunkPos)
                return chunk.copyOfRange(chunkPos, chunkPos + take).also { chunkPos += take }
            }

            override suspend fun close() {
                eof = true
                chunk = ByteArray(0)
            }
        }
    }

    private companion object {
        // Bounded range fetch avoids buffering an entire 1h+ file before playback starts.
        const val CHUNK_FETCH_BYTES = 512L * 1024L
    }
}

private val HTML_TAG_REGEX = Regex("<.*?>")
