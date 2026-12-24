package dev.tvdrop

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.annotation.VisibleForTesting
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom

/** Keeps the web server running while other apps are on screen. */
class ReceiverService : Service() {

    private lateinit var wakeLock: PowerManager.WakeLock

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        showNotification()
        val store = store(this)
        val newServer = WebServer(store, deviceName(this), pin(this)) { assets.open(it) }
        try {
            store.prepare()
            newServer.start()
            server = newServer
            error = false
        } catch (e: IOException) {
            Log.e("TvDrop", "Can't start the server", e)
            error = true
            stopSelf()
        }
        // Lets uploads finish if the TV dozes off. Released in onDestroy.
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tvdrop:server")
        if (!error) wakeLock.acquire()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) =
        if (error) START_NOT_STICKY else START_STICKY

    override fun onDestroy() {
        server?.stop()
        server = null
        if (wakeLock.isHeld) wakeLock.release()
        super.onDestroy()
    }

    private fun showNotification() {
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel("server", getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW),
            )
            Notification.Builder(this, "server")
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = builder
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notification))
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(1, notification)
        }
    }

    companion object {
        /** The running server, or null when stopped. */
        @Volatile var server: WebServer? = null
            private set

        /** True when the last attempt to start failed. */
        @Volatile var error = false
            private set

        private var sharedStore: FileStore? = null

        @Synchronized
        fun store(context: Context): FileStore = sharedStore ?: run {
            val app = context.applicationContext
            @Suppress("DEPRECATION")
            val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            // Scanning is what makes a new photo or video show up in gallery and player apps.
            FileStore(File(downloads, "TV Drop")) { file ->
                MediaScannerConnection.scanFile(app, arrayOf(file.path), null, null)
            }.also { sharedStore = it }
        }

        /** Chosen once per install, so a phone that has connected before stays connected. */
        fun pin(context: Context): String {
            val prefs = context.getSharedPreferences("tvdrop", Context.MODE_PRIVATE)
            return prefs.getString("pin", null) ?: "%04d".format(SecureRandom().nextInt(10_000))
                .also { prefs.edit().putString("pin", it).apply() }
        }

        fun deviceName(context: Context): String =
            Settings.Global.getString(context.contentResolver, "device_name")?.takeIf { it.isNotBlank() }
                ?: Build.MODEL ?: "TV"

        @VisibleForTesting var addressForTest: String? = null

        /** The TV's address on the home network; wired first, then Wi-Fi, never a VPN. */
        fun localAddress(): String? = addressForTest ?: runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
                .sortedBy { nic -> listOf("eth", "wlan").indexOfFirst { nic.name.startsWith(it) }.let { if (it < 0) 9 else it } }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
                ?.hostAddress
        }.getOrNull()
    }
}
