package com.bymesut1.idm

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.util.Base64
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject

/** Bulunan / indirilecek öğe. PAIR = ayrı video + ayrı ses (indirip birleştirilir). */
class Found(
    val url: String,
    var name: String,
    val referer: String,
    val kind: Int = FILE,
    val audioUrl: String? = null,
    var label: String = "",
    var size: Long = -1,
    val ua: String? = null,
    val pri: Int = 0
) {
    var mime: String = ""
    var noCookies: Boolean = false      // CDN çerezleri indirmeyi bozuyorsa (OK.ru gibi)
    var cookie: String? = null          // verilirse yalnızca bu çerez gönderilir (Mail.ru video_key)
    @Volatile var data: String? = null
    @Volatile var dataBytes: ByteArray? = null

    companion object {
        const val FILE = 0
        const val HLS = 1
        const val DASH = 2
        const val PAIR = 3
        const val SUBHLS = 4
    }
}

class Item(val id: Int, val f: Found, val ua: String, val cookie: String) {
    @Volatile var name: String = f.name
    @Volatile var total = -1L
    val done = AtomicLong(0)
    @Volatile var state = "Bekliyor"
    @Volatile var error = ""
    @Volatile var note = ""
    @Volatile var uri: Uri? = null
    @Volatile var cancelled = false
    @Volatile var segments = false
    @Volatile var lastBytes = 0L
    @Volatile var lastTime = 0L
    @Volatile var speed = 0L
    @Volatile var parts: ByteArray? = null
    @Volatile var conns = 0
    // Parçalı akış (HLS/DASH) da normal çok bağlantılı indirme gibi gösterilsin diye
    @Volatile var segMode = false
    @Volatile var segTotal = 0
    val segDone = AtomicInteger(0)
    @Volatile var secBounds: IntArray? = null   // 8 bölümün parça sınırları (şerit için)
    @Volatile var paused = false
    @Volatile var running = false     // indirme iş parçacığı çalışıyor mu (diskten geri yüklenenlerde false)
    @Volatile var resumed = false     // uygulama kapandıktan sonra diskten geri yüklendi
    val saves = ConcurrentHashMap<String, TrackSave>()   // kanal (v / a / f) başına kalıcı ilerleme
}

/** Bir dosyanın (veya HLS kanalının) diske kaydedilen ilerlemesi: kapanıp açılınca kaldığı yerden devam için. */
class TrackSave {
    @Volatile var kind = ""            // multi | single | segs
    @Volatile var size = 0L
    @Volatile var chunk = 0L
    @Volatile var parts: ByteArray? = null
    @Volatile var bounds: IntArray? = null
    @Volatile var next: IntArray? = null     // segs: her bölümün sıradaki parçası
    @Volatile var len: LongArray? = null     // segs: her bölüm dosyasının geçerli bayt uzunluğu
    @Volatile var initLen = 0L
    @Volatile var pos = 0L                   // single: kaldığı bayt
    @Volatile var catIdx = 0                 // segs: bölüm dosyalarını birleştirme ilerlemesi
    @Volatile var catLen = 0L
    @Volatile var complete = false
    val lock = Any()
    val tally = AtomicLong(0)                // bu kanal için d.done'a eklenen bayt (yedeğe düşerken geri almak için)
}

class LimitEx(msg: String) : Exception(msg)

private class Probe(
    val total: Long,
    val ranges: Boolean,
    val finalUrl: String,
    val ct: String,
    val fname: String?
)

object Dm {
    lateinit var app: Context
    val items = CopyOnWriteArrayList<Item>()
    private val pool = Executors.newCachedThreadPool()
    private var nextId = 1
    @Volatile var connections = 8
    private val SUB_EXT = setOf("srt", "vtt", "ass", "ssa", "ttml", "dfxp", "sbv")
    private val BIN_EXT = setOf(
        "mp4", "m4v", "mkv", "webm", "mp3", "m4a", "flv", "avi", "mov", "wmv", "f4v", "3gp", "3g2",
        "mpg", "mpeg", "mpv", "ogv", "vob", "m2ts", "mts", "ts", "asf", "rm", "rmvb", "divx",
        "zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz", "apk", "pdf", "iso", "exe", "msi", "dmg",
        "ogg", "oga", "wav", "flac", "wma", "amr", "mka", "ac3", "aac", "opus"
    )

    private var inited = false
    private val persistLock = Any()
    private var lastJson = ""

    fun setup(ctx: Context) {
        app = ctx.applicationContext
        if (!inited) {
            inited = true
            restore()
            val t = Thread {
                while (true) {
                    try {
                        Thread.sleep(1500)
                        persistNow()
                    } catch (e: Exception) {
                    }
                }
            }
            t.isDaemon = true
            t.start()
        }
    }

    private fun workDir(): File = app.getExternalFilesDir(null) ?: app.cacheDir

    private fun stateFile(): File = File(workDir(), "downloads.json")

    fun active() = items.any {
        it.state == "Bekliyor" || it.state == "İndiriliyor" || it.state == "Birleştiriliyor" || it.state == "Kaydediliyor"
    }

    // ---------------------------------------------------------------- Kalıcılık (uygulama/telefon kapansa da durur)
    private fun persistAsync() {
        pool.execute { persistNow() }
    }

    fun persistNow() {
        synchronized(persistLock) {
            try {
                val arr = JSONArray()
                for (d in items) {
                    val st = d.state
                    if (st != "Bekliyor" && st != "İndiriliyor" && st != "Duraklatıldı" && st != "Birleştiriliyor" && st != "Kaydediliyor") continue
                    if (d.f.data != null || d.f.dataBytes != null) continue
                    arr.put(toJson(d))
                }
                val fl = stateFile()
                if (arr.length() == 0) {
                    if (fl.exists()) fl.delete()
                    lastJson = ""
                    return
                }
                val txt = arr.toString()
                if (txt == lastJson && fl.exists()) return
                val tmp = File(fl.parentFile, "downloads.json.tmp")
                tmp.writeText(txt, Charsets.UTF_8)
                if (!tmp.renameTo(fl)) {
                    fl.delete()
                    tmp.renameTo(fl)
                }
                lastJson = txt
            } catch (e: Exception) {
            }
        }
    }

    private fun toJson(d: Item): JSONObject {
        val o = JSONObject()
        val f = d.f
        o.put("id", d.id)
        o.put("name", d.name)
        o.put("ua", d.ua)
        o.put("cookie", d.cookie)
        o.put("done", d.done.get())
        o.put("total", d.total)
        o.put("segMode", d.segMode)
        o.put("url", f.url)
        o.put("fname", f.name)
        o.put("referer", f.referer)
        o.put("kind", f.kind)
        val au = f.audioUrl
        if (au != null) o.put("audioUrl", au)
        o.put("label", f.label)
        o.put("size", f.size)
        val fu = f.ua
        if (fu != null) o.put("fua", fu)
        o.put("pri", f.pri)
        o.put("mime", f.mime)
        o.put("noCookies", f.noCookies)
        val fc = f.cookie
        if (fc != null) o.put("fcookie", fc)
        val sv = JSONObject()
        for ((tag, t) in d.saves) sv.put(tag, saveJson(t))
        o.put("saves", sv)
        return o
    }

