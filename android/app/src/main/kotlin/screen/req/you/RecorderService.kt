package screen.req.you

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.widget.Toast

class RecorderService : Service() {

    companion object {
        const val ACTION_START = "com.screenrec.rec.START"
        const val ACTION_PAUSE = "com.screenrec.rec.PAUSE"
        const val ACTION_RESUME = "com.screenrec.rec.RESUME"
        const val ACTION_STOP = "com.screenrec.rec.STOP"

        private const val CHANNEL_ID = "recording"
        private const val NOTIF_ID = 1
        private const val TAG = "RecorderService"
    }

    private val main = Handler(Looper.getMainLooper())

    private var projection: MediaProjection? = null
    private var recorder: ScreenRecorder? = null
    private var screenOffReceiver: BroadcastReceiver? = null

    @Volatile
    private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        when (intent?.action) {
            ACTION_START -> startRecording(intent)
            ACTION_PAUSE -> pauseRecording()
            ACTION_RESUME -> resumeRecording()
            ACTION_STOP -> stopRecording()
            else -> if (recorder == null) stopSelf()
        }

        return START_NOT_STICKY
    }

    private fun toast(msg: String) {
        main.post {
            Toast.makeText(
                applicationContext,
                msg,
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun startRecording(intent: Intent) {
        if (recorder != null) return

        createChannel()

        try {
            startForeground(
                NOTIF_ID,
                buildNotification(false),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            failAndExit(Msg.ERR_START)
            return
        }

        val code = intent.getIntExtra(
            "code",
            Activity.RESULT_CANCELED
        )

        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(
                "data",
                Intent::class.java
            )
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra<Intent>("data")
        }

        if (code != Activity.RESULT_OK || data == null) {
            failAndExit(Msg.DENIED)
            return
        }

        val result = ConfigFactory.create(
            this,
            intent.getIntExtra("res", 1080),
            intent.getIntExtra("fps", 30),
            intent.getIntExtra("bitrate", 8),
            intent.getBooleanExtra("audio", true)
        )

        val cfg = result.config

        if (cfg == null) {
            failAndExit(result.error ?: Msg.ERR_START)
            return
        }

        result.messages.forEach {
            toast(it)
        }

        // إصلاح مشكلة MediaProjection nullable
        val proj: MediaProjection

        try {
            val mgr = getSystemService(
                MediaProjectionManager::class.java
            )

            proj = mgr.getMediaProjection(code, data)
                ?: run {
                    failAndExit(Msg.ERR_START)
                    return
                }

        } catch (e: Exception) {
            Log.e(TAG, "getMediaProjection failed", e)
            failAndExit(Msg.ERR_START)
            return
        }

        // Required on Android 14+: register before creating VirtualDisplay
        proj.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    main.post {
                        stopRecording()
                    }
                }
            },
            main
        )

        projection = proj

        val rec = ScreenRecorder(
            this,
            proj,
            cfg
        ) {
            toast(it)
        }

        try {
            rec.start()
        } catch (e: Exception) {
            Log.e(TAG, "Recorder start failed", e)

            try {
                proj.stop()
            } catch (_: Exception) {
            }

            projection = null
            failAndExit(Msg.ERR_START)
            return
        }

        recorder = rec

        RecState.elapsedProvider = {
            rec.elapsedMs()
        }

        RecState.status = 1

        if (intent.getBooleanExtra("screenOff", true)) {

            val receiver = object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context?,
                    intent: Intent?
                ) {
                    stopRecording()
                }
            }

            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(
                    receiver,
                    IntentFilter(Intent.ACTION_SCREEN_OFF),
                    Context.RECEIVER_NOT_EXPORTED
                )
            } else {
                registerReceiver(
                    receiver,
                    IntentFilter(Intent.ACTION_SCREEN_OFF)
                )
            }

            screenOffReceiver = receiver
        }
    }

    private fun pauseRecording() {
        val rec = recorder ?: return

        rec.pause()

        RecState.status = 2

        updateNotification(true)
    }

    private fun resumeRecording() {
        val rec = recorder ?: return

        rec.resume()

        RecState.status = 1

        updateNotification(false)
    }

    private fun stopRecording() {
        if (stopping) return

        stopping = true

        val rec = recorder

        Thread {
            var uri: Uri? = null

            try {
                uri = rec?.stop()
            } catch (e: Exception) {
                Log.e(TAG, "Stop failed", e)
            }

            main.post {
                try {
                    projection?.stop()
                } catch (_: Exception) {
                }

                projection = null
                recorder = null

                RecState.elapsedProvider = null
                RecState.status = 0

                if (rec != null) {
                    if (uri != null) {
                        toast(Msg.SAVED)
                        RecState.setSaved(uri.toString())
                    } else {
                        toast(Msg.ERR_SAVE)
                    }
                }

                cleanupReceiver()

                stopForeground(
                    Service.STOP_FOREGROUND_REMOVE
                )

                stopSelf()

                stopping = false
            }
        }.start()
    }

    private fun failAndExit(msg: String) {
        toast(msg)

        RecState.status = 0

        cleanupReceiver()

        stopForeground(
            Service.STOP_FOREGROUND_REMOVE
        )

        stopSelf()
    }

    private fun cleanupReceiver() {
        screenOffReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Exception) {
            }
        }

        screenOffReceiver = null
    }

    override fun onDestroy() {
        cleanupReceiver()

        if (recorder != null && !stopping) {
            try {
                recorder?.stop()
            } catch (_: Exception) {
            }

            try {
                projection?.stop()
            } catch (_: Exception) {
            }

            recorder = null
            projection = null

            RecState.elapsedProvider = null
            RecState.status = 0
        }

        super.onDestroy()
    }

    // ------------------------------------------------------------
    // Notification
    // ------------------------------------------------------------

    private fun createChannel() {
        val nm = getSystemService(
            NotificationManager::class.java
        )

        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "التسجيل",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
    }

    private fun servicePi(
        action: String,
        code: Int
    ): PendingIntent {
        return PendingIntent.getService(
            this,
            code,
            Intent(
                this,
                RecorderService::class.java
            ).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or
                    PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    @Suppress("DEPRECATION")
    private fun buildNotification(
        paused: Boolean
    ): Notification {

        val launch = packageManager.getLaunchIntentForPackage(
            packageName
        )

        val builder = Notification.Builder(
            this,
            CHANNEL_ID
        )
            .setSmallIcon(
                android.R.drawable.presence_video_online
            )
            .setContentTitle(
                if (paused)
                    "التسجيل متوقف مؤقتاً"
                else
                    "جارٍ تسجيل الشاشة"
            )
            .setContentText(
                "اضغط للعودة إلى التطبيق"
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(
                Notification.CATEGORY_SERVICE
            )
            .addAction(
                0,
                if (paused) "استكمال" else "إيقاف مؤقت",
                servicePi(
                    if (paused)
                        ACTION_RESUME
                    else
                        ACTION_PAUSE,
                    1
                )
            )
            .addAction(
                0,
                "إنهاء",
                servicePi(
                    ACTION_STOP,
                    2
                )
            )

        if (launch != null) {
            builder.setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    launch,
                    PendingIntent.FLAG_IMMUTABLE or
                            PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
        }

        if (Build.VERSION.SDK_INT >= 31) {
            builder.setForegroundServiceBehavior(
                Notification.FOREGROUND_SERVICE_IMMEDIATE
            )
        }

        return builder.build()
    }

    private fun updateNotification(
        paused: Boolean
    ) {
        getSystemService(
            NotificationManager::class.java
        ).notify(
            NOTIF_ID,
            buildNotification(paused)
        )
    }
}