package screen.req.you

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.media.MediaCodecList
import android.media.MediaFormat
import android.net.Uri
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.util.Size
import android.view.Display
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object Msg {
    const val ERR_START = "تعذّر بدء التسجيل"
    const val ERR_SAVE = "تعذّر حفظ التسجيل"
    const val SAVED = "تم حفظ التسجيل في Movies/ScreenRec"
    const val DENIED = "لم تتم الموافقة على تسجيل الشاشة"
    const val NO_ENCODER = "جهازك لا يدعم ترميز H.264"
    const val NO_SIZE = "لا يدعم الجهاز أي دقة مناسبة للتسجيل"
    const val AUDIO_NO_PERM = "لم يُمنح إذن الصوت: سيُسجَّل الفيديو بدون صوت"
    const val AUDIO_UNSUPPORTED = "تعذّر التقاط الصوت الداخلي على هذا الجهاز، سيُسجَّل الفيديو بدون صوت (لم يُستخدم المايك)"
    const val AUDIO_FAILED = "توقف التقاط الصوت الداخلي أثناء التسجيل"
    fun resReduced(p: Int) = "تم خفض الدقة إلى ${p}p حسب دعم الجهاز"
    fun fpsReduced(f: Int) = "تم خفض معدل الإطارات إلى $f حسب دعم الجهاز"
}

/** Process-wide recording state (0 = idle, 1 = recording, 2 = paused). */
object RecState {
    @Volatile var status = 0
    @Volatile var elapsedProvider: (() -> Long)? = null
    private var saved: String? = null

    fun elapsedMs(): Long = elapsedProvider?.invoke() ?: 0L

    @Synchronized fun setSaved(uri: String) { saved = uri }

    @Synchronized fun consumeSaved(): String? {
        val s = saved
        saved = null
        return s
    }
}

data class RecordConfig(
    val width: Int,
    val height: Int,
    val dpi: Int,
    val fps: Int,
    val bitrate: Int,
    val codecName: String,
    val internalAudio: Boolean
)

class ConfigResult(val config: RecordConfig?, val messages: List<String>, val error: String?)

/** Builds a configuration the device's H.264 encoder really supports. */
object ConfigFactory {
    private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC

    fun create(ctx: Context, resolution: Int, fpsPref: Int, bitrateMbps: Int, wantAudio: Boolean): ConfigResult {
        val msgs = mutableListOf<String>()
        val dm = ctx.getSystemService(DisplayManager::class.java)
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
            ?: return ConfigResult(null, msgs, Msg.ERR_START)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)
        val realW = metrics.widthPixels
        val realH = metrics.heightPixels
        val shortSide = min(realW, realH)

        val encoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(MIME, true) } }
            .sortedByDescending { it.isHardwareAccelerated }
        if (encoders.isEmpty()) return ConfigResult(null, msgs, Msg.NO_ENCODER)

        val first = min(resolution, shortSide)
        val candidates = listOf(first) + listOf(1440, 1080, 720, 480).filter { it < first }

        for (target in candidates) {
            val scale = target.toDouble() / shortSide
            for (info in encoders) {
                val caps = try {
                    info.getCapabilitiesForType(MIME).videoCapabilities
                } catch (e: Exception) {
                    null
                } ?: continue
                val wa = max(caps.widthAlignment, 2)
                val ha = max(caps.heightAlignment, 2)
                val w = ((realW * scale).roundToInt() / wa) * wa
                val h = ((realH * scale).roundToInt() / ha) * ha
                if (w <= 0 || h <= 0 || !caps.isSizeSupported(w, h)) continue

                var fps = fpsPref
                try {
                    val upper = caps.getSupportedFrameRatesFor(w, h).upper.toInt()
                    if (upper < fps) {
                        fps = max(upper, 15)
                        msgs += Msg.fpsReduced(fps)
                    }
                } catch (_: Exception) {
                }
                if (target < resolution && target < shortSide) msgs += Msg.resReduced(target)

                val bitrate = caps.bitrateRange.clamp(bitrateMbps * 1_000_000)

                var audio = wantAudio
                if (audio && ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    audio = false
                    msgs += Msg.AUDIO_NO_PERM
                }
                return ConfigResult(
                    RecordConfig(w, h, metrics.densityDpi, fps, bitrate, info.name, audio), msgs, null
                )
            }
        }
        return ConfigResult(null, msgs, Msg.NO_SIZE)
    }
}

/** MediaStore access for the recordings library (Movies/ScreenRec). */
object Library {
    private val BASE: Uri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI

    fun list(ctx: Context): List<Map<String, Any?>> {
        val out = ArrayList<Map<String, Any?>>()
        val proj = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.SIZE
        )
        val sel = MediaStore.Video.Media.RELATIVE_PATH + " LIKE ?"
        val args = arrayOf("Movies/ScreenRec%")
        ctx.contentResolver.query(BASE, proj, sel, args, MediaStore.Video.Media.DATE_ADDED + " DESC")
            ?.use { c ->
                while (c.moveToNext()) {
                    val uri = ContentUris.withAppendedId(BASE, c.getLong(0))
                    out.add(
                        mapOf(
                            "uri" to uri.toString(),
                            "name" to (c.getString(1) ?: "video.mp4"),
                            "duration" to c.getLong(2),
                            "date" to c.getLong(3) * 1000L,
                            "size" to c.getLong(4)
                        )
                    )
                }
            }
        return out
    }

    fun thumbnail(ctx: Context, uri: String): ByteArray? = try {
        val bmp = ctx.contentResolver.loadThumbnail(Uri.parse(uri), Size(480, 270), null)
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 80, bos)
        bos.toByteArray()
    } catch (e: Exception) {
        null
    }

    fun delete(ctx: Context, uri: String): Boolean = try {
        ctx.contentResolver.delete(Uri.parse(uri), null, null) > 0
    } catch (e: Exception) {
        false
    }

    fun rename(ctx: Context, uri: String, newName: String): Boolean {
        var n = newName.trim().replace(Regex("[\\\\/:*?\"<>|]"), "_")
        if (n.isEmpty()) return false
        if (!n.lowercase().endsWith(".mp4")) n += ".mp4"
        return try {
            val v = android.content.ContentValues()
            v.put(MediaStore.Video.Media.DISPLAY_NAME, n)
            ctx.contentResolver.update(Uri.parse(uri), v, null, null) > 0
        } catch (e: Exception) {
            false
        }
    }
}