    private fun saveJson(t: TrackSave): JSONObject {
        val o = JSONObject()
        o.put("kind", t.kind)
        o.put("size", t.size)
        o.put("chunk", t.chunk)
        o.put("pos", t.pos)
        o.put("complete", t.complete)
        o.put("initLen", t.initLen)
        o.put("catIdx", t.catIdx)
        o.put("catLen", t.catLen)
        val pt = t.parts
        if (pt != null && t.kind == "multi") {
            val c = pt.copyOf()
            for (i in c.indices) if (c[i].toInt() == 1) c[i] = 0
            o.put("parts", Base64.encodeToString(c, Base64.NO_WRAP))
        }
        val b = t.bounds
        if (b != null) {
            val a = JSONArray()
            for (x in b) a.put(x)
            o.put("bounds", a)
        }
        synchronized(t.lock) {
            val nx = t.next
            val ln = t.len
            if (nx != null && ln != null) {
                val a1 = JSONArray()
                for (x in nx) a1.put(x)
                o.put("next", a1)
                val a2 = JSONArray()
                for (x in ln) a2.put(x)
                o.put("len", a2)
            }
            o.put("catIdx", t.catIdx)
            o.put("catLen", t.catLen)
        }
        return o
    }

    private fun trackFrom(o: JSONObject): TrackSave {
        val t = TrackSave()
        t.kind = o.optString("kind", "")
        t.size = o.optLong("size", 0L)
        t.chunk = o.optLong("chunk", 0L)
        t.pos = o.optLong("pos", 0L)
        t.complete = o.optBoolean("complete", false)
        t.initLen = o.optLong("initLen", 0L)
        t.catIdx = o.optInt("catIdx", 0)
        t.catLen = o.optLong("catLen", 0L)
        if (o.has("parts")) t.parts = Base64.decode(o.getString("parts"), Base64.NO_WRAP)
        val b = o.optJSONArray("bounds")
        if (b != null) t.bounds = IntArray(b.length()) { b.getInt(it) }
        val nx = o.optJSONArray("next")
        val ln = o.optJSONArray("len")
        if (nx != null && ln != null) {
            t.next = IntArray(nx.length()) { nx.getInt(it) }
            t.len = LongArray(ln.length()) { ln.getLong(it) }
        }
        return t
    }

    private fun fromJson(o: JSONObject): Item {
        val f = Found(
            o.getString("url"),
            o.optString("fname", "video"),
            o.optString("referer", ""),
            o.optInt("kind", Found.FILE),
            if (o.has("audioUrl")) o.getString("audioUrl") else null,
            o.optString("label", ""),
            o.optLong("size", -1L),
            if (o.has("fua")) o.getString("fua") else null,
            o.optInt("pri", 0)
        )
        f.mime = o.optString("mime", "")
        f.noCookies = o.optBoolean("noCookies", false)
        f.cookie = if (o.has("fcookie")) o.getString("fcookie") else null
        val d = Item(o.getInt("id"), f, o.optString("ua", ""), o.optString("cookie", ""))
        d.name = o.optString("name", f.name)
        d.done.set(o.optLong("done", 0L))
        d.total = o.optLong("total", -1L)
        d.segMode = o.optBoolean("segMode", false)
        d.state = "Duraklatıldı"
        d.paused = true
        d.resumed = true
        val sv = o.optJSONObject("saves")
        if (sv != null) {
            val ks = sv.keys()
            while (ks.hasNext()) {
                val tag = ks.next()
                d.saves[tag] = trackFrom(sv.getJSONObject(tag))
            }
        }
        // Liste ekranında şerit görünsün diye son durumdan parça durumlarını kur
        var show: TrackSave? = null
        for ((_, t) in d.saves) {
            if (show == null || (!t.complete && show.complete)) show = t
        }
        val sh = show
        if (sh != null) {
            val b = sh.bounds
            if (sh.kind == "multi" && sh.parts != null && b != null) {
                d.parts = sh.parts
                d.secBounds = b
            } else if (sh.kind == "segs" && b != null && sh.next != null && b.size > 1) {
                val nx = sh.next!!
                val n = b[b.size - 1]
                val st = ByteArray(n)
                for (k in 0 until b.size - 1) {
                    val lim = if (sh.complete) b[k + 1] else if (k < nx.size) nx[k] else b[k]
                    for (i in b[k] until minOf(lim, n)) st[i] = 2
                }
                d.parts = st
                d.secBounds = b
            }
        }
        return d
    }

    private fun restore() {
        var maxId = 0
        val keep = HashSet<Int>()
        try {
            val fl = stateFile()
            if (fl.exists()) {
                val arr = JSONArray(fl.readText(Charsets.UTF_8))
                for (i in 0 until arr.length()) {
                    try {
                        val d = fromJson(arr.getJSONObject(i))
                        items.add(d)
                        keep.add(d.id)
                        if (d.id > maxId) maxId = d.id
                    } catch (e: Exception) {
                    }
                }
            }
        } catch (e: Exception) {
        }
        if (maxId >= nextId) nextId = maxId + 1
        // Hiçbir kayıtlı indirmeye ait olmayan geçici dosyalar silinir
        try {
            workDir().listFiles()?.forEach {
                if (it.name.startsWith("tmp_")) {
                    val id = Regex("^tmp_(\\d+)_").find(it.name)?.groupValues?.get(1)?.toIntOrNull()
                    if (id == null || id !in keep) it.delete()
                }
            }
        } catch (e: Exception) {
        }
    }

    private fun deleteFiles(d: Item) {
        try {
            val pre = "tmp_${d.id}_"
            workDir().listFiles()?.forEach { if (it.name.startsWith(pre)) it.delete() }
        } catch (e: Exception) {
        }
    }

    // ---- Durdur / devam et / yeniden başlat / iptal
    fun pause(d: Item): Boolean {
        if (d.state != "İndiriliyor" && d.state != "Bekliyor") return false
        d.paused = true
        d.state = "Duraklatıldı"
        d.speed = 0
        d.lastTime = 0
        persistAsync()
        return true
    }

    fun resume(ctx: Context, d: Item): Boolean {
        if (d.state != "Duraklatıldı") return false
        d.paused = false
        d.state = "İndiriliyor"
        d.lastTime = 0
        ctx.startForegroundService(Intent(ctx, DownloadService::class.java))
        if (!d.running) {
            // Uygulama kapanıp açıldığı için iş parçacığı yok: kayıtlı ilerlemeden yeniden başlat
            d.running = true
            pool.execute { run(d) }
        }
        persistAsync()
        return true
    }

