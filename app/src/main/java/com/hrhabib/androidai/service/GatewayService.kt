package com.hrhabib.androidai.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.hrhabib.androidai.MainActivity
import com.hrhabib.androidai.R
import com.hrhabib.androidai.inference.EngineHolder
import com.hrhabib.androidai.server.AiGatewayServer
import com.hrhabib.androidai.server.GatewayConfig
import com.hrhabib.androidai.util.AndroidDeviceInfo
import com.hrhabib.androidai.util.LogBus
import com.hrhabib.androidai.util.NetworkInfo

/** Live state of the gateway, read by the Activity to paint its UI. */
object GatewayState {
    @Volatile
    var running: Boolean = false

    @Volatile
    var port: Int = 8080

    @Volatile
    var server: AiGatewayServer? = null
}

/**
 * Foreground service that owns the HTTP gateway. It keeps the process
 * (and the loaded llama.cpp context) alive while the screen is off,
 * holds a partial wake lock + Wi-Fi lock so generations are not
 * throttled by doze, and shows a persistent notification with a Stop
 * action. The model itself is loaded through the shared [EngineHolder]
 * so the in-app chat and remote clients always use the same engine.
 */
class GatewayService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Make sure the multi-backend router (llama.cpp / Gemini Nano /
        // LiteRT-LM / MediaPipe) is installed before the server grabs
        // EngineHolder.engine below.
        EngineHolder.init(this)

        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val port = intent?.getIntExtra(EXTRA_PORT, DEFAULT_PORT) ?: DEFAULT_PORT
        val apiKey = intent?.getStringExtra(EXTRA_API_KEY) ?: ""

        startForegroundCompat(port)
        acquireLocks()

        try {
            synchronized(GatewayState) {
                val existing = GatewayState.server
                if (existing == null || !existing.isRunning || GatewayState.port != port) {
                    existing?.stop()
                    val server = AiGatewayServer(
                        engine = EngineHolder.engine,
                        config = GatewayConfig(port = port, apiKey = apiKey),
                        deviceProvider = { AndroidDeviceInfo.profile(this) },
                        modelNameProvider = { EngineHolder.engine.loadedModelName },
                        logger = { LogBus.log(it) },
                    )
                    server.start()
                    GatewayState.server = server
                    GatewayState.port = port
                }
            }
            GatewayState.running = true
            LogBus.log("Gateway started: " + NetworkInfo.chatEndpoint(port) + "  (OpenAI-compatible)")
        } catch (e: Exception) {
            GatewayState.running = false
            LogBus.log("Gateway FAILED to start: ${e.message}")
            stopSelf()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        synchronized(GatewayState) {
            GatewayState.server?.stop()
            GatewayState.server = null
            GatewayState.running = false
        }
        releaseLocks()
        super.onDestroy()
    }

    private fun startForegroundCompat(port: Int) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "AI gateway server",
                NotificationManager.IMPORTANCE_LOW,
            ).apply { description = "Keeps the on-device AI gateway reachable on your Wi-Fi" }
            manager.createNotificationChannel(channel)
        }

        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                this.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            flags,
        )
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, GatewayService::class.java).setAction(ACTION_STOP),
            flags,
        )

        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_robot)
            .setContentTitle("AndroidAi gateway running")
            .setContentText(NetworkInfo.endpoint(port) + "/v1  ·  tap to open, Stop to end")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stopPendingIntent).build())
            .build()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun acquireLocks() {
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "AndroidAi:GatewayWake",
            ).apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
        try {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val mode = if (Build.VERSION.SDK_INT >= 29) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL
            }
            wifiLock = wifiManager.createWifiLock(mode, "AndroidAi:GatewayWifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseLocks() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        try {
            wifiLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
        wifiLock = null
    }

    companion object {
        const val ACTION_STOP = "com.hrhabib.androidai.STOP_GATEWAY"
        const val EXTRA_PORT = "port"
        const val EXTRA_API_KEY = "api_key"
        const val DEFAULT_PORT = 8080
        const val CHANNEL_ID = "androidai_gateway"
        const val NOTIF_ID = 1001

        fun startIntent(context: Context, port: Int, apiKey: String): Intent =
            Intent(context, GatewayService::class.java).apply {
                putExtra(EXTRA_PORT, port)
                putExtra(EXTRA_API_KEY, apiKey)
            }
    }
}
