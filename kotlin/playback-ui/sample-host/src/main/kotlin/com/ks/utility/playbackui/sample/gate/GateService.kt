package com.ks.utility.playbackui.sample.gate

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Runs one phase of the device gate as a foreground media service, as a real app plays in the
 * background: `am start-foreground-service -n .../.gate.GateService -e phase idle|call|countdown|background -e base http://127.0.0.1:PORT`.
 * Results are `GATE` lines in the log, tag `ks-gate`.
 */
class GateService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val phase = intent?.getStringExtra("phase") ?: return START_NOT_STICKY
        val base = intent.getStringExtra("base") ?: return START_NOT_STICKY
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("gate", "Gate", NotificationManager.IMPORTANCE_LOW))
        val notification = Notification.Builder(this, "gate").setContentTitle("Playback gate: $phase").setSmallIcon(android.R.drawable.ic_media_play).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK) else startForeground(1, notification)
        scope.launch {
            val gate = Gate(applicationContext, base, scope)
            runCatching {
                when (phase) {
                    "idle" -> gate.idle(intent.getIntExtra("window", 20))
                    "call" -> gate.call()
                    "countdown" -> gate.countdown()
                    "background" -> gate.background(intent.getIntExtra("window", 40))
                    else -> gate.fail("phase", "unknown phase $phase")
                }
            }.onFailure { Log.e(TAG, "GATE crashed", it); gate.fail("phase $phase", "crashed: $it") }
            gate.result(phase)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
