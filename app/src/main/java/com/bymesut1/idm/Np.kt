package com.bymesut1.idm

import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.net.HttpURLConnection
import java.net.URL

/** NewPipeExtractor'ın ağ katmanı (HttpURLConnection; ek kütüphane gerekmez). */
class NpDownloader : Downloader() {
    override fun execute(request: Request): Response {
        val c = URL(request.url()).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 25000
        c.instanceFollowRedirects = true
        c.requestMethod = request.httpMethod()
        c.setRequestProperty("User-Agent", Np.UA)
        c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        val hs = request.headers()
        if (hs != null) {
            for ((k, vs) in hs) {
                if (vs == null || vs.isEmpty()) continue
                c.setRequestProperty(k, vs[0])
                for (i in 1 until vs.size) c.addRequestProperty(k, vs[i])
            }
        }
        val body = request.dataToSend()
        if (body != null) {
            c.doOutput = true
            c.outputStream.use { it.write(body) }
        }
        val code = c.responseCode
        if (code == 429) {
            c.disconnect()
            throw ReCaptchaException("reCaptcha Challenge requested", request.url())
        }
        val ins = if (code >= 400) c.errorStream else c.inputStream
        val text = ins?.bufferedReader()?.use { it.readText() } ?: ""
        val map = HashMap<String, List<String>>()
        for ((k, v) in c.headerFields) if (k != null && v != null) map[k] = v
        val last = c.url.toString()
        val msg = c.responseMessage ?: ""
        c.disconnect()
        return Response(code, msg, map, text, last)
    }
}

/** YouTube verisini NewPipeExtractor'dan çek ve uygulamanın Found listesine çevir. */
object Np {
    const val UA = "Mozilla/5.0 (Android 14; Mobile; rv:140.0) Gecko/140.0 Firefox/140.0"
    @Volatile private var ready = false

    @Synchronized
    private fun init() {
        if (ready) return
        NewPipe.init(NpDownloader())
        ready = true
    }

    fun resolve(id: String): YtResult? {
        try {
            init()
            val info = StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=$id")
            val title = info.name ?: "YouTube"
            val list = ArrayList<YFmt>()

            // video + ses ayrı (adaptive) akışlar
            for (v in info.videoOnlyStreams) {
                if (!v.isUrl || v.deliveryMethod != DeliveryMethod.PROGRESSIVE_HTTP) continue
                val f = v.format ?: continue
                list.add(
                    YFmt(
                        v.itag, v.content, f.mimeType, v.codec ?: "", 0, v.height,
                        v.resolution ?: "", v.bitrate.toLong(), sizeOf(v)
                    )
                )
            }
            // ses+video hazır (genelde 360p/720p) akışlar: kodek alanına "," ekleyerek "muxed" işaretlenir
            for (v in info.videoStreams) {
                if (!v.isUrl || v.deliveryMethod != DeliveryMethod.PROGRESSIVE_HTTP) continue
                val f = v.format ?: continue
                list.add(
                    YFmt(
                        v.itag, v.content, f.mimeType, (v.codec ?: "avc1") + ",mp4a", 0, v.height,
                        v.resolution ?: "", v.bitrate.toLong(), sizeOf(v)
                    )
                )
            }
            for (a in info.audioStreams) {
                if (!a.isUrl || a.deliveryMethod != DeliveryMethod.PROGRESSIVE_HTTP) continue
                val f = a.format ?: continue
                // dublajlı dillerde yalnızca varsayılan/orijinal ses kullanılsın
                val tr = a.audioTrackType
                if (tr != null && tr.name != "ORIGINAL") continue
                list.add(
                    YFmt(
                        a.itag, a.content, f.mimeType, a.codec ?: "", 0, 0,
                        "", maxOf(a.averageBitrate, a.bitrate).toLong(), sizeOf(a)
                    )
                )
            }

            val entries = ArrayList<Found>()
            entries.addAll(Yt.build(title, list, UA))
            // En iyi kalite (listenin ilk video+ses çifti) işaretlensin: ayrı video+ses indirilip cihazda birleştirilir
            entries.firstOrNull { it.kind == Found.PAIR }?.let {
                it.label = "★ En iyi kalite • " + it.label + " • NewPipe"
            }
            // HLS (canlı yayın / yedek). Parçalar temizlenip video+ses birleştirilir.
            val hls = info.hlsUrl
            if (!hls.isNullOrEmpty()) {
                entries.add(
                    Found(hls, U.safe(title).take(70) + ".mp4", "", Found.HLS, null,
                        "HLS • tüm kaliteler • video+ses birleşik • NewPipe", -1L, UA, 0)
                )
            }

            // altyazılar
            val base = U.safe(title).take(70)
            for (s in info.subtitles) {
                if (!s.isUrl) continue
                val ext = s.format?.suffix ?: "vtt"
                val lb = s.displayLanguageName ?: s.languageTag ?: "?"
                entries.add(
                    Found(s.content, "$base [${U.safe(lb)}].$ext", "", Found.FILE, null,
                        "Altyazı ($lb) • ${ext.uppercase()} • NewPipe", -1L, UA, 1)
                )
            }
            if (entries.isEmpty()) {
                Yt.err("np", "akış yok")
                return null
            }
            Yt.log?.invoke("np: ${entries.size} seçenek")
            return YtResult(title, entries, "NewPipe")
        } catch (e: Throwable) {
            Yt.err("np", e.javaClass.simpleName + ": " + (e.message ?: "").take(120))
            return null
        }
    }

    private fun sizeOf(s: org.schabi.newpipe.extractor.stream.Stream): Long =
        try {
            s.itagItem?.contentLength ?: -1L
        } catch (e: Throwable) {
            -1L
        }
}
