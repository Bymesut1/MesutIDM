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
 * YouTube çözücü (çok yöntemli):
 *  1) ANDROID_VR  : doğrudan video+ses akış adresleri (n-parametresi yok, hızlı)
 *  2) IOS         : HLS manifest (master m3u8) + varsa doğrudan adresler
 *  3) Sayfa içi   : WebView'in kendi çerez/oturumuyla aynı istekler (MainActivity -> PAGE_JS)
 *  4) Invidious   : son çare
 * Hepsi AYNI ANDA denenir; sonuçlar birleştirilir. Hata nedeni (LOGIN_REQUIRED, bot kontrolü vb.)
 * lastError ve ağ günlüğüne (⋮ -> Ağ günlüğü) yazılır, böylece "neden bulunamadı" görünür.
 * NOT: YouTube bu yöntemleri sık değiştirir. Çalışmazsa PROFILES içindeki sürümleri güncelle.
 */
object Yt {
    const val VR_VERSION = "1.65.10"
    const val VR_UA = "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"

    @Volatile var log: ((String) -> Unit)? = null
    @Volatile var lastError: String = ""
    private val errs = java.util.concurrent.ConcurrentLinkedQueue<String>()

    private fun lg(s: String) {
        try { log?.invoke(s) } catch (e: Exception) {}
    }

    fun err(tag: String, s: String) {
        val m = "$tag: $s"
        errs.add(m)
        lg(m)
    }

    // Invidious adresleri (son çare; çoğu zaman kapalıdır). İstersen kendi adresini ekle.
    private val invidious = listOf(
        "https://yt.chocolatemoo53.com",
        "https://yewtu.be",
        "https://inv.nadeko.net",
        "https://invidious.nerdvpn.de",
        "https://inv.tux.pizza",
        "https://invidious.privacyredirect.com"
    )

    // Doğrudan YouTube istemci profilleri (hepsi aynı anda denenir)
    class Prof(
        val tag: String, val name: String, val version: String, val id: String, val ua: String,
        val make: String, val model: String, val os: String, val osVer: String, val sdk: Int
    )

    val PROFILES = listOf(
        Prof("vr", "ANDROID_VR", VR_VERSION, "28", VR_UA, "Oculus", "Quest 3", "Android", "12L", 32),
        Prof(
            "vr2", "ANDROID_VR", "1.60.19", "28",
            "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
            "Oculus", "Quest 3", "Android", "12L", 32
        ),
        Prof(
            "ios", "IOS", "20.10.4", "5",
            "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
            "Apple", "iPhone16,2", "iPhone", "18.3.2.22D82", 0
        )
    )

    fun videoId(url: String): String? =
        Regex("(?:[?&]v=|youtu\\.be/|/shorts/|/embed/|/live/)([A-Za-z0-9_-]{11})").find(url)?.groupValues?.get(1)

    /**
     * Doğrudan istemciler + Invidious AYNI ANDA. Doğrudan sonuçlar birleştirilir; hiçbiri yoksa Invidious.
     * En fazla 2 tur; her tur en çok ~20 sn.
     */
    fun resolve(id: String, visitorData: String = ""): YtResult? {
        errs.clear()
        val ex = Executors.newCachedThreadPool()
        try {
            // 0) NewPipe çıkarıcısı (öncelikli kaynak). En çok 30 sn beklenir.
            try {
                val np = ex.submit(Callable<YtResult?> { Np.resolve(id) }).get(30, TimeUnit.SECONDS)
                if (np != null && np.entries.isNotEmpty()) return np
            } catch (e: Exception) {
                err("np", "zaman aşımı/hata " + (e.message ?: "").take(60))
            }
            // NewPipe olmadıysa: ANDROID_VR / IOS / Invidious yarışı
            for (round in 0 until 2) {
                val r = raceOnce(ex, id, visitorData)
                if (r != null) return r
                try {
                    Thread.sleep(1000)
                } catch (e: InterruptedException) {
                    return null
                }
            }
        } finally {
            ex.shutdownNow()
            lastError = errs.joinToString(" | ").take(300)
        }
        return null
    }