    fun cancel(d: Item): Boolean {
        val st = d.state
        if (st != "Bekliyor" && st != "İndiriliyor" && st != "Duraklatıldı" && st != "Birleştiriliyor" && st != "Kaydediliyor") return false
        d.cancelled = true
        d.paused = false
        if (!d.running) {
            d.state = "İptal"
            deleteFiles(d)
        }
        persistAsync()
        return true
    }

    fun restart(ctx: Context, d: Item): Item {
        d.cancelled = true
        d.paused = false
        if (!d.running) deleteFiles(d)
        return retry(ctx, d)
    }

    // Listeden tamamen kaldır (yarım dosyaları da siler)
    fun discard(d: Item) {
        cancel(d)
        items.remove(d)
        persistAsync()
    }

    // Duraklatıldıysa devam edilene kadar (veya iptale kadar) bekler.
    private fun gate(d: Item) {
        while (d.paused && !d.cancelled) Thread.sleep(200)
    }

    fun start(ctx: Context, f: Found, ua: String, cookie: String): Item {
        val d = Item(nextId++, f, f.ua ?: ua, cookie)
        d.running = true
        items.add(d)
        ctx.startForegroundService(Intent(ctx, DownloadService::class.java))
        pool.execute { run(d) }
        persistAsync()
        return d
    }

    fun retry(ctx: Context, d: Item): Item {
        items.remove(d)
        return start(ctx, d.f, d.ua, Net.cookieFor(d.f.url, d.cookie))
    }

    private class Job(val dir: File, val id: Int) {
        val files = ArrayList<File>()
        fun tmp(tag: String): File {
            val f = File(dir, "tmp_${id}_$tag")
            files.add(f)
            return f
        }

        fun cleanup() {
            for (f in files) {
                try {
                    f.delete()
                } catch (e: Exception) {
                }
            }
        }
    }

    private fun alive(d: Item) {
        if (d.cancelled) throw Exception("İptal")
    }

    private fun friendly(e: Exception): String {
        val m = e.message ?: e.toString()
        return when {
            e is java.net.UnknownHostException -> "Sunucuya ulaşılamadı (internet/DNS)"
            e is java.net.SocketTimeoutException -> "Zaman aşımı"
            e is javax.net.ssl.SSLException -> "Güvenli bağlantı hatası: $m"
            m.startsWith("HTTP 403") || m.startsWith("HTTP 401") -> "$m (erişim reddedildi: link süresi dolmuş / oturum gerekli olabilir; sayfayı yenileyip videoyu tekrar oynat)"
            m.startsWith("HTTP 404") || m.startsWith("HTTP 410") -> "$m (link artık yok / süresi dolmuş)"
            else -> m
        }
    }

    private fun run(d: Item) {
        val j = Job(workDir(), d.id)
        d.running = true
        try {
            if (d.resumed) d.done.set(0)   // kanallar kendi kayıtlı ilerlemelerini yeniden ekler
            d.state = if (d.paused) "Duraklatıldı" else "İndiriliyor"
            when (d.f.kind) {
                Found.HLS -> doHls(d, j, d.f.url)
                Found.DASH -> doDash(d, j)
                Found.PAIR -> doPair(d, j)
                Found.SUBHLS -> doSubHls(d, j)
                else -> doFile(d, j)
            }
            alive(d)
            d.state = "Bitti"
        } catch (e: Exception) {
            if (d.cancelled) {
                d.state = "İptal"
            } else {
                d.error = friendly(e)
                d.state = "Hata"
            }
        } finally {
            j.cleanup()
            d.running = false
        }
    }

    private fun <T> retry(n: Int, f: () -> T): T {
        var last: Exception? = null
        for (i in 0 until n) {
            try {
                return f()
            } catch (e: Exception) {
                last = e
                Thread.sleep(600L * (i + 1))
            }
        }
        throw last ?: Exception("Hata")
    }

    // Tüm isteklerin ortak çıkışı: çerez / referer / özel çerez kuralları burada uygulanır
    private fun dopen(d: Item, url: String, range: String?, connectMs: Int = 15000, readMs: Int = 25000): Conn {
        val ex = d.f.cookie
        return if (ex != null) Net.open(url, d.ua, d.f.referer, "", range, null, mapOf("Cookie" to ex), false, connectMs, readMs)
        else Net.open(url, d.ua, d.f.referer, d.cookie, range, null, null, !d.f.noCookies, connectMs, readMs)
    }

    private fun text(d: Item, u: String): String = retry(3) {
        val k = dopen(d, u, null)
        try {
            if (k.code !in 200..299) throw Exception("HTTP ${k.code}")
            k.c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            k.c.disconnect()
        }
    }

    private fun bytesOf(d: Item, u: String): ByteArray = retry(3) {
        val k = dopen(d, u, null)
        try {
            if (k.code !in 200..299) throw Exception("HTTP ${k.code}")
            k.c.inputStream.use { it.readBytes() }
        } finally {
            k.c.disconnect()
        }
    }

    private fun checkSpace(d: Item) {
        if (d.resumed) return
        if (d.total > 0 && !d.segments) {
            val need = (d.total * 2.1).toLong()
            val free = workDir().usableSpace
            if (free < need) throw Exception("Yetersiz depolama: ${U.fmt(need)} boş alan gerekli, ${U.fmt(free)} var")
        }
    }

    // ---------------------------------------------------------------- Normal dosya
    private fun doFile(d: Item, j: Job) {
        val inl = d.f.data
        val inb = d.f.dataBytes
        if (inl != null || inb != null) {
            // Sayfadan / önceden yakalanan altyazı: yeniden indirmeden doğrudan kaydet (bayt varsa özgün kodlama korunur)
            val tf = j.tmp("f")
            if (inb != null) tf.writeBytes(inb) else tf.writeText(inl ?: "", Charsets.UTF_8)
            d.segments = false
            d.total = tf.length()
            d.done.set(tf.length())
            d.state = "Kaydediliyor"
            d.uri = publish(tf, d.name)
            return
        }
        val p = probe(d, d.f.url)
        if (U.extOf(d.name) !in SUB_EXT && looksPlaylist(d, p)) {
            doHls(d, j, d.f.url)
            return
        }
        if (p.ct.contains("dash+xml")) {
            doDash(d, j)
            return
        }
        if (p.ct.startsWith("text/html") && U.extOf(d.name) in BIN_EXT) {
            throw Exception("Sunucu dosya yerine web sayfası döndürdü (link süresi dolmuş veya giriş gerekiyor olabilir)")
        }
        d.segments = false
        d.total = p.total
        d.name = fixName(d.name, p)
        checkSpace(d)
        val t = j.tmp("f")
        download(d, p, t, "f", true)
        alive(d)
        if (t.length() == 0L) throw Exception("Sunucu boş dosya döndürdü (link süresi dolmuş / izin gerekli olabilir)")
        d.state = "Kaydediliyor"
        d.uri = publish(t, d.name)
    }

