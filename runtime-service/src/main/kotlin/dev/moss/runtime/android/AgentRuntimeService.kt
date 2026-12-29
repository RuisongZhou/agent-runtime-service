package dev.moss.runtime.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import dev.moss.runtime.R
import java.io.FileDescriptor
import java.io.PrintWriter

/** Exposes the Runtime to callers on this device and keeps the process available for guests. */
class AgentRuntimeService : Service() {
    private val runtime get() = application as RuntimeApplication

    override fun onBind(intent: Intent): IBinder = LocalRuntimeBinder(this, runtime.core)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val channel = NotificationChannel(CHANNEL, getString(R.string.app_name), NotificationManager.IMPORTANCE_MIN)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val notification = Notification.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.app_name))
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .build()
        startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        runtime.foreground = true
        return START_STICKY
    }

    override fun onDestroy() {
        runtime.foreground = false
        super.onDestroy()
    }

    override fun dump(fd: FileDescriptor, writer: PrintWriter, args: Array<out String>?) {
        writer.print(runtime.core.dump())
    }

    private companion object {
        const val CHANNEL = "runtime"
    }
}

/** Entrance for apps without the platform permission. Separate, so that it can be left out of a deployment. */
class AppRuntimeService : Service() {
    override fun onBind(intent: Intent): IBinder = (application as RuntimeApplication).run { AppRuntimeBinder(core, pairings) }

    /** It is only meant to be bound, but any app could start it. */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        stopSelf(startId)
        return START_NOT_STICKY
    }
}

/** Separate component so that handing over guest streams needs its own permission. */
class GuestChannelService : Service() {
    override fun onBind(intent: Intent): IBinder = (application as RuntimeApplication).guests
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        try {
            context.startForegroundService(Intent(context, AgentRuntimeService::class.java))
            Log.i("AgentRuntime", "foreground start requested by $action")
        } catch (error: IllegalStateException) {
            Log.e("AgentRuntime", "foreground start rejected after $action", error)
        } catch (error: SecurityException) {
            Log.e("AgentRuntime", "foreground start denied after $action", error)
        }
    }
}
