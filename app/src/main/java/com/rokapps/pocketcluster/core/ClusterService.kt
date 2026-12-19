package com.rokapps.pocketcluster.core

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
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.rokapps.pocketcluster.MainActivity
import com.rokapps.pocketcluster.PocketApp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Keeps the app process (and so the llama.cpp children) alive while this phone is a worker,
 * a coordinator or downloading a model: foreground notification, partial wake lock so the CPU
 * keeps computing with the screen off, and a low-latency Wi-Fi lock so the radio does not doze
 * between tokens.
 */
class ClusterService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var watch: Job? = null
    private var idleWatch: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Cluster", NotificationManager.IMPORTANCE_LOW))
        goForeground("Starting…")
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketCluster:compute").apply { acquire() }
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(mode, "PocketCluster:net").apply { acquire() }

        val cluster = (application as PocketApp).cluster
        // Live status: what a worker is doing (receiving / computing), the server's state, heat.
        watch = cluster.scope.launch {
            var last: Pair<String, String?>? = null
            while (true) {
                val content = statusText(cluster)
                if (content != last) { nm.notify(NOTIFICATION_ID, notification(content.first, content.second)); last = content }
                delay(2000)
            }
        }
        // The service decides itself when to stop. Stopping it from outside right after
        // startForegroundService() — before startForeground() ran — crashes the app.
        idleWatch = cluster.scope.launch {
            while (true) {
                delay(2000)
                if (!cluster.needsForeground) {
                    ServiceCompat.stopForeground(this@ClusterService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    break
                }
            }
        }
    }

    /**
     * Every startForegroundService() call must be answered with startForeground() within ~5 s,
     * including calls that reach an already-running service (onCreate is not called again).
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground("PocketCluster")
        return START_NOT_STICKY
    }

    /** Title line + optional detail line for the ongoing notification. */
    private fun statusText(cluster: Cluster): Pair<String, String?> {
        val role = cluster.role.value
        val health = DeviceInfo.health(this)
        val heat = health.takeIf { it.hot }?.let { "Hot (${it.label}): slowing down" }
        val transfers = cluster.models.transfers.value
        val (title, detail) = when {
            role == Cluster.Role.Worker -> cluster.workerActivity.value.let { a ->
                ("Worker · " + a.summary) to listOfNotNull(a.detail.ifEmpty { null }, cluster.coordinatorName()?.let { "Lending to $it" }).joinToString(" · ").ifEmpty { null }
            }
            role == Cluster.Role.Coordinator -> when (val s = cluster.serverState.value) {
                is Cluster.ServerState.Ready -> "Serving ${s.model.removeSuffix(".gguf")}" to
                    (listOf("port ${cluster.serverPort}", "${s.plan.shares.size} device(s)") + listOfNotNull(s.note)).joinToString(" · ")
                is Cluster.ServerState.Loading -> "Loading model" to s.step
                is Cluster.ServerState.Failed -> "Server failed" to s.reason
                else -> "Coordinator" to null
            }
            transfers.isNotEmpty() -> "Downloading ${transfers.values.first().name}" to
                "${(transfers.values.first().fraction * 100).toInt()}%"
            else -> "Idle" to null
        }
        return title to (listOfNotNull(heat, detail).joinToString(" · ").ifEmpty { null })
    }

    private fun goForeground(text: String) = ServiceCompat.startForeground(
        this, NOTIFICATION_ID, notification(text),
        if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
    )

    override fun onDestroy() {
        running = false
        // Something started (a download, a role) in the window between the idle check and here.
        if ((application as PocketApp).cluster.needsForeground) runCatching { sync(this) }
        watch?.cancel()
        idleWatch?.cancel()
        wakeLock?.takeIf { it.isHeld }?.release()
        wifiLock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    private fun notification(text: String, detail: String? = null): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(text)
            .setContentText(detail ?: "PocketCluster")
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail ?: "PocketCluster"))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .build()
    }

    companion object {
        private const val CHANNEL = "cluster"
        private const val NOTIFICATION_ID = 1

        @Volatile private var running = false

        /**
         * Starts the service when something needs to keep running. Never stops it: the service
         * stops itself once idle (see idleWatch), which avoids the start/stop race.
         */
        fun sync(ctx: Context) {
            val cluster = (ctx.applicationContext as PocketApp).cluster
            if (cluster.needsForeground && !running) {
                ctx.startForegroundServiceCompat(Intent(ctx, ClusterService::class.java))
            }
        }
    }
}
