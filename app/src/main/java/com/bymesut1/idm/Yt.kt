package com.bymesut1.idm

import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class YFmt(
    val itag: Int, val url: String, val mime: String, val codecs: String,
    val w: Int, val h: Int, val label: String, val bitrate: Long, val size: Long
)

class YtResult(val title: String, val entries: List<Found>, val source: String)

/**
 * YouTube: önce uygulama istemcisi (ANDROID_VR) ile doğrudan akış adresleri alınır,
 * olmazsa Invidious. Video + ses ayrı gelir; Found.PAIR olarak indirilip birleştirilir.
 * NOT: YouTube bu yöntemleri sık değiştirir. Çalışmazsa VR_VERSION / VR_UA değerlerini güncelle.
 */
object Yt {
    const val VR_VERSION = "1.65.10"
    const val VR_UA = "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"

    // Invidious adresleri (hepsi AYNI ANDA denenir, ilk cevap veren kullanılır). İstersen kendi adresini ekle.
    private val invidious = listOf(
        "https://yt.chocolatemoo53.com",
        "https://yewtu.be",
        "https://inv.nadeko.net",
        "https://invidious.nerdvpn.de",
        "https://inv.tux.pizza",
        "https://invidious.privacyredirect.com"
    )

    // Doğrudan YouTube istemci profilleri (biri reddedilirse diğeri denenir)
    private class VrProfile(val version: String, val ua: String)

    private val vrProfiles = listOf(
        VrProfile(VR_VERSION, VR_UA),
        VrProfile(
            "1.60.19",
            "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
        )
    )

    fun videoId(url: String): String? =
        Regex("(?:[?&]v=|youtu\\.be/|/shorts/|/embed/|/live/)([A-Za-z0-9_-]{11})").find(url)?.groupValues?.get(1)

    /**
     * Hatasız veri alma: doğrudan YouTube istemcileri ve tüm Invidious adresleri AYNI ANDA denenir.
     * Doğrudan (aracısız, hızlı) sonuç gelirse hemen o kullanılır; yoksa ilk gelen Invidious sonucu
     * kısa bir bekleyişten sonra kullanılır. Hiçbiri olmazsa 3 tur daha denenir.
     */
    fun resolve(id: String): YtResult? {
        val ex = Executors.newCachedThreadPool()
        try {
            for (round in 0 until 3) {
                val r = raceOnce(ex, id)
                if (r != null) return r
                try {
                    Thread.sleep(1200)
                } catch (e: InterruptedException) {
                    return null
                }
            }
        } finally {
            ex.shutdownNow()
        }
        return null
    }

    private fun raceOnce(ex: java.util.concurrent.ExecutorService, id: String): YtResult? {
        val tasks = ArrayList<Pair<Int, () -> YtResult?>>()
        for (pr in vrProfiles) tasks.add(Pair<Int, () -> YtResult?>(0, { viaInnertube(id, pr) }))
        for (inst in invidious) tasks.add(Pair<Int, () -> YtResult?>(1, { viaInvidiousOne(inst, id) }))
        val cs = ExecutorCompletionService<Pair<Int, YtResult?>>(ex)
        for (t in tasks) {
            cs.submit(Callable {
                val r = try {
                    t.second()
                } catch (e: Exception) {
                    null
                }
                Pair(t.first, r)
            })
        }
        var directPending = tasks.count { it.first == 0 }
        var fallback: YtResult? = null
        var fallbackAt = 0L
        var done = 0
        val t0 = System.currentTimeMillis()
        while (done < tasks.size) {
            val now = System.currentTimeMillis()
            val waitMs = if (fallback != null) maxOf(0L, fallbackAt + 4000L - now) else 30000L - (now - t0)
            if (waitMs <= 0L && fallback == null) break
            val fut = cs.poll(waitMs, TimeUnit.MILLISECONDS) ?: break
            done++
            val pr = try {
                fut.get()
            } catch (e: Exception) {
                continue
            }
            if (pr.first == 0) directPending--
            val res = pr.second
            if (res != null && res.entries.isNotEmpty()) {
                if (pr.first == 0) return res
                if (fallback == null) {
                    fallback = res
                    fallbackAt = System.currentTimeMillis()
                }
            }
            if (fallback != null && directPending <= 0) return fallback
        }
        return fallback
    }

    private fun codecsOf(t: String): String =
        Regex("codecs=\"([^\"]*)\"").find(t)?.groupValues?.get(1) ?: ""

