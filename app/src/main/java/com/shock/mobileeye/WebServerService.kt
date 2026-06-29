package com.shock.mobileeye

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import fi.iki.elonen.NanoHTTPD
import java.net.NetworkInterface

class WebServerService : Service() {

    private var server: WebServer? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val port = intent?.getIntExtra(EXTRA_PORT, DEFAULT_PORT) ?: DEFAULT_PORT
        if (server == null) {
            try {
                val s = WebServer(applicationContext, port)
                s.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
                server = s
                Log.i(TAG, "Server started on port $port")
            } catch (e: Exception) {
                Log.e(TAG, "start failed", e)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        startForeground(NOTIF_ID, buildNotification(port))
        return START_STICKY
    }

    override fun onDestroy() {
        try { server?.stop() } catch (_: Exception) {}
        server = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(port: Int): Notification {
        val ip = getLanIp() ?: "?"
        val url = "http://$ip:$port"
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_eye)
            .setContentTitle("mobileEye — serving on $url")
            .setContentText("Open this URL in any browser on the same Wi-Fi.")
            .setStyle(NotificationCompat.BigTextStyle().bigText("Browse to $url from any device on the same Wi-Fi."))
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
                mgr.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "mobileEye server", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
    }

    companion object {
        private const val TAG = "WebServerService"
        const val DEFAULT_PORT = 8000
        const val EXTRA_PORT = "port"
        private const val NOTIF_ID = 7001
        private const val CHANNEL_ID = "mobileeye_server"

        /** Best-effort LAN IPv4 of the device (Wi-Fi or USB-tether). */
        fun getLanIp(): String? {
            try {
                for (nif in NetworkInterface.getNetworkInterfaces().toList()) {
                    if (!nif.isUp || nif.isLoopback) continue
                    for (addr in nif.inetAddresses.toList()) {
                        if (addr.isLoopbackAddress) continue
                        val ip = addr.hostAddress ?: continue
                        if (ip.contains(':')) continue  // skip IPv6
                        if (ip.split('.').size == 4) return ip
                    }
                }
            } catch (e: Exception) { Log.w(TAG, "ip lookup: $e") }
            return null
        }
    }
}
