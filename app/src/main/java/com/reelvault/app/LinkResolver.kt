package com.reelvault.app

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import kotlin.math.PI

/** Turns TikTok, X, YouTube Shorts and Instagram Reels links into something the feed can play. */
object LinkResolver {
    class LinkError(message: String) : Exception(message)

    enum class Platform(val label: String) {
        TIKTOK("TikTok"), X("X"), YOUTUBE("YouTube Shorts"), INSTAGRAM("Instagram Reels")
    }

    data class Parsed(val platform: Platform, val link: String, val id: String?, val author: String? = null)

    data class Resolved(
        val platform: Platform,
        val link: String,
        val videoUrl: String?,
        val embedUrl: String?,
        val cover: String?,
        val caption: String?,
        val author: String?,
    ) {
        fun toClip(): Clip = Clip(
            key = "link:$link",
            kind = if (videoUrl != null) Kind.VIDEO else Kind.EMBED,
            uri = videoUrl?.let(Uri::parse),
            embedUrl = embedUrl,
            link = link,
            cover = cover,
            handle = author ?: platform.label,
            caption = caption.orEmpty(),
            tag = if (videoUrl != null) "${platform.label} · not saved yet" else "${platform.label} · plays in their player",
            savable = videoUrl != null,
        )
    }

    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
    private const val APP_UA = "ReelVault/1.0 (Android; +https://github.com/reelvault)"

    private val X_HOSTS = setOf("x.com", "twitter.com", "fxtwitter.com", "vxtwitter.com", "fixupx.com", "fixvx.com")
    private val X_SHORT_HOSTS = setOf("t.co", "pic.x.com", "pic.twitter.com")
    private val RESERVED_X_PATHS = setOf("i", "web", "intent", "home", "explore", "search", "hashtag")

    fun parse(text: String): Parsed? {
        val urls = Regex("""https?://[^\s"'<>]+""", RegexOption.IGNORE_CASE).findAll(text).map { it.value }.toMutableList()
        if (urls.isEmpty() && Regex("""^[\w.-]+\.\w{2,}/""").containsMatchIn(text.trim())) urls += "https://" + text.trim()
        for (raw in urls) {
            val cleaned = raw.trimEnd(')', '.', ',', '!', '?')
            val (full, path, rawQuery) = splitUrl(cleaned) ?: continue
            val host = full
                .removePrefix("www.")
                .removePrefix("m.")
                .removePrefix("mobile.")
                .removePrefix("d.")
                .removePrefix("g.")
                .removePrefix("o.")

            if (full == "tiktok.com" || full.endsWith(".tiktok.com")) return Parsed(Platform.TIKTOK, cleaned, null)

            if (host in X_HOSTS) {
                val m = Regex("""^(?:/([A-Za-z0-9_]{1,30}))?/(?:status(?:es)?|i/videos(?:/tweet)?)/(\d+)""").find(path)
                    ?: Regex("""/(?:status(?:es)?|i/videos(?:/tweet)?)/(\d+)""").find(path)
                if (m != null) {
                    val id = m.groupValues.last()
                    val user = if (m.groupValues.size > 2) {
                        m.groupValues[1].takeIf { it.isNotBlank() && it.lowercase() !in RESERVED_X_PATHS }
                    } else null
                    return Parsed(Platform.X, cleaned, id, user)
                }
            }
            if (host in X_SHORT_HOSTS && path.length > 1) {
                return Parsed(Platform.X, cleaned, null, null)
            }
            if (host == "youtube.com" || host == "youtu.be" || host == "music.youtube.com") {
                val id = Regex("""/(?:shorts|embed|live)/([\w-]{11})""").find(path)?.groupValues?.get(1)
                    ?: (if (host == "youtu.be") Regex("""^/([\w-]{11})""").find(path)?.groupValues?.get(1) else null)
                    ?: rawQuery?.split("&")?.firstOrNull { it.startsWith("v=") }?.substringAfter("v=")
                if (id != null && Regex("""^[\w-]{11}$""").matches(id)) return Parsed(Platform.YOUTUBE, cleaned, id)
            }
            if (host == "instagram.com") {
                Regex("""/(?:reel|reels|p|tv)/([\w-]+)""").find(path)?.let {
                    return Parsed(Platform.INSTAGRAM, cleaned, it.groupValues[1])
                }
            }
        }
        return null
    }