    // HLS altyazı kanalı: vtt parçalarını indirip tek .vtt dosyasında birleştirir.
    private fun doSubHls(d: Item, j: Job) {
        d.segments = true
        val pl = text(d, d.f.url)
        val m = Hls.media(d.f.url, pl) { u -> bytesOf(d, u) }
        d.total = m.segs.size.toLong()
        d.done.set(0)
        val sb = StringBuilder()
        var first = true
        for (s in m.segs) {
            alive(d)
            var t = String(segment(d, s, false, true), Charsets.UTF_8).replace("\r\n", "\n")
            if (!first && t.trimStart('\uFEFF').startsWith("WEBVTT")) {
                val idx = t.indexOf("\n\n")
                t = if (idx >= 0) t.substring(idx + 2) else ""
            }
            if (sb.isNotEmpty() && !sb.endsWith("\n")) sb.append("\n")
            sb.append(t)
            first = false
            d.done.incrementAndGet()
        }
        val f = j.tmp("s")
        f.writeText(sb.toString(), Charsets.UTF_8)
        alive(d)
        d.state = "Kaydediliyor"
        d.name = U.safe(d.name)
        d.uri = publish(f, d.name)
    }

    private fun looksPlaylist(d: Item, p: Probe): Boolean {
        if (p.ct.contains("mpegurl")) return true
        if (p.ct.startsWith("video/") || p.ct.startsWith("audio/") || p.ct.startsWith("application/zip")) return false
        val small = (p.total in 1..2_000_000L) || (p.total <= 0 && p.ct.contains("text"))
        if (small && (p.ct.contains("text") || p.ct.contains("octet-stream") || p.ct.isEmpty())) {
            return try {
                text(d, d.f.url).trimStart().startsWith("#EXTM3U")
            } catch (e: Exception) {
                false
            }
        }
        return false
    }

    private fun fixName(name: String, p: Probe): String {
        var n = name
        val fn = p.fname
        if (!fn.isNullOrEmpty()) n = U.safe(fn)
        val ext = U.extOf(n)
        val want = U.extForMime(p.ct)
        if (want != null && (ext.isEmpty() || ext == "bin" || ext == "html" ||
                (ext != want && U.mimeForExt(ext) == "application/octet-stream"))
        ) {
            n = U.baseName(n) + "." + want
        }
        return n
    }

    private fun disp(c: HttpURLConnection): String? {
        val cd = c.getHeaderField("Content-Disposition") ?: return null
        val m = Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(cd) ?: return null
        return try {
            U.safe(URLDecoder.decode(m.groupValues[1].trim(), "UTF-8"))
        } catch (e: Exception) {
            null
        }
    }

    // ---------------------------------------------------------------- Ses + video (ayrı) -> birleştir
    private fun doPair(d: Item, j: Job) {
        val au = d.f.audioUrl ?: throw Exception("Ses adresi yok")
        // Video ve ses adresleri aynı anda yoklanır (sırayla beklemek yok)
        val paRef = AtomicReference<Probe?>(null)
        val paErr = AtomicReference<Exception?>(null)
        val pth = Thread {
            try {
                paRef.set(probe(d, au))
            } catch (e: Exception) {
                paErr.set(e)
            }
        }
        pth.start()
        val pv = probe(d, d.f.url)
        pth.join()
        val pa = paRef.get() ?: throw (paErr.get() ?: Exception("Ses adresi yoklanamadı"))
        if (pv.ct.startsWith("text/html") || pa.ct.startsWith("text/html")) {
            throw Exception("Sunucu video yerine web sayfası döndürdü (link süresi dolmuş olabilir)")
        }
        d.segments = false
        d.total = if (pv.total > 0 && pa.total > 0) pv.total + pa.total else -1L
        d.done.set(0)
        checkSpace(d)
        val vf = j.tmp("v")
        val af = j.tmp("a")
        // Ses ve video AYNI ANDA iner: video bittikten sonra sesin başlamasını beklemek (takılma) kalmadı
        val aErr = AtomicReference<Exception?>(null)
        val ath = Thread {
            try {
                download(d, pa, af, "a", false)
            } catch (e: Exception) {
                aErr.set(e)
            }
        }
        ath.start()
        var verr: Exception? = null
        try {
            download(d, pv, vf, "v", true)
        } catch (e: Exception) {
            verr = e
        }
        ath.join()
        val ve = verr
        if (ve != null) throw ve
        val ae = aErr.get()
        if (ae != null) throw ae
        alive(d)
        val web = d.f.name.endsWith(".webm", true)
        finishStreams(d, j, vf, af, if (web) "webm" else "mp4", if (web) "webm" else "m4a", false)
    }

    // ---------------------------------------------------------------- HLS
    private fun doHls(d: Item, j: Job, url: String) {
        d.segments = true
        val plan = Hls.plan(url, { u -> text(d, u) }, { u -> bytesOf(d, u) })
        alive(d)
        var audio = plan.audio
        val extraAudio = d.f.audioUrl
        if (audio == null && extraAudio != null) {
            audio = Hls.media(extraAudio, text(d, extraAudio)) { u -> bytesOf(d, u) }
        }
        val vn = plan.video.segs.size
        val an = audio?.segs?.size ?: 0
        beginSegs(d, vn + an)
        val vf = j.tmp("v")
        fetchSegs(d, plan.video, vf, j, "v")
        var af: File? = null
        if (audio != null) {
            af = j.tmp("a")
            fetchSegs(d, audio, af, j, "a")
        }
        alive(d)
        if (plan.video.fmp4) finishStreams(d, j, vf, af, "mp4", "m4a", false)
        else finishStreams(d, j, vf, af, "ts", "aac", true)
    }

    // ---------------------------------------------------------------- DASH
    private fun doDash(d: Item, j: Job) {
        val xml = text(d, d.f.url)
        val plan = Dash.plan(d.f.url, xml)
        d.segments = true
        var units = plan.video.media?.segs?.size ?: 1
        val at = plan.audio
        if (at != null) units += at.media?.segs?.size ?: 1
        val vm = plan.video.media
        val am = at?.media
        if (vm != null && (at == null || am != null)) {
            // Tüm kanallar parçalıysa normal indirme görünümü (yüzde, MB, hız, bağlantı, parça çubuğu)
            beginSegs(d, units)
        } else {
            d.total = units.toLong()
            d.done.set(0)
        }
        val vf = j.tmp("v")
        dashTrack(d, plan.video, vf, j, "v")
        var af: File? = null
        if (at != null) {
            af = j.tmp("a")
            dashTrack(d, at, af, j, "a")
        }
        alive(d)
        finishStreams(d, j, vf, af, "mp4", "m4a", false)
    }