    private fun viaInnertube(id: String, pr: VrProfile): YtResult? {
        val client = JSONObject()
            .put("clientName", "ANDROID_VR")
            .put("clientVersion", pr.version)
            .put("deviceMake", "Oculus")
            .put("deviceModel", "Quest 3")
            .put("osName", "Android")
            .put("osVersion", "12L")
            .put("androidSdkVersion", 32)
            .put("userAgent", pr.ua)
            .put("hl", "en")
            .put("timeZone", "UTC")
            .put("utcOffsetMinutes", 0)
        val body = JSONObject()
            .put("context", JSONObject().put("client", client))
            .put("videoId", id)
            .put("contentCheckOk", true)
            .put("racyCheckOk", true)
            .put(
                "playbackContext",
                JSONObject().put("contentPlaybackContext", JSONObject().put("html5Preference", "HTML5_PREF_WANTS"))
            )
        val hdr = mapOf(
            "Content-Type" to "application/json",
            "X-YouTube-Client-Name" to "28",
            "X-YouTube-Client-Version" to pr.version,
            "Origin" to "https://www.youtube.com"
        )
        val k = Net.open(
            "https://www.youtube.com/youtubei/v1/player?prettyPrint=false", pr.ua, "", "",
            null, body.toString().toByteArray(), hdr, false, 8000, 12000
        )
        var txt = ""
        try {
            if (k.code != 200) return null
            txt = k.c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            k.c.disconnect()
        }
        val j = JSONObject(txt)
        if (j.optJSONObject("playabilityStatus")?.optString("status") != "OK") return null
        val title = j.optJSONObject("videoDetails")?.optString("title") ?: "YouTube"
        val sd = j.optJSONObject("streamingData") ?: return null
        val list = ArrayList<YFmt>()
        for (key in arrayOf("formats", "adaptiveFormats")) {
            val arr = sd.optJSONArray(key) ?: continue
            for (i in 0 until arr.length()) {
                val f = fmtOf(arr.getJSONObject(i))
                if (f != null) list.add(f)
            }
        }
        if (list.isEmpty()) return null
        val entries = ArrayList<Found>(build(title, list, pr.ua))
        entries.addAll(captionsOf(j, title, pr.ua))
        return YtResult(title, entries, "android_vr")
    }