    /** Lenient URL splitter that still works when query strings contain characters rejected by strict [URI]. */
    private fun splitUrl(url: String): Triple<String, String, String?>? {
        runCatching {
            val u = URI(url)
            val h = u.host?.lowercase()
            if (h != null) return Triple(h, u.path.orEmpty(), u.rawQuery)
        }
        return runCatching {
            val u = URL(url)
            val h = u.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return@runCatching null
            Triple(h, u.path.orEmpty(), u.query)
        }.getOrNull()
    }

    /** Blocking network call: run off the main thread. */
    fun resolve(text: String): Resolved {
        val p = parse(text) ?: throw LinkError("Paste a TikTok, Instagram Reel, YouTube Short or X (Twitter) video link.")
        return when (p.platform) {
            Platform.TIKTOK -> tiktok(p)
            Platform.X -> x(p)
            Platform.YOUTUBE -> Resolved(
                p.platform, p.link, null,
                "https://www.youtube.com/embed/${p.id}?autoplay=1&playsinline=1&loop=1&playlist=${p.id}&rel=0",
                "https://i.ytimg.com/vi/${p.id}/hqdefault.jpg", "YouTube Short", null,
            )
            Platform.INSTAGRAM -> Resolved(
                p.platform, p.link, null, "https://www.instagram.com/reel/${p.id}/embed/", null, "Instagram Reel", null,
            )
        }
    }

    private fun tiktok(p: Parsed): Resolved {
        val j = getJson("https://www.tikwm.com/api/?hd=1&url=" + URLEncoder.encode(p.link, "UTF-8"), BROWSER_UA)
        if (j.optInt("code", -1) != 0) {
            val msg = j.optString("msg").takeIf { it.isNotBlank() }
            throw LinkError(if (msg != null) "TikTok: $msg" else "Couldn't find a video at that TikTok link.")
        }
        val d = j.getJSONObject("data")
        fun abs(s: String?) = s?.takeIf { it.isNotBlank() }?.let { if (it.startsWith("http")) it else "https://www.tikwm.com$it" }
        val video = abs(d.optString("hdplay")) ?: abs(d.optString("play"))
            ?: throw LinkError("That TikTok is a photo slideshow, not a video.")
        val author = d.optJSONObject("author")?.optString("unique_id")?.takeIf { it.isNotBlank() }?.let { "@$it" }
        return Resolved(p.platform, p.link, video, null, abs(d.optString("cover")), d.optString("title").takeIf { it.isNotBlank() }, author)
    }

    private sealed class XAttempt {
        data class Found(val resolved: Resolved) : XAttempt()
        data object NoVideo : XAttempt()
        data object NotFound : XAttempt()
        data object TransientFailure : XAttempt()
    }

    private fun x(initial: Parsed): Resolved {
        val p = if (initial.id != null) initial else expandShortX(initial.link)
        val id = p.id ?: throw LinkError("Couldn't find an X post at that link.")

        var sawPostWithoutVideo = false
        var sawTransientFailure = false

        val attempts = sequenceOf(
            { xFromSyndication(p, id) },
            { xFromFxTwitter(p, id) },
            { xFromVxTwitter(p, id) },
        )
        for (attempt in attempts) {
            when (val res = attempt()) {
                is XAttempt.Found -> return res.resolved
                XAttempt.NoVideo -> sawPostWithoutVideo = true
                XAttempt.TransientFailure -> sawTransientFailure = true
                XAttempt.NotFound -> Unit
            }
        }

        if (sawPostWithoutVideo) throw LinkError("That post on X has no video.")
        if (sawTransientFailure) throw LinkError("X's video service is having trouble right now. Try again in a moment.")
        throw LinkError("Couldn't find that post on X. It may be private or deleted.")
    }