    private fun dashTrack(d: Item, t: DashTrack, f: File, j: Job, tag: String) {
        val m = t.media
        if (m != null) {
            fetchSegs(d, m, f, j, tag)
        } else {
            val p = probe(d, t.single ?: throw Exception("DASH adresi yok"))
            download(d, p, f, tag, true)
            d.done.incrementAndGet()
        }
    }

    // ---------------------------------------------------------------- Birleştir + kaydet
    private fun muxWith(d: Item, ins: List<File>, out: File): MuxOut {
        d.segments = false
        d.segMode = false
        d.paused = false
        var tot = 0L
        for (f in ins) tot += f.length()
        d.total = tot
        d.done.set(0)
        return Mux.merge(ins, out, { n -> d.done.addAndGet(n) }, { d.cancelled })
    }

    private fun finishStreams(d: Item, j: Job, vf: File, af: File?, vExt: String, aExt: String, remuxSingle: Boolean) {
        val base = U.baseName(d.name)
        if (af != null) {
            d.state = "Birleştiriliyor"
            val o = j.tmp("o")
            val r = muxWith(d, listOf(vf, af), o)
            alive(d)
            d.state = "Kaydediliyor"
            if (r.ok) {
                if (r.syncUs != 0L) d.note = "Ses-görüntü kayması otomatik düzeltildi (${r.syncUs / 1000} ms)"
                d.name = "$base.${r.ext}"
                d.uri = publish(o, d.name)
            } else {
                d.uri = publish(vf, "$base (video).$vExt")
                publish(af, "$base (ses).$aExt")
                d.note = "Birleştirilemedi (${r.msg}); video ve ses ayrı iki dosya olarak kaydedildi"
            }
        } else if (remuxSingle) {
            d.state = "Birleştiriliyor"
            val o = j.tmp("o")
            val r = muxWith(d, listOf(vf), o)
            alive(d)
            d.state = "Kaydediliyor"
            if (r.ok) {
                if (r.syncUs != 0L) d.note = "Ses-görüntü kayması otomatik düzeltildi (${r.syncUs / 1000} ms)"
                d.name = "$base.${r.ext}"
                d.uri = publish(o, d.name)
            } else {
                d.name = "$base.$vExt"
                d.uri = publish(vf, d.name)
            }
        } else {
            d.state = "Kaydediliyor"
            d.name = "$base.$vExt"
            d.uri = publish(vf, d.name)
        }
    }

