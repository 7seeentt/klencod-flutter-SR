package screen.req.you

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

class MainActivity : FlutterActivity() {

    companion object {
        private const val CHANNEL = "screenrec/native"
        private const val REQ_NOTIF = 11
        private const val REQ_AUDIO = 12
        private const val REQ_PROJ = 13
    }

    private var pending: MethodChannel.Result? = null
    private var wantAudio = false
    private var projCode = 0
    private var projData: Intent? = null

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, CHANNEL)
            .setMethodCallHandler { call, result -> handle(call, result) }
    }

    private fun prefs() = getSharedPreferences("screenrec", Context.MODE_PRIVATE)

    private fun handle(call: MethodCall, result: MethodChannel.Result) {
        try {
            when (call.method) {
                "getState" -> result.success(
                    mapOf(
                        "status" to RecState.status,
                        "elapsed" to RecState.elapsedMs(),
                        "saved" to RecState.consumeSaved()
                    )
                )
                "hasAudioPermission" ->
                    result.success(checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                "prepare" -> {
                    if (pending != null) {
                        result.success(false)
                        return
                    }
                    pending = result
                    wantAudio = call.argument<Boolean>("audio") ?: false
                    stepNotification()
                }
                "begin" -> begin(call, result)
                "pause" -> sendAction(RecorderService.ACTION_PAUSE, result)
                "resume" -> sendAction(RecorderService.ACTION_RESUME, result)
                "stop" -> sendAction(RecorderService.ACTION_STOP, result)
                "loadSettings" -> {
                    val sp = prefs()
                    result.success(
                        mapOf(
                            "resolution" to sp.getInt("resolution", 1080),
                            "fps" to sp.getInt("fps", 30),
                            "bitrate" to sp.getInt("bitrate", 8),
                            "audio" to sp.getBoolean("audio", true),
                            "countdown" to sp.getInt("countdown", 3),
                            "stopOnScreenOff" to sp.getBoolean("stopOnScreenOff", true)
                        )
                    )
                }
                "saveSettings" -> {
                    prefs().edit()
                        .putInt("resolution", call.argument<Int>("resolution") ?: 1080)
                        .putInt("fps", call.argument<Int>("fps") ?: 30)
                        .putInt("bitrate", call.argument<Int>("bitrate") ?: 8)
                        .putBoolean("audio", call.argument<Boolean>("audio") ?: true)
                        .putInt("countdown", call.argument<Int>("countdown") ?: 3)
                        .putBoolean("stopOnScreenOff", call.argument<Boolean>("stopOnScreenOff") ?: true)
                        .apply()
                    result.success(true)
                }
                "list" -> Thread {
                    val items = try { Library.list(this) } catch (e: Exception) { emptyList() }
                    runOnUiThread { result.success(items) }
                }.start()
                "thumbnail" -> {
                    val uri = call.argument<String>("uri") ?: ""
                    Thread {
                        val bytes = Library.thumbnail(this, uri)
                        runOnUiThread { result.success(bytes) }
                    }.start()
                }
                "delete" -> result.success(Library.delete(this, call.argument<String>("uri") ?: ""))
                "rename" -> result.success(
                    Library.rename(this, call.argument<String>("uri") ?: "", call.argument<String>("name") ?: "")
                )
                "share" -> {
                    val uri = Uri.parse(call.argument<String>("uri") ?: "")
                    val i = Intent(Intent.ACTION_SEND)
                        .setType("video/mp4")
                        .putExtra(Intent.EXTRA_STREAM, uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    startActivity(Intent.createChooser(i, "مشاركة الفيديو"))
                    result.success(true)
                }
                "openExternal" -> {
                    val uri = Uri.parse(call.argument<String>("uri") ?: "")
                    try {
                        startActivity(
                            Intent(Intent.ACTION_VIEW)
                                .setDataAndType(uri, "video/mp4")
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        )
                        result.success(true)
                    } catch (e: Exception) {
                        result.success(false)
                    }
                }
                "showInFolder" -> {
                    try {
                        val dir = DocumentsContract.buildDocumentUri(
                            "com.android.externalstorage.documents", "primary:Movies/ScreenRec"
                        )
                        startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(dir, "vnd.android.document/directory"))
                        result.success(true)
                    } catch (e: Exception) {
                        result.success(false)
                    }
                }
                else -> result.notImplemented()
            }
        } catch (e: Exception) {
            result.error("native", e.message ?: "error", null)
        }
    }

    private fun sendAction(action: String, result: MethodChannel.Result) {
        startService(Intent(this, RecorderService::class.java).setAction(action))
        result.success(true)
    }

    // ---------------------------------------------------------------- start flow

    private fun stepNotification() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        } else {
            stepAudio()
        }
    }

    private fun stepAudio() {
        if (wantAudio && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO)
        } else {
            stepProjection()
        }
    }

    private fun stepProjection() {
        val mgr = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mgr.createScreenCaptureIntent(), REQ_PROJ)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQ_NOTIF -> stepAudio()
            REQ_AUDIO -> stepProjection()
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PROJ) {
            val r = pending
            pending = null
            if (resultCode == RESULT_OK && data != null) {
                projCode = resultCode
                projData = data
                r?.success(true)
            } else {
                projData = null
                r?.success(false)
            }
        }
    }

    private fun begin(call: MethodCall, result: MethodChannel.Result) {
        val data = projData
        if (data == null) {
            result.error("noproj", Msg.DENIED, null)
            return
        }
        val i = Intent(this, RecorderService::class.java)
            .setAction(RecorderService.ACTION_START)
            .putExtra("code", projCode)
            .putExtra("data", data)
            .putExtra("res", call.argument<Int>("resolution") ?: 1080)
            .putExtra("fps", call.argument<Int>("fps") ?: 30)
            .putExtra("bitrate", call.argument<Int>("bitrate") ?: 8)
            .putExtra("audio", call.argument<Boolean>("audio") ?: false)
            .putExtra("screenOff", call.argument<Boolean>("stopOnScreenOff") ?: true)
        projData = null
        startForegroundService(i)
        // Send the app to the background so the recorded screen is the user's content.
        Handler(Looper.getMainLooper()).postDelayed({ moveTaskToBack(true) }, 400)
        result.success(true)
    }
}