    private fun expandShortX(shortUrl: String): Parsed {
        var current = shortUrl
        repeat(5) {
            val c = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", BROWSER_UA)
                connectTimeout = 10_000
                readTimeout = 10_000
            }
            val next = try {
                val code = c.responseCode
                if (code in 300..399) c.getHeaderField("Location") else null
            } catch (_: IOException) {
                throw LinkError("Couldn't reach X to expand that short link. Check your connection.")
            } finally {
                c.disconnect()
            }
            if (next.isNullOrBlank()) return@repeat
            val resolvedUrl = runCatching { URL(URL(current), next).toString() }.getOrDefault(next)
            val parsed = parse(resolvedUrl)
            if (parsed?.platform == Platform.X && parsed.id != null) return parsed
            current = resolvedUrl
        }
        val parsed = parse(current)
        if (parsed?.platform == Platform.X && parsed.id != null) return parsed
        throw LinkError("Couldn't find an X video at that short link.")
    }

    /** X's first-party embed syndication endpoint (`cdn.syndication.twimg.com`). */
    private fun xFromSyndication(p: Parsed, id: String): XAttempt {
        val url = "https://cdn.syndication.twimg.com/tweet-result?id=$id&token=${syndicationToken(id)}&lang=en"
        val (code, body) = fetchRaw(url, BROWSER_UA) ?: return XAttempt.TransientFailure
        if (code == 404) return XAttempt.NotFound
        if (code >= 400) return XAttempt.TransientFailure
        val j = runCatching { JSONObject(body) }.getOrNull() ?: return XAttempt.TransientFailure
        val typeName = j.optString("__typename")
        if (typeName == "TweetTombstone" || j.length() == 0) return XAttempt.NotFound

        val mediaPick = pickSyndicationVideo(j.optJSONArray("mediaDetails"))
            ?: pickSyndicationTopVideo(j.optJSONObject("video"))
            ?: pickSyndicationVideo(j.optJSONObject("quoted_tweet")?.optJSONArray("mediaDetails"))

        if (mediaPick == null) {
            // Sensitive posts sometimes omit video_info on syndication; let fxtwitter/vxtwitter double-check.
            return if (j.optBoolean("possibly_sensitive", false)) XAttempt.NotFound else XAttempt.NoVideo
        }
        val (videoUrl, cover) = mediaPick
        val author = j.optJSONObject("user")?.optString("screen_name")?.takeIf { it.isNotBlank() }?.let { "@$it" }
            ?: p.author?.let { "@$it" }
        val caption = cleanXCaption(j.optString("text"))
        return XAttempt.Found(Resolved(p.platform, p.link, videoUrl, null, cover, caption, author))
    }

    private fun pickSyndicationVideo(mediaDetails: JSONArray?): Pair<String, String?>? {
        mediaDetails ?: return null
        var bestItem: JSONObject? = null
        for (i in 0 until mediaDetails.length()) {
            val m = mediaDetails.optJSONObject(i) ?: continue
            val t = m.optString("type")
            if (t == "video") {
                bestItem = m
                break
            }
            if (t == "animated_gif" && bestItem == null) bestItem = m
        }
        val item = bestItem ?: return null
        val variants = item.optJSONObject("video_info")?.optJSONArray("variants") ?: return null
        var bestUrl: String? = null
        var bestBitrate = -1L
        for (i in 0 until variants.length()) {
            val v = variants.optJSONObject(i) ?: continue
            if (v.optString("content_type") != "video/mp4") continue
            val u = v.optString("url").takeIf { it.isNotBlank() } ?: continue
            val br = v.optLong("bitrate", 0L)
            if (br >= bestBitrate) {
                bestBitrate = br
                bestUrl = u
            }
        }
        val url = bestUrl ?: return null
        val cover = item.optString("media_url_https").takeIf { it.isNotBlank() }
        return url to cover
    }

    private fun pickSyndicationTopVideo(video: JSONObject?): Pair<String, String?>? {
        video ?: return null
        val variants = video.optJSONArray("variants") ?: return null
        var bestUrl: String? = null
        for (i in 0 until variants.length()) {
            val v = variants.optJSONObject(i) ?: continue
            if (v.optString("type") == "video/mp4") {
                v.optString("src").takeIf { it.isNotBlank() }?.let { bestUrl = it }
            }
        }
        val url = bestUrl ?: return null
        return url to video.optString("poster").takeIf { it.isNotBlank() }
    }

    /** FxEmbed / FxTwitter API (`api.fxtwitter.com`). Handles sensitive/NSFW X videos as well. */
    private fun xFromFxTwitter(p: Parsed, id: String): XAttempt {
        val userSeg = p.author ?: "i"
        val (code, body) = fetchRaw("https://api.fxtwitter.com/$userSeg/status/$id", APP_UA) ?: return XAttempt.TransientFailure
        if (code == 404) return XAttempt.NotFound
        if (code >= 400) return XAttempt.TransientFailure
        val j = runCatching { JSONObject(body) }.getOrNull() ?: return XAttempt.TransientFailure
        val tweet = j.optJSONObject("tweet") ?: return XAttempt.NotFound

        val pick = pickFxVideo(tweet.optJSONObject("media"))
            ?: pickFxVideo(tweet.optJSONObject("quote")?.optJSONObject("media"))
            ?: return XAttempt.NoVideo
        val (videoUrl, cover) = pick
        val author = tweet.optJSONObject("author")?.optString("screen_name")?.takeIf { it.isNotBlank() }?.let { "@$it" }
            ?: p.author?.let { "@$it" }
        val caption = cleanXCaption(tweet.optString("text"))
        return XAttempt.Found(Resolved(p.platform, p.link, videoUrl, null, cover, caption, author))
    }

    private fun pickFxVideo(media: JSONObject?): Pair<String, String?>? {
        media ?: return null
        val videos = media.optJSONArray("videos") ?: media.optJSONArray("all") ?: return null
        if (videos.length() == 0) return null
        var chosen: JSONObject? = null
        for (i in 0 until videos.length()) {
            val v = videos.optJSONObject(i) ?: continue
            val t = v.optString("type")
            if (t == "video") {
                chosen = v
                break
            }
            if (t == "gif" && chosen == null) chosen = v
        }
        val video = chosen ?: return null
        var bestMp4: String? = null
        var bestBitrate = -1L
        val variants = video.optJSONArray("variants")
        if (variants != null) {
            for (i in 0 until variants.length()) {
                val v = variants.optJSONObject(i) ?: continue
                if (v.optString("content_type") != "video/mp4") continue
                val u = v.optString("url").takeIf { it.isNotBlank() } ?: continue
                val br = v.optLong("bitrate", 0L)
                if (br >= bestBitrate) {
                    bestBitrate = br
                    bestMp4 = u
                }
            }
        }
        if (bestMp4 == null) {
            val formats = video.optJSONArray("formats")
            if (formats != null) {
                for (i in 0 until formats.length()) {
                    val f = formats.optJSONObject(i) ?: continue
                    if (f.optString("container") != "mp4") continue
                    val u = f.optString("url").takeIf { it.isNotBlank() } ?: continue
                    val br = f.optLong("bitrate", 0L)
                    if (br >= bestBitrate) {
                        bestBitrate = br
                        bestMp4 = u
                    }
                }
            }
        }
        val direct = video.optString("url").takeIf { it.isNotBlank() && !it.contains(".m3u8") }
        val finalUrl = bestMp4 ?: direct ?: video.optString("url").takeIf { it.isNotBlank() } ?: return null
        val cover = video.optString("thumbnail_url").takeIf { it.isNotBlank() }
        return finalUrl to cover
    }

    /** BetterTwitFix / VxTwitter API (`api.vxtwitter.com`). Independent backup for normal & NSFW X videos. */
    private fun xFromVxTwitter(p: Parsed, id: String): XAttempt {
        val userSeg = p.author ?: "Twitter"
        val (code, body) = fetchRaw("https://api.vxtwitter.com/$userSeg/status/$id", APP_UA) ?: return XAttempt.TransientFailure
        if (code == 404) return XAttempt.NotFound
        if (code >= 400) return XAttempt.TransientFailure
        val trimmed = body.trimStart()
        if (!trimmed.startsWith("{")) return XAttempt.NotFound
        val j = runCatching { JSONObject(trimmed) }.getOrNull() ?: return XAttempt.TransientFailure
        if (j.optString("tweetID").isBlank() && !j.has("media_extended")) return XAttempt.NotFound

        val pick = pickVxVideo(j.optJSONArray("media_extended"))
            ?: pickVxVideo(j.optJSONObject("qrt")?.optJSONArray("media_extended"))
            ?: return XAttempt.NoVideo
        val (videoUrl, cover) = pick
        val author = j.optString("user_screen_name").takeIf { it.isNotBlank() }?.let { "@$it" }
            ?: p.author?.let { "@$it" }
        val caption = cleanXCaption(j.optString("text"))
        return XAttempt.Found(Resolved(p.platform, p.link, videoUrl, null, cover, caption, author))
    }

    private fun pickVxVideo(arr: JSONArray?): Pair<String, String?>? {
        arr ?: return null
        var chosen: JSONObject? = null
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val t = m.optString("type")
            if (t == "video") {
                chosen = m
                break
            }
            if (t == "gif" && chosen == null) chosen = m
        }
        val item = chosen ?: return null
        val url = item.optString("url").takeIf { it.isNotBlank() } ?: return null
        val cover = item.optString("thumbnail_url").takeIf { it.isNotBlank() }
        return url to cover
    }

    private fun cleanXCaption(raw: String?): String? =
        raw?.replace(Regex("""\s*https?://t\.co/\w+\s*$"""), "")?.trim()?.takeIf { it.isNotBlank() }

    /** Computes the base-36 syndication token matching X's embed script `((Number(id) / 1e15) * Math.PI).toString(36)`. */
    private fun syndicationToken(id: String): String {
        val value = (id.toDoubleOrNull() ?: return "42") / 1e15 * PI
        val digits = "0123456789abcdefghijklmnopqrstuvwxyz"
        val intPart = value.toLong()
        var frac = value - intPart
        val sb = StringBuilder(intPart.toString(36))
        repeat(10) {
            frac *= 36.0
            val d = frac.toInt().coerceIn(0, 35)
            sb.append(digits[d])
            frac -= d
        }
        return sb.toString().replace("0", "").ifEmpty { "42" }
    }

    private fun fetchRaw(url: String, userAgent: String): Pair<Int, String>? {
        val c = runCatching {
            (URL(url).openConnection() as HttpURLConnection).apply {
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Accept", "application/json")
                connectTimeout = 12_000
                readTimeout = 15_000
            }
        }.getOrNull() ?: return null
        return try {
            val code = c.responseCode
            val stream = if (code in 200..399) c.inputStream else c.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            code to body
        } catch (_: IOException) {
            null
        } finally {
            c.disconnect()
        }
    }

    private fun getJson(url: String, userAgent: String): JSONObject {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            setRequestProperty("User-Agent", userAgent)
            setRequestProperty("Accept", "application/json")
            connectTimeout = 15_000
            readTimeout = 20_000
        }
        try {
            val code = c.responseCode
            if (code == 404) throw LinkError("Couldn't find that video. It may be private or deleted.")
            if (code >= 400) throw LinkError("The video service answered $code. Try again in a moment.")
            return JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        } finally {
            c.disconnect()
        }
    }
}