    private fun publish(f: File, name: String): Uri {
        val n = U.safe(name)
        val ext = n.substringAfterLast('.', "").lowercase()
        val res = app.contentResolver
        val cv = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, n)
            put(MediaStore.Downloads.MIME_TYPE, U.mimeForExt(ext))
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/IDM")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = res.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: throw Exception("Dosya oluşturulamadı")
        try {
            val o = res.openOutputStream(uri) ?: throw Exception("Dosya açılamadı")
            o.use { out -> f.inputStream().use { it.copyTo(out, 262144) } }
            val done = ContentValues()
            done.put(MediaStore.Downloads.IS_PENDING, 0)
            res.update(uri, done, null, null)
        } catch (e: Exception) {
            try {
                res.delete(uri, null, null)
            } catch (x: Exception) {
            }
            throw e
        }
        return uri
    }

    // ---------------------------------------------------------------- HTTP: probe
    // Adres yoklama: yavaş bir sunucuda tek denemeyi 25 sn beklemek yerine, 2,5 sn arayla birkaç deneme
    // aynı anda başlatılır; ilk cevap veren kazanır. Böylece indirme çok daha hızlı başlar.
    private fun probe(d: Item, url: String): Probe {
        val results = LinkedBlockingQueue<Any>()
        val ranges = arrayOf<String?>("bytes=0-0", "bytes=0-1", "bytes=0-0", null)
        val n = ranges.size
        var launched = 0
        var failed = 0
        var last: Exception? = null
        val t0 = System.currentTimeMillis()
        while (true) {
            if (d.cancelled) throw Exception("İptal")
            if (launched < n) {
                val rng = ranges[launched]
                launched++
                pool.execute {
                    try {
                        results.put(probeOnce(d, url, rng))
                    } catch (e: Exception) {
                        results.put(e)
                    }
                }
            }
            val wait = if (launched < n) 2500L else 1000L
            val deadline = System.currentTimeMillis() + wait
            while (true) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) break
                val r = results.poll(left, TimeUnit.MILLISECONDS) ?: break
                if (r is Probe) return r
                failed++
                if (r is Exception) last = r
                if (failed >= launched) break   // hepsi başarısız: sıradaki denemeyi hemen başlat
            }
            if (failed >= n) throw (last ?: Exception("Bağlantı kurulamadı"))
            if (launched >= n && System.currentTimeMillis() - t0 > 45000L) throw java.net.SocketTimeoutException("probe")
        }
    }

    private fun probeOnce(d: Item, url: String, rng: String?): Probe {
        val k = dopen(d, url, rng, 8000, 12000)
        try {
            val code = k.code
            val ct = (k.c.contentType ?: "").lowercase()
            if (code == 206) {
                val tot = k.c.getHeaderField("Content-Range")?.substringAfter('/')?.trim()?.toLongOrNull() ?: -1L
                return Probe(tot, tot > 0, k.url, ct, disp(k.c))
            }
            if (code == 200) return Probe(k.c.contentLengthLong, false, k.url, ct, disp(k.c))
            throw Exception("HTTP $code")
        } finally {
            k.c.disconnect()
        }
    }

    private fun download(d: Item, p: Probe, tmp: File, tag: String, show: Boolean) {
        val sv = d.saves.getOrPut(tag) { TrackSave() }
        if (sv.complete && tmp.exists() && tmp.length() > 0L) {
            d.done.addAndGet(tmp.length())
            return
        }
        if (p.ranges && p.total > 2_000_000L) {
            try {
                multi(d, p, tmp, sv, show)
                sv.complete = true
                return
            } catch (e: Exception) {
                if (d.cancelled) throw e
                d.done.addAndGet(-sv.tally.get())
                sv.tally.set(0)
                if (show) {
                    d.parts = null
                    d.secBounds = null
                    d.conns = 0
                }
                sv.kind = ""
                sv.parts = null
                sv.bounds = null
            }
        }
        single(d, p, tmp, sv)
        sv.complete = true
    }

    // Çok parçalı (IDM tarzı): dosya 8 bölüme ayrılır, her bağlantı kendi bölümünü indirir.
    // Bağlantısı biten, en çok işi kalan bölümün sonundan parça çalar (hız hiç düşmez).
    // Bir parça 3,5 sn'den uzun süre hiç veri getirmezse (takılma) boşta kalan bağlantı aynı parçayı
    // paralel olarak ister; hangisi önce bitirirse onu kullanır, takılanı keser.
    // İlerleme diske kaydedilir; uygulama kapanıp açılsa da biten parçalar yeniden indirilmez.
    private fun multi(d: Item, p: Probe, tmp: File, sv: TrackSave, show: Boolean) {
        val size = p.total
        val ob = sv.bounds
        val op = sv.parts
        val reuse = sv.kind == "multi" && sv.size == size && op != null && ob != null &&
                ob.size > 1 && ob[ob.size - 1] == op.size && tmp.exists() && tmp.length() == size
        val chunk: Long
        val st: ByteArray
        val bounds: IntArray
        if (reuse) {
            chunk = sv.chunk
            st = op!!
            bounds = ob!!
            for (i in st.indices) if (st[i].toInt() == 1) st[i] = 0
        } else {
            RandomAccessFile(tmp, "rw").use { it.setLength(size) }
            chunk = (size / 64).coerceIn(256L * 1024, 8L shl 20)
            val n0 = ((size + chunk - 1) / chunk).toInt()
            st = ByteArray(n0)
            val cap = if (show) connections.coerceAtLeast(1) else minOf(connections.coerceAtLeast(1), 4)
            val w0 = minOf(cap, n0)
            bounds = IntArray(w0 + 1) { (it.toLong() * n0 / w0).toInt() }
            sv.kind = "multi"
            sv.size = size
            sv.chunk = chunk
            sv.parts = st
            sv.bounds = bounds
        }
        val n = st.size
        val workers = bounds.size - 1
        var have = 0L
        for (i in 0 until n) {
            if (st[i].toInt() == 2) have += minOf(chunk, size - i.toLong() * chunk)
        }
        sv.tally.set(have)
        if (have > 0) d.done.addAndGet(have)
        if (show) {
            d.secBounds = bounds
            d.parts = st
            d.conns = workers
        }
        val queues = Array(workers) { ConcurrentLinkedDeque<Int>() }
        for (k in 0 until workers) for (i in bounds[k] until bounds[k + 1]) if (st[i].toInt() != 2) queues[k].add(i)
        val failure = AtomicReference<Exception?>(null)
        val alive = AtomicInteger(workers)
        val limits = AtomicInteger(0)
        val prog = AtomicLongArray(n)
        val fetchers = AtomicIntegerArray(n)
        val live = Array(n) { ConcurrentHashMap.newKeySet<HttpURLConnection>() }
        val threads = (0 until workers).map { k ->
            Thread {
                var raf: RandomAccessFile? = null
                try {
                    val r = RandomAccessFile(tmp, "rw")
                    raf = r
                    while (!d.cancelled && failure.get() == null) {
                        gate(d)
                        if (d.cancelled) break
                        var i: Int? = queues[k].pollFirst() ?: steal(queues, k)
                        var hedged = false
                        if (i == null) {
                            val h = pickStalled(st, prog, fetchers)
                            if (h >= 0) {
                                i = h
                                hedged = true
                            } else {
                                var pending = false
                                for (x in st) if (x.toInt() != 2) pending = true
                                if (!pending) break
                                Thread.sleep(250)
                                continue
                            }
                        }
                        val ci: Int = i ?: continue
                        if (!hedged) st[ci] = 1
                        prog.set(ci, System.currentTimeMillis())
                        fetchers.incrementAndGet(ci)
                        val s = ci.toLong() * chunk
                        val e = minOf(size - 1, s + chunk - 1)
                        try {
                            fetchChunk(d, p, r, s, e, sv.tally, !hedged, { st[ci].toInt() == 2 },
                                { prog.set(ci, System.currentTimeMillis()) }, live[ci])
                            if (!d.cancelled && st[ci].toInt() != 2) {
                                st[ci] = 2
                                // Aynı parçayı hâlâ bekleyen (takılmış) bağlantıları kes
                                for (c in live[ci]) {
                                    try {
                                        c.disconnect()
                                    } catch (x: Exception) {
                                    }
                                }
                            }
                        } catch (ex: LimitEx) {
                            if (!hedged) {
                                queues[k].addFirst(ci)
                                st[ci] = 0
                                if (limits.incrementAndGet() > 40) {
                                    failure.compareAndSet(null, ex)
                                } else if (alive.get() > 1) {
                                    alive.decrementAndGet()
                                    break
                                } else {
                                    Thread.sleep(2000)
                                }
                            }
                        } catch (ex: Exception) {
                            if (!hedged && st[ci].toInt() != 2) failure.compareAndSet(null, ex)
                        } finally {
                            fetchers.decrementAndGet(ci)
                        }
                    }
                } catch (ex: Exception) {
                    failure.compareAndSet(null, ex)
                } finally {
                    try {
                        raf?.close()
                    } catch (x: Exception) {
                    }
                }
            }.also { it.start() }
        }
        threads.forEach { it.join() }
        val f = failure.get()
        if (f != null) throw f
        if (d.cancelled) throw Exception("İptal")
        if (st.any { it.toInt() != 2 }) throw Exception("Eksik parça kaldı")
        // Yedek (paralel) isteklerin saymadığı baytları tamamla: ilerleme tam görünsün
        val got = sv.tally.get()
        if (got < size) d.done.addAndGet(size - got)
        sv.tally.set(size)
    }

    // Boşta kalan bağlantı, en çok parçası kalan bölümün sonundan bir parça alır.
    private fun steal(qs: Array<ConcurrentLinkedDeque<Int>>, me: Int): Int? {
        while (true) {
            var best = -1
            var bs = 0
            for (k in qs.indices) {
                if (k == me) continue
                val sz = qs[k].size
                if (sz > bs) {
                    bs = sz
                    best = k
                }
            }
            if (best < 0) return null
            val v = qs[best].pollLast()
            if (v != null) return v
        }
    }

    // 3,5 saniyedir hiç veri gelmeyen (takılmış) en eski parçayı bulur; yoksa -1.
    private fun pickStalled(st: ByteArray, prog: AtomicLongArray, fetchers: AtomicIntegerArray): Int {
        val now = System.currentTimeMillis()
        var best = -1
        var oldest = Long.MAX_VALUE
        for (i in st.indices) {
            if (st[i].toInt() != 1 || fetchers.get(i) >= 2) continue
            val last = prog.get(i)
            if (now - last > 3500L && last < oldest) {
                oldest = last
                best = i
            }
        }
        return best
    }

    private fun fetchChunk(
        d: Item, p: Probe, raf: RandomAccessFile, start: Long, end: Long,
        tally: AtomicLong, count: Boolean, isDone: () -> Boolean, tick: () -> Unit,
        live: MutableSet<HttpURLConnection>
    ) {
        var pos = start
        var tries = 0
        while (pos <= end && !d.cancelled && !isDone()) {
            try {
                val u = if (tries % 2 == 0) p.finalUrl else d.f.url
                val k = dopen(d, u, "bytes=$pos-$end", 10000, 15000)
                live.add(k.c)
                try {
                    val code = k.code
                    if (code == 429 || code == 503) throw LimitEx("HTTP $code")
                    if (code != 206) throw Exception("HTTP $code")
                    val ins = k.c.inputStream
                    raf.seek(pos)
                    val buf = ByteArray(131072)
                    while (!d.cancelled && !isDone()) {
                        if (d.paused) gate(d)
                        val n = ins.read(buf)
                        if (n < 0) break
                        val remaining = end - pos + 1
                        val w = if (n > remaining) remaining.toInt() else n
                        raf.write(buf, 0, w)
                        pos += w
                        if (count) {
                            d.done.addAndGet(w.toLong())
                            tally.addAndGet(w.toLong())
                        }
                        tick()
                        if (pos > end) break
                    }
                    try {
                        ins.close()
                    } catch (x: Exception) {
                    }
                } finally {
                    live.remove(k.c)
                    k.c.disconnect()
                }
                if (pos <= end && !d.cancelled && !isDone()) throw Exception("Bağlantı kesildi")
            } catch (e: LimitEx) {
                throw e
            } catch (e: Exception) {
                if (d.cancelled || isDone()) return
                tries++
                if (tries > 8) throw e
                Thread.sleep(minOf(2000L, 300L * tries))
            }
        }
    }

    // Tek bağlantı: kopunca kaldığı yerden devam eder (sunucu destekliyorsa).
    private fun single(d: Item, p: Probe, tmp: File, sv: TrackSave) {
        var pos = 0L
        if (p.ranges && sv.kind == "single" && sv.pos > 0 && tmp.exists() && tmp.length() >= sv.pos) pos = sv.pos
        sv.kind = "single"
        sv.pos = pos
        d.done.addAndGet(pos)
        var tries = 0
        var finished = false
        RandomAccessFile(tmp, "rw").use { raf ->
            raf.setLength(pos)
            while (!d.cancelled && !finished) {
                try {
                    val range = if (pos > 0) "bytes=$pos-" else null
                    val u = if (tries % 2 == 0) p.finalUrl else d.f.url
                    val k = dopen(d, u, range)
                    try {
                        val code = k.code
                        if (pos > 0 && code == 200) {
                            d.done.addAndGet(-pos)
                            pos = 0L
                            sv.pos = 0L
                            raf.setLength(0)
                        } else if (code != 200 && code != 206) {
                            throw Exception("HTTP $code")
                        }
                        val ins = k.c.inputStream
                        raf.seek(pos)
                        val buf = ByteArray(131072)
                        while (!d.cancelled) {
                            if (d.paused) gate(d)
                            val n = ins.read(buf)
                            if (n < 0) break
                            raf.write(buf, 0, n)
                            pos += n
                            sv.pos = pos
                            d.done.addAndGet(n.toLong())
                        }
                        if (!d.cancelled) {
                            if (p.total > 0 && pos < p.total) throw Exception("Eksik veri")
                            finished = true
                        }
                    } finally {
                        k.c.disconnect()
                    }
                } catch (e: Exception) {
                    if (d.cancelled) break
                    tries++
                    if (tries > 6) throw e
                    Thread.sleep(minOf(4000L, 800L * tries))
                }
            }
            raf.setLength(pos)
        }
    }

    // ---------------------------------------------------------------- Parçalı akış (HLS/DASH)
    // Parçalı indirmeyi normal çok bağlantılı indirme gibi göstermek için hazırlık.
    private fun beginSegs(d: Item, totalSegs: Int) {
        d.segments = false
        d.segMode = true
        d.segTotal = totalSegs
        d.segDone.set(0)
        d.done.set(0)
        d.total = -1L
    }

    // Parçalar (segmentler) N bölüme ayrılır; her bağlantı kendi bölümünü sırayla indirip kendi dosyasına yazar.
    // Sıra bekleme olmadığı için hız sınırlanmaz. Bitince bölüm dosyaları sırayla tek dosyada birleştirilir.
    // Her bölümün ilerlemesi diske kaydedilir; kapanıp açılınca kaldığı parçadan devam eder.
    private fun fetchSegs(d: Item, m: HlsMedia, f: File, j: Job, tag: String) {
        val segs = m.segs
        val n = segs.size
        val ts = !m.fmp4
        val sv = d.saves.getOrPut(tag) { TrackSave() }

        // Bu kanal daha önce tamamen indirilmişse atla
        if (sv.complete && f.exists() && f.length() > 0L) {
            if (d.segMode) {
                d.done.addAndGet(f.length())
                val sd = d.segDone.addAndGet(n)
                d.total = d.done.get() * d.segTotal.toLong() / maxOf(1, sd)
            } else {
                d.done.addAndGet(n.toLong())
            }
            d.secBounds = sv.bounds
            d.parts = ByteArray(n) { 2 }
            return
        }

        var bounds = IntArray(0)
        var next = IntArray(0)
        var len = LongArray(0)
        var files: Array<File> = emptyArray()
        var resumedOk = false

        // Önceki ilerleme var mı ve dosyalar tutarlı mı?
        val sb = sv.bounds
        val sn = sv.next
        val sl = sv.len
        if (sv.kind == "segs" && sb != null && sn != null && sl != null && sb.size > 1 &&
            sb[sb.size - 1] == n && sn.size == sb.size - 1 && sl.size == sn.size
        ) {
            val parts0 = sb.size - 1
            val cat = sv.catIdx
            val fl = Array(parts0) { k -> if (k == 0) f else j.tmp("${f.name}_p$k") }
            var ok = true
            for (k in 0 until parts0) {
                if (k in 1 until cat) continue
                val need = if (k == 0 && cat > 0) sv.catLen else sl[k]
                if (!fl[k].exists() || fl[k].length() < need) ok = false
            }
            if (ok) {
                for (k in 0 until parts0) {
                    if (k in 1 until cat) continue
                    val need = if (k == 0 && cat > 0) sv.catLen else sl[k]
                    RandomAccessFile(fl[k], "rw").use { it.setLength(need) }
                }
                bounds = sb
                next = sn.copyOf()
                len = sl.copyOf()
                files = fl
                resumedOk = true
            }
        }

        if (!resumedOk) {
            val parts0 = minOf(connections.coerceAtLeast(1), n)
            bounds = IntArray(parts0 + 1) { (it.toLong() * n / parts0).toInt() }
            files = Array(parts0) { k -> if (k == 0) f else j.tmp("${f.name}_p$k") }
            for (k in 1 until parts0) {
                try {
                    files[k].delete()
                } catch (e: Exception) {
                }
            }
            var initLen = 0L
            FileOutputStream(f).use { out ->
                val ini = m.initSeg
                if (ini != null) {
                    val ib = segment(d, ini, false, true)
                    out.write(ib)
                    initLen = ib.size.toLong()
                }
            }
            if (d.segMode) d.done.addAndGet(initLen)
            next = IntArray(parts0) { bounds[it] }
            len = LongArray(parts0) { if (it == 0) initLen else 0L }
            synchronized(sv.lock) {
                sv.kind = "segs"
                sv.size = n.toLong()
                sv.initLen = initLen
                sv.catIdx = 0
                sv.catLen = 0L
            }
        } else {
            var bytes = 0L
            for (x in len) bytes += x
            var segDone0 = 0
            for (k in 0 until bounds.size - 1) segDone0 += next[k] - bounds[k]
            if (d.segMode) {
                d.done.addAndGet(bytes)
                val sd = d.segDone.addAndGet(segDone0)
                if (sd > 0) d.total = d.done.get() * d.segTotal.toLong() / sd
            } else {
                d.done.addAndGet(segDone0.toLong())
            }
        }

        val parts = bounds.size - 1
        val bnd = bounds
        val nxt = next
        val ln = len
        val fls = files
        synchronized(sv.lock) {
            sv.bounds = bnd
            sv.next = nxt
            sv.len = ln
        }
        val st = ByteArray(n)
        for (k in 0 until parts) for (i in bnd[k] until nxt[k]) st[i] = 2
        d.secBounds = bnd
        d.parts = st
        d.conns = parts
        persistNow()

        val failure = AtomicReference<Exception?>(null)
        val threads = (0 until parts).map { k ->
            Thread {
                try {
                    if (nxt[k] < bnd[k + 1]) {
                        FileOutputStream(fls[k], true).use { out ->
                            for (i in nxt[k] until bnd[k + 1]) {
                                if (d.cancelled || failure.get() != null) break
                                st[i] = 1
                                val data = segment(d, segs[i], ts)
                                out.write(data)
                                st[i] = 2
                                synchronized(sv.lock) {
                                    nxt[k] = i + 1
                                    ln[k] = ln[k] + data.size
                                }
                                if (d.segMode) {
                                    d.done.addAndGet(data.size.toLong())
                                    val sd = d.segDone.incrementAndGet()
                                    // Toplam boyut baştan bilinmediği için o ana kadarki ortalamadan tahmin edilir
                                    d.total = d.done.get() * d.segTotal.toLong() / maxOf(1, sd)
                                } else {
                                    d.done.incrementAndGet()
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    failure.compareAndSet(null, e)
                }
            }.also { it.start() }
        }
        threads.forEach { it.join() }
        val fe = failure.get()
        if (fe != null) throw fe
        alive(d)

        // Bölüm dosyalarını sırayla ilk dosyanın sonuna ekle (kapanırsa kaldığı bölümden sürer)
        d.conns = 0
        if (parts > 1) {
            if (sv.catIdx == 0) {
                synchronized(sv.lock) {
                    sv.catLen = f.length()
                    sv.catIdx = 1
                }
                persistNow()
            }
            val from = sv.catIdx
            FileOutputStream(f, true).use { out ->
                val buf = ByteArray(1 shl 20)
                for (k in from until parts) {
                    fls[k].inputStream().use { ins ->
                        while (true) {
                            alive(d)
                            val r = ins.read(buf)
                            if (r < 0) break
                            out.write(buf, 0, r)
                        }
                    }
                    synchronized(sv.lock) {
                        sv.catLen = f.length()
                        sv.catIdx = k + 1
                    }
                    persistNow()
                    fls[k].delete()
                }
            }
        }
        sv.complete = true
        persistNow()
    }

    private fun seqIv(seq: Long): ByteArray {
        val iv = ByteArray(16)
        var s = seq
        for (i in 15 downTo 8) {
            iv[i] = (s and 0xffL).toByte()
            s = s shr 8
        }
        return iv
    }

    private fun dec(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return c.doFinal(data)
    }

    // Bazı siteler TS parçasının başına sahte resim başlığı koyar: ilk TS senkron baytına kadar kes.
    private fun stripFake(b: ByteArray): ByteArray {
        if (b.size < 1500 || b[0] == 0x47.toByte()) return b
        val lim = minOf(8192, b.size - 400)
        for (i in 1 until lim) {
            if (b[i] == 0x47.toByte() && b[i + 188] == 0x47.toByte() && b[i + 376] == 0x47.toByte()) {
                return b.copyOfRange(i, b.size)
            }
        }
        return b
    }

    /**
     * fMP4 medya parçasında yalnızca moof+mdat kutularını bırak (styp/sidx/emsg/prft gibi aradaki kutular
     * Android MediaExtractor'ın 2. parçadan sonrasını okumamasına / sesin kesilmesine yol açabiliyordu).
     * Bozuk/anlaşılmayan yapıda orijinal veri aynen döner.
     */
    private fun keepMoofMdat(b: ByteArray): ByteArray {
        try {
            val out = java.io.ByteArrayOutputStream(b.size)
            var p = 0
            var kept = 0
            while (p + 8 <= b.size) {
                var size = ((b[p].toLong() and 0xff) shl 24) or ((b[p + 1].toLong() and 0xff) shl 16) or
                    ((b[p + 2].toLong() and 0xff) shl 8) or (b[p + 3].toLong() and 0xff)
                if (size == 1L) {
                    if (p + 16 > b.size) return b
                    size = 0
                    for (i in 8 until 16) size = (size shl 8) or (b[p + i].toLong() and 0xff)
                } else if (size == 0L) {
                    size = (b.size - p).toLong()
                }
                if (size < 8 || p + size > b.size) return b
                val type = String(b, p + 4, 4, Charsets.ISO_8859_1)
                if (type == "moof" || type == "mdat") {
                    out.write(b, p, size.toInt())
                    kept++
                } else if (type != "styp" && type != "sidx" && type != "emsg" && type != "prft" && type != "free" && type != "skip") {
                    return b   // tanınmayan kutu: dokunma
                }
                p += size.toInt()
            }
            if (p != b.size || kept == 0) return b
            return out.toByteArray()
        } catch (e: Exception) {
            return b
        }
    }

    private fun segment(d: Item, s: Seg, ts: Boolean, init: Boolean = false): ByteArray {
        var tries = 0
        while (true) {
            gate(d)
            if (d.cancelled) throw Exception("İptal")
            try {
                val k = dopen(d, s.url, s.range)
                try {
                    val code = k.code
                    if (code != 200 && code != 206) throw Exception("HTTP $code")
                    var b = k.c.inputStream.use { it.readBytes() }
                    val key = s.key
                    if (key != null) b = dec(b, key, s.iv ?: seqIv(s.seq))
                    if (ts) b = stripFake(b) else if (!init) b = keepMoofMdat(b)
                    return b
                } finally {
                    k.c.disconnect()
                }
            } catch (e: Exception) {
                if (d.cancelled) throw e
                tries++
                if (tries > 5) throw e
                Thread.sleep(800L * tries)
            }
        }
    }
}