    private fun raceOnce(ex: java.util.concurrent.ExecutorService, id: String, vd: String): YtResult? {
        val tasks = ArrayList<Pair<Int, () -> YtResult?>>()
        for (pr in PROFILES) tasks.add(Pair<Int, () -> YtResult?>(0, { viaInnertube(id, pr, vd) }))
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
        val direct = ArrayList<YtResult>()
        var fallback: YtResult? = null
        var firstOkAt = 0L
        var done = 0
        val t0 = System.currentTimeMillis()
        while (done < tasks.size) {
            val now = System.currentTimeMillis()
            // doğrudan sonuç geldiyse diğer doğrudan istemcileri en çok 5 sn bekle (birleştirmek için)
            val waitMs = when {
                direct.isNotEmpty() -> firstOkAt + 5000L - now
                fallback != null -> 4000L
                else -> 20000L - (now - t0)
            }
            if (waitMs <= 0L) break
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
                if (pr.first == 0) {
                    if (direct.isEmpty()) firstOkAt = System.currentTimeMillis()
                    direct.add(res)
                } else if (fallback == null) {
                    fallback = res
                }
            }
            if (direct.isNotEmpty() && directPending <= 0) break
            if (direct.isEmpty() && fallback != null && directPending <= 0) break
        }
        if (direct.isNotEmpty()) return merge(direct)
        return fallback
    }

    /** Birden çok istemcinin sonucunu tek listede birleştir (aynı adres/ad tekrarlanmaz). */
    fun merge(list: List<YtResult>): YtResult {
        val seen = HashSet<String>()
        val out = ArrayList<Found>()
        for (r in list) {
            for (f in r.entries) {
                if (seen.add(f.url + (f.audioUrl ?: ""))) out.add(f)
            }
        }
        // en iyi (pri) ve çözünürlüğe göre sıra korunur; aynı adlı olanlara kaynak ekle
        return YtResult(list[0].title, out, list.joinToString("+") { it.source })
    }

    private fun codecsOf(t: String): String =
        Regex("codecs=\"([^\"]*)\"").find(t)?.groupValues?.get(1) ?: ""

    private fun viaInnertube(id: String, pr: Prof, vd: String): YtResult? {
        val client = JSONObject()
            .put("clientName", pr.name)
            .put("clientVersion", pr.version)
            .put("deviceMake", pr.make)
            .put("deviceModel", pr.model)
            .put("osName", pr.os)
            .put("osVersion", pr.osVer)
            .put("userAgent", pr.ua)
            .put("hl", "en")
            .put("gl", "US")
            .put("timeZone", "UTC")
            .put("utcOffsetMinutes", 0)
        if (pr.sdk > 0) client.put("androidSdkVersion", pr.sdk)
        if (vd.isNotEmpty()) client.put("visitorData", vd)
        val body = JSONObject()
            .put("context", JSONObject().put("client", client))
            .put("videoId", id)
            .put("contentCheckOk", true)
            .put("racyCheckOk", true)
            .put(
                "playbackContext",
                JSONObject().put("contentPlaybackContext", JSONObject().put("html5Preference", "HTML5_PREF_WANTS"))
            )
        val hdr = HashMap<String, String>()
        hdr["Content-Type"] = "application/json"
        hdr["X-YouTube-Client-Name"] = pr.id
        hdr["X-YouTube-Client-Version"] = pr.version
        hdr["Origin"] = "https://www.youtube.com"
        if (vd.isNotEmpty()) hdr["X-Goog-Visitor-Id"] = vd
        val k = Net.open(
            "https://www.youtube.com/youtubei/v1/player?prettyPrint=false", pr.ua, "", "",
            null, body.toString().toByteArray(), hdr, false, 8000, 12000
        )
        var txt = ""
        try {
            if (k.code != 200) {
                err(pr.tag, "HTTP ${k.code}")
                return null
            }
            txt = k.c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            k.c.disconnect()
        }
        return parsePlayer(JSONObject(txt), pr.ua, pr.tag)
    }

    /** WebView içinden (PAGE_JS) gelen player cevabını işler. */
    fun fromPageJson(json: String, ua: String, tag: String): YtResult? =
        try {
            parsePlayer(JSONObject(json), ua, tag)
        } catch (e: Exception) {
            err(tag, "JSON " + (e.message ?: ""))
            null
        }

    private fun parsePlayer(j: JSONObject, ua: String, tag: String): YtResult? {
        val ps = j.optJSONObject("playabilityStatus")
        val st = ps?.optString("status") ?: "?"
        if (st != "OK") {
            err(tag, st + " " + (ps?.optString("reason") ?: "").take(80))
            return null
        }
        val title = j.optJSONObject("videoDetails")?.optString("title") ?: "YouTube"
        val sd = j.optJSONObject("streamingData")
        if (sd == null) {
            err(tag, "streamingData yok")
            return null
        }
        val list = ArrayList<YFmt>()
        var noUrl = 0
        for (key in arrayOf("formats", "adaptiveFormats")) {
            val arr = sd.optJSONArray(key) ?: continue
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val f = fmtOf(o)
                if (f != null) list.add(f) else if (o.optString("url").isEmpty()) noUrl++
            }
        }
        val entries = ArrayList<Found>()
        // HLS manifest (iOS / canlı): en iyi kalite + ses otomatik birleşir
        val hls = sd.optString("hlsManifestUrl")
        if (hls.isNotEmpty()) {
            entries.add(
                Found(hls, U.safe(title).take(70) + ".mp4", "", Found.HLS, null,
                    "HLS • tüm kaliteler (otomatik en iyi) • YouTube", -1L, ua, 1)
            )
        }
        entries.addAll(build(title, list, ua))
        entries.addAll(captionsOf(j, title, ua))
        if (entries.isEmpty()) {
            err(tag, "adres yok (şifreli/SABR: $noUrl biçim)")
            return null
        }
        lg("$tag: ${entries.size} seçenek")
        return YtResult(title, entries, tag)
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

    /**
     * Sayfa içi çözücü: WebView'in KENDİ çerezleri/oturumu/visitorData'sı ile (m.youtube.com'a aynı kaynaktan)
     * ANDROID_VR ve IOS player isteği atar; cevabı köprüye (ytPlayer) yollar.
     * Kullanım: web.evaluateJavascript("(" + Yt.PAGE_JS + ")('" + id + "')", null)
     */
    val PAGE_JS = """
function(id){
  try {
    var cfg = (window.ytcfg && window.ytcfg.get) ? window.ytcfg : null;
    var key = cfg ? (cfg.get('INNERTUBE_API_KEY') || '') : '';
    var vd = cfg ? (cfg.get('VISITOR_DATA') || '') : '';
    var P = [
      {tag:'pg_vr', n:'ANDROID_VR', v:'$VR_VERSION', cid:'28', ua:'$VR_UA', mk:'Oculus', md:'Quest 3', os:'Android', ov:'12L', sdk:32},
      {tag:'pg_ios', n:'IOS', v:'20.10.4', cid:'5', ua:'com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)', mk:'Apple', md:'iPhone16,2', os:'iPhone', ov:'18.3.2.22D82', sdk:0}
    ];
    P.forEach(function(p){
      try {
        var c = {clientName:p.n, clientVersion:p.v, deviceMake:p.mk, deviceModel:p.md, osName:p.os, osVersion:p.ov,
                 userAgent:p.ua, hl:'en', gl:'US', timeZone:'UTC', utcOffsetMinutes:0};
        if (p.sdk) c.androidSdkVersion = p.sdk;
        if (vd) c.visitorData = vd;
        var h = {'Content-Type':'application/json', 'X-Youtube-Client-Name':p.cid, 'X-Youtube-Client-Version':p.v};
        if (vd) h['X-Goog-Visitor-Id'] = vd;
        fetch('/youtubei/v1/player?prettyPrint=false' + (key ? '&key=' + key : ''), {
          method:'POST', credentials:'include', headers:h,
          body: JSON.stringify({context:{client:c}, videoId:id, contentCheckOk:true, racyCheckOk:true,
                                playbackContext:{contentPlaybackContext:{html5Preference:'HTML5_PREF_WANTS'}}})
        }).then(function(r){
          if (r.status !== 200) { _nbr9x.log('YT ' + p.tag + ' HTTP ' + r.status); return null; }
          return r.text();
        }).then(function(t){
          if (t) _nbr9x.ytPlayer(id, p.tag, p.ua, t);
        }).catch(function(e){ try { _nbr9x.log('YT ' + p.tag + ' ' + e); } catch (x) {} });
      } catch (e) {}
    });
  } catch (e) {}
}
"""
}
