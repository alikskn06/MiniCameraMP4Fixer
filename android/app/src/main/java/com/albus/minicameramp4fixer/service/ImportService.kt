package com.albus.minicameramp4fixer.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import com.albus.minicameramp4fixer.MainActivity
import com.albus.minicameramp4fixer.R
import com.albus.minicameramp4fixer.core.AppState
import com.albus.minicameramp4fixer.core.CameraImport
import com.albus.minicameramp4fixer.core.ImportStep
import com.albus.minicameramp4fixer.core.LocaleHelper
import kotlin.concurrent.thread

/** Kameradan aktarımı ekran kapansa da sürdüren servis; işin kendisi [CameraImport.run] içindedir. */
class ImportService : Service() {

    companion object {
        const val ACTION_CANCEL = "com.albus.minicameramp4fixer.action.IMPORT_CANCEL"
        private const val CHANNEL_ID = "import_channel"
        private const val NOTIFICATION_ID = 1003
        private const val NOTIFICATION_DONE_ID = 1004
        private const val WAKELOCK_TIMEOUT_MS = 6L * 60L * 60L * 1000L
    }

    private var worker: Thread? = null
    @Volatile private var lastNotifyAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AppState.init(applicationContext)
        val ctx = LocaleHelper.wrapContext(this)
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, ctx.getString(R.string.import_title), NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            CameraImport.cancel()
            if (worker == null) stopSelf()
            return START_NOT_STICKY
        }
        if (worker != null) return START_NOT_STICKY
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, progressNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, progressNotification())
        }
        if (!CameraImport.isBusy) {
            // Süreç yeniden başladıysa seçim bellekte yoktur; yapılacak iş de yok.
            finish()
            return START_NOT_STICKY
        }
        worker = thread(name = "camera-import") {
            val lock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MiniCameraMP4Fixer:import")
            lock.acquire(WAKELOCK_TIMEOUT_MS)
            CameraImport.progressListener = ::updateProgress
            try {
                CameraImport.run(applicationContext)
            } finally {
                CameraImport.progressListener = null
                if (lock.isHeld) lock.release()
                AppState.onMain {
                    notifyDone()
                    finish()
                }
            }
        }
        return START_NOT_STICKY
    }

    /** Android 15+: dataSync süre sınırı. Aktarım durdurulur; kameradan silme yapılmaz. */
    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    override fun onTimeout(startId: Int, fgsType: Int) {
        CameraImport.cancel()
        finish()
    }

    private fun finish() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun updateProgress() {
        val now = System.currentTimeMillis()
        if (now - lastNotifyAt < 700L) return
        lastNotifyAt = now
        AppState.onMain { if (CameraImport.isBusy) notify(NOTIFICATION_ID, progressNotification()) }
    }

    private fun notify(id: Int, notification: Notification) {
        try {
            getSystemService(NotificationManager::class.java)?.notify(id, notification)
        } catch (_: Exception) {
            // bildirim izni yoksa sessizce geç
        }
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 11,
        Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun progressNotification(): Notification {
        val ctx = LocaleHelper.wrapContext(this)
        val title = ctx.getString(
            when (CameraImport.step) {
                ImportStep.VERIFYING -> R.string.import_verifying
                ImportStep.DELETING -> R.string.import_deleting
                else -> R.string.import_copying
            }
        )
        val cancel = PendingIntent.getService(
            this, 12, Intent(this, ImportService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("$title ${CameraImport.progressIndex}/${CameraImport.progressCount}")
            .setContentText(CameraImport.progressFile)
            .setOngoing(true)
            .setSilent(true)
            .setProgress(100, (CameraImport.progress * 100).toInt(), false)
            .setContentIntent(openApp())
            .addAction(0, ctx.getString(R.string.notif_cancel), cancel)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun notifyDone() {
        val result = CameraImport.result ?: return
        val ctx = LocaleHelper.wrapContext(this)
        val ok = result.error == null && !result.cancelled && result.failed == 0
        val text = ctx.getString(R.string.import_done_counts, result.copied, result.alreadyThere, result.failed)
        notify(
            NOTIFICATION_DONE_ID,
            NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(ctx.getString(if (ok) R.string.import_done_ok else R.string.import_done_problem))
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(openApp())
                .build()
        )
    }
}
