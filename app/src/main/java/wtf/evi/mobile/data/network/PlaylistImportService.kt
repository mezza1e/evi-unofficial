package wtf.evi.mobile.data.network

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
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import wtf.evi.mobile.EviApplication
import wtf.evi.mobile.MainActivity
import wtf.evi.mobile.PlaylistImportUiState
import wtf.evi.mobile.R

/**
 * Foreground data-sync service holding a partial wake lock and Wi-Fi lock while long playlist
 * imports (including on-device `yt-dlp` fallback downloads) run, preventing Android Doze or
 * screen-off standby from stalling overnight imports.
 */
class PlaylistImportService : Service() {

    companion object {
        private const val CHANNEL_ID = "evi_playlist_import"
        private const val NOTIFICATION_ID = 4102
        private const val ACTION_START = "wtf.evi.mobile.action.START_IMPORT_SYNC"
        private const val ACTION_CANCEL = "wtf.evi.mobile.action.CANCEL_IMPORT_SYNC"

        fun start(context: Context) {
            runCatching {
                val intent = Intent(context.applicationContext, PlaylistImportService::class.java).apply {
                    action = ACTION_START
                }
                ContextCompat.startForegroundService(context.applicationContext, intent)
            }
        }

        fun stop(context: Context) {
            runCatching {
                val intent = Intent(context.applicationContext, PlaylistImportService::class.java)
                context.applicationContext.stopService(intent)
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        acquireLocks()
        val initial = (application as? EviApplication)?.container?.playlistImportState?.value
            ?: PlaylistImportUiState(isImporting = true, statusMessage = "Importing playlist...")
        promoteForeground(buildNotification(initial))
        observeImportState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            (application as? EviApplication)?.container?.cancelPlaylistImport()
            stopSelfCleanly()
            return START_NOT_STICKY
        }
        val current = (application as? EviApplication)?.container?.playlistImportState?.value
        if (current != null && !current.isImporting) {
            stopSelfCleanly()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    private fun observeImportState() {
        val container = (application as? EviApplication)?.container ?: run {
            stopSelfCleanly()
            return
        }
        stateJob?.cancel()
        stateJob = serviceScope.launch {
            container.playlistImportState.collectLatest { state ->
                if (state.isImporting) {
                    val mgr = getSystemService(NotificationManager::class.java)
                    mgr?.notify(NOTIFICATION_ID, buildNotification(state))
                } else {
                    stopSelfCleanly()
                }
            }
        }
    }

    private fun promoteForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java) ?: return
            if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
                mgr.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "Playlist Imports",
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = "Shows progress while importing playlists and tracks"
                        setShowBadge(false)
                    }
                )
            }
        }
    }

    private fun buildNotification(state: PlaylistImportUiState): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelIntent = Intent(this, PlaylistImportService::class.java).apply {
            action = ACTION_CANCEL
        }
        val cancelPi = PendingIntent.getService(
            this,
            1,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val progressPct = state.progressFraction?.let { (it * 100f).toInt().coerceIn(0, 100) }
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Importing playlist")
            .setContentText(state.statusMessage ?: "Reading playlist...")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentPi)
            .addAction(0, "Cancel", cancelPi)
        if (progressPct != null) {
            builder.setProgress(100, progressPct, false)
        } else {
            builder.setProgress(100, 0, true)
        }
        return builder.build()
    }

    private fun acquireLocks() {
        runCatching {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Evi:PlaylistImportWakeLock")?.apply {
                setReferenceCounted(false)
                acquire(45L * 60L * 1000L)
            }
        }
        runCatching {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            @Suppress("DEPRECATION")
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm?.createWifiLock(mode, "Evi:PlaylistImportWifiLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
    }

    private fun stopSelfCleanly() {
        releaseLocks()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stateJob?.cancel()
        serviceScope.cancel()
        releaseLocks()
        super.onDestroy()
    }
}
