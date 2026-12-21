package dev.silas.glassvm.vm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import dev.silas.glassvm.MainActivity
import dev.silas.glassvm.R
import dev.silas.glassvm.glassVm

/** Keeps the process and the CPU awake while the VM runs. The VM itself lives in [VmController]. */
class VmService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val wakeLock by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "glassvm:vm")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @android.annotation.SuppressLint("WakelockTimeout") // held for as long as the user runs the VM
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // With the microphone type Android lets Linux hear the microphone also while the app is in the
        // background, as when the screen is off. It may only be asked for with the permission.
        val mic = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
            (if (mic) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        startForeground(1, notification(), types)
        val vm = glassVm.vm
        if (intent?.action == ACTION_STOP) {
            vm.stop()
            if (vm.state.value is VmState.Off) stopSelf()
        } else if (glassVm.imports.state.value.bytes == null && vm.start(glassVm.settings.current.value.vm) { main.post(::stopSelf) }) {
            if (!wakeLock.isHeld) wakeLock.acquire()
        } else if (vm.state.value is VmState.Off) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (wakeLock.isHeld) wakeLock.release()
        super.onDestroy()
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("vm", "Running Linux", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(this, 1, intent(this, ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val icon = Icon.createWithResource(this, R.drawable.ic_notification)
        return Notification.Builder(this, "vm")
            .setSmallIcon(icon)
            .setContentTitle("Linux is running")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(icon, "Shut down", stop).build())
            .build()
    }

    companion object {
        private const val ACTION_STOP = "stop"

        private fun intent(context: Context, action: String?) = Intent(context, VmService::class.java).setAction(action)

        fun start(context: Context) {
            context.startForegroundService(intent(context, null))
        }
    }
}