    private fun captionsOf(j: JSONObject, title: String, ua: String?): List<Found> {
        val out = ArrayList<Found>()
        val arr = j.optJSONObject("captions")?.optJSONObject("playerCaptionsTracklistRenderer")
            ?.optJSONArray("captionTracks") ?: return out
        val base = U.safe(title).take(70)
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val bu = o.optString("baseUrl")
            if (bu.isEmpty()) continue
            val nm = o.optJSONObject("name")
            var label = nm?.optString("simpleText") ?: ""
            if (label.isEmpty()) label = nm?.optJSONArray("runs")?.optJSONObject(0)?.optString("text") ?: ""
            if (label.isEmpty()) label = o.optString("languageCode", "?")
            val url = bu.replace(Regex("&fmt=[^&]*"), "") + "&fmt=srt"
            out.add(
                Found(url, "$base [${U.safe(label)}].srt", "", Found.FILE, null,
                    "Altyazı ($label) • SRT • YouTube", -1L, ua, 1)
            )
        }
        return out
    }

    private fun fmtOf(o: JSONObject): YFmt? {
        val u = o.optString("url")
        if (u.isEmpty()) return null
        val mt = o.optString("mimeType")
        val at = o.optJSONObject("audioTrack")
        if (at != null && !at.optBoolean("audioIsDefault", true)) return null
        val h = o.optInt("height", 0)
        return YFmt(
            o.optInt("itag"), u, mt.substringBefore(';').trim(), codecsOf(mt),
            o.optInt("width", 0), h,
            o.optString("qualityLabel", if (h > 0) "${h}p" else ""),
            o.optLong("bitrate", 0L),
            o.optString("contentLength", "0").toLongOrNull() ?: 0L
        )
    }

    private fun viaInvidiousOne(inst: String, id: String): YtResult? {
        val c = java.net.URL("$inst/api/v1/videos/$id?local=true").openConnection() as java.net.HttpURLConnection
        try {
            c.connectTimeout = 8000
            c.readTimeout = 12000
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124.0 Mobile Safari/537.36")
            if (c.responseCode != 200) return null
            val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val title = j.optString("title", "YouTube")
            val list = ArrayList<YFmt>()
            for (key in arrayOf("formatStreams", "adaptiveFormats")) {
                val arr = j.optJSONArray(key) ?: continue
                for (i in 0 until arr.length()) {
                    val f = fmtOfInv(inst, arr.getJSONObject(i))
                    if (f != null) list.add(f)
                }
            }
            if (list.isEmpty()) return null
            val entries = ArrayList<Found>(build(title, list, null))
            val caps = j.optJSONArray("captions")
            if (caps != null) {
                for (i in 0 until caps.length()) {
                    val o = caps.getJSONObject(i)
                    var cu = o.optString("url")
                    if (cu.isEmpty()) continue
                    if (cu.startsWith("/")) cu = inst + cu
                    val lb = o.optString("label", o.optString("language_code", "?"))
                    entries.add(
                        Found(cu, "${U.safe(title).take(70)} [${U.safe(lb)}].vtt", "", Found.FILE, null,
                            "Altyazı ($lb) • VTT • YouTube", -1L, null, 1)
                    )
                }
            }
            return YtResult(title, entries, "invidious")
        } finally {
            c.disconnect()
        }
    }

    private fun fmtOfInv(inst: String, o: JSONObject): YFmt? {
        var u = o.optString("url")
        if (u.isEmpty()) return null
        if (u.startsWith("/")) u = inst + u
        val type = o.optString("type")
        val res = o.optString("resolution")
        val h = Regex("(\\d+)").find(res)?.groupValues?.get(1)?.toIntOrNull()
            ?: (o.optString("size").substringAfter('x', "").toIntOrNull() ?: 0)
        return YFmt(
            o.optInt("itag"), u, type.substringBefore(';').trim(), codecsOf(type), 0, h,
            o.optString("qualityLabel", if (h > 0) "${h}p" else ""),
            o.optString("bitrate", "0").toLongOrNull() ?: 0L,
            o.optString("clen", "0").toLongOrNull() ?: 0L
        )
    }

    private fun lab(f: YFmt): String = f.label.ifEmpty { if (f.h > 0) "${f.h}p" else "?" }

    private fun sz(n: Long): String = if (n > 0) " • ~" + U.fmt(n) else ""

    private fun pair(base: String, v: YFmt, a: YFmt, ext: String, ua: String?): Found {
        val size = if (v.size > 0 && a.size > 0) v.size + a.size else -1L
        val l = lab(v)
        return Found(
            v.url, "$base [$l].$ext", "", Found.PAIR, a.url,
            "$l • ${ext.uppercase()} • video+ses birleşik" + sz(size), size, ua, 1
        )
    }

    fun build(title: String, all: List<YFmt>, ua: String?): List<Found> {
        val out = ArrayList<Found>()
        val base = U.safe(title).take(70)
        val audioMp4 = all.filter { it.mime == "audio/mp4" }.maxByOrNull { it.bitrate }
        val audioWebm = all.filter { it.mime == "audio/webm" }.maxByOrNull { it.bitrate }
        val videos = all.filter { it.mime.startsWith("video/") }
        val adaptive = videos.filter { !it.codecs.contains(",") && it.h > 0 }
        val muxed = videos.filter { it.codecs.contains(",") }
        val heights = adaptive.map { it.h }.distinct().sortedDescending()
        for (h in heights) {
            val c = adaptive.filter { it.h == h }
            val mp4 = c.filter { it.mime == "video/mp4" && it.codecs.startsWith("avc1") }.maxByOrNull { it.bitrate }
            val webm = c.filter {
                it.mime == "video/webm" && (it.codecs.startsWith("vp9") || it.codecs.startsWith("vp09") || it.codecs.startsWith("vp8"))
            }.maxByOrNull { it.bitrate }
            if (mp4 != null && audioMp4 != null) out.add(pair(base, mp4, audioMp4, "mp4", ua))
            else if (webm != null && audioWebm != null) out.add(pair(base, webm, audioWebm, "webm", ua))
        }
        for (m in muxed.sortedByDescending { it.h }) {
            out.add(
                Found(
                    m.url, "$base [${lab(m)}].mp4", "", Found.FILE, null,
                    "${lab(m)} • ses+video hazır (MP4)" + sz(m.size), m.size, ua, 1
                )
            )
        }
        if (audioMp4 != null) {
            out.add(
                Found(
                    audioMp4.url, "$base [ses].m4a", "", Found.FILE, null,
                    "Sadece ses (M4A)" + sz(audioMp4.size), audioMp4.size, ua, 1
                )
            )
        }
        return out
    }
}
