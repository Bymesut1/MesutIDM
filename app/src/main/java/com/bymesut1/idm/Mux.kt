package com.bymesut1.idm

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

class MuxOut(val ok: Boolean, val ext: String, val hasVideo: Boolean, val msg: String) {
    /** Ses-görüntü kayması düzeltildiyse uygulanan kayma (mikrosaniye, 0 = düzeltme gerekmedi). */
    var syncUs: Long = 0L
}

/**
 * Android'in kendi MediaExtractor/MediaMuxer'ı ile (ek kütüphane yok) ses+video birleştirme
 * ve TS -> MP4 dönüştürme. Sadece yeniden paketleme yapar, kalite kaybı olmaz.
 */
object Mux {
    private class Src(val ex: MediaExtractor, val format: MediaFormat) {
        var outTrack = -1
    }

    private fun open(f: File, prefix: String): Src? {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(f.absolutePath)
            for (i in 0 until ex.trackCount) {
                val fm = ex.getTrackFormat(i)
                val mime = fm.getString(MediaFormat.KEY_MIME)
                if (mime != null && mime.startsWith(prefix)) {
                    ex.selectTrack(i)
                    return Src(ex, fm)
                }
            }
        } catch (e: Exception) {
        }
        try {
            ex.release()
        } catch (e: Exception) {
        }
        return null
    }

    fun merge(inputs: List<File>, out: File, onBytes: (Long) -> Unit, cancelled: () -> Boolean): MuxOut {
        var v: Src? = null
        var a: Src? = null
        var vFile: File? = null
        var aFile: File? = null
        try {
            for (f in inputs) {
                if (v == null) {
                    v = open(f, "video/")
                    if (v != null) vFile = f
                }
                if (a == null) {
                    a = open(f, "audio/")
                    if (a != null) aFile = f
                }
            }
            if (v == null && a == null) return MuxOut(false, "", false, "medya izi bulunamadı")
            val vm = v?.format?.getString(MediaFormat.KEY_MIME) ?: ""
            val am = a?.format?.getString(MediaFormat.KEY_MIME) ?: ""
            val mp4 = MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            val webm = MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
            val webmFirst = vm == "video/x-vnd.on2.vp9" || vm == "video/x-vnd.on2.vp8" ||
                (vm.isEmpty() && (am == "audio/opus" || am == "audio/vorbis"))
            val order = if (webmFirst) intArrayOf(webm, mp4) else intArrayOf(mp4, webm)
            var err = ""
            for (fmt in order) {
                val r = attempt(v, a, out, fmt, onBytes, cancelled)
                if (r == null) {
                    val ext = if (fmt == mp4) (if (v != null) "mp4" else "m4a") else "webm"
                    val res = MuxOut(true, ext, v != null, "")
                    if (v != null && a != null) res.syncUs = fixSync(v, a, vFile, aFile, out, fmt, cancelled)
                    return res
                }
                err = r
                if (cancelled()) break
            }
            return MuxOut(false, "", v != null, err)
        } finally {
            try {
                v?.ex?.release()
            } catch (e: Exception) {
            }
            try {
                a?.ex?.release()
            } catch (e: Exception) {
            }
        }
    }

    /** Dosyadaki ilk video (gösterilen ilk kare) veya ses örneğinin zamanı; bulunamazsa -1. */
    private fun firstTimeUs(f: File, prefix: String): Long {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(f.absolutePath)
            var idx = -1
            for (i in 0 until ex.trackCount) {
                val mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
                if (mime != null && mime.startsWith(prefix)) {
                    idx = i
                    break
                }
            }
            if (idx < 0) return -1L
            ex.selectTrack(idx)
            ex.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            var min = Long.MAX_VALUE
            var n = 0
            // Videoda B-kareler yüzünden sıra karışık olabilir: ilk birkaç örneğin en küçüğü ilk gösterilen karedir
            val limit = if (prefix == "video/") 12 else 1
            while (n < limit) {
                val t = ex.sampleTime
                if (t < 0) break
                if (t < min) min = t
                n++
                if (!ex.advance()) break
            }
            return if (min == Long.MAX_VALUE) -1L else min
        } catch (e: Exception) {
            return -1L
        } finally {
            try {
                ex.release()
            } catch (e: Exception) {
            }
        }
    }

    /**
     * Birleştirme sonrası ses ile görüntünün başlangıç farkını kaynak dosyalardaki farkla karşılaştırır.
     * Birleştirici farkı değiştirmişse (ses önde / geride) sesi (ya da görüntüyü) o kadar kaydırıp bir kez daha birleştirir.
     * İyileşme olmazsa ilk sonuç korunur. Döndürdüğü değer: uygulanan kayma (µs), yoksa 0.
     */
    private fun fixSync(
        v: Src, a: Src, vFile: File?, aFile: File?, out: File, fmt: Int, cancelled: () -> Boolean
    ): Long {
        try {
            if (vFile == null || aFile == null || cancelled()) return 0L
            val vs = firstTimeUs(vFile, "video/")
            val asrc = firstTimeUs(aFile, "audio/")
            val vo = firstTimeUs(out, "video/")
            val ao = firstTimeUs(out, "audio/")
            if (vs < 0 || asrc < 0 || vo < 0 || ao < 0) return 0L
            val want = vs - asrc
            val s = (vo - ao) - want          // sese eklenecek kayma
            if (Math.abs(s) < 12_000L) return 0L   // 12 ms altı fark duyulmaz
            val backup = File(out.parentFile, out.name + ".bak")
            if (backup.exists()) backup.delete()
            if (!out.renameTo(backup)) return 0L
            val aShift = if (s > 0) s else 0L
            val vShift = if (s < 0) -s else 0L
            val r = attempt(v, a, out, fmt, { _ -> }, cancelled, aShift, vShift)
            if (r != null) {
                try {
                    out.delete()
                } catch (e: Exception) {
                }
                backup.renameTo(out)
                return 0L
            }
            val vo2 = firstTimeUs(out, "video/")
            val ao2 = firstTimeUs(out, "audio/")
            val err2 = if (vo2 < 0 || ao2 < 0) Long.MAX_VALUE else Math.abs((vo2 - ao2) - want)
            if (err2 >= Math.abs(s)) {
                // İyileşmedi: ilk sonucu geri koy
                try {
                    out.delete()
                } catch (e: Exception) {
                }
                backup.renameTo(out)
                return 0L
            }
            backup.delete()
            return s
        } catch (e: Exception) {
            return 0L
        }
    }

    private fun attempt(
        v: Src?, a: Src?, out: File, fmt: Int,
        onBytes: (Long) -> Unit, cancelled: () -> Boolean,
        aShift: Long = 0L, vShift: Long = 0L
    ): String? {
        var mm: MediaMuxer? = null
        try {
            if (out.exists()) out.delete()
            v?.ex?.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            a?.ex?.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val m = MediaMuxer(out.absolutePath, fmt)
            mm = m
            if (v != null) {
                v.outTrack = m.addTrack(v.format)
                if (fmt == MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4 && v.format.containsKey(MediaFormat.KEY_ROTATION)) {
                    val rot = v.format.getInteger(MediaFormat.KEY_ROTATION)
                    if (rot % 90 == 0) m.setOrientationHint(rot)
                }
            }
            if (a != null) a.outTrack = m.addTrack(a.format)
            m.start()
            val buf = ByteBuffer.allocate(8 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            var vEnd = v == null
            var aEnd = a == null
            while (!vEnd || !aEnd) {
                if (cancelled()) throw Exception("İptal")
                var vt = Long.MAX_VALUE
                if (!vEnd) {
                    val t = v!!.ex.sampleTime
                    if (t < 0) vEnd = true else vt = t + vShift
                }
                var at = Long.MAX_VALUE
                if (!aEnd) {
                    val t = a!!.ex.sampleTime
                    if (t < 0) aEnd = true else at = t + aShift
                }
                if (vEnd && aEnd) break
                val useV = !vEnd && (aEnd || vt <= at)
                val s = if (useV) v!! else a!!
                buf.clear()
                val size = s.ex.readSampleData(buf, 0)
                if (size < 0) {
                    if (useV) vEnd = true else aEnd = true
                    continue
                }
                val flags = if ((s.ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                info.set(0, size, s.ex.sampleTime + (if (useV) vShift else aShift), flags)
                m.writeSampleData(s.outTrack, buf, info)
                onBytes(size.toLong())
                s.ex.advance()
            }
            m.stop()
            m.release()
            mm = null
            return null
        } catch (e: Exception) {
            try {
                mm?.release()
            } catch (x: Exception) {
            }
            try {
                out.delete()
            } catch (x: Exception) {
            }
            return e.message ?: e.toString()
        }
    }
}
