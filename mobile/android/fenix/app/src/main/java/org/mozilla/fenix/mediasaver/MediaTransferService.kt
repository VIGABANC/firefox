package org.mozilla.fenix.mediasaver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.IBinder
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors

/** Direct, anonymous, clear media only. Outputs are published after media validation. */
class MediaTransferService : Service() {
    private val workers = Executors.newFixedThreadPool(2)
    private val pending = java.util.concurrent.atomic.AtomicInteger(0)
    private lateinit var notifications: NotificationManager

    override fun onCreate() {
        super.onCreate()
        notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel("mediasaver", "MediaSaver downloads", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(7712, notice("Saving selected media"))
        val urls = intent?.getStringArrayListExtra("urls").orEmpty().distinct().filter { it.startsWith("https://") }
        if (urls.isEmpty()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        pending.addAndGet(urls.size)
        for (url in urls) workers.execute {
            val temporary = File(filesDir, "mediasaver-" + UUID.randomUUID() + ".part")
            try {
                val mime = transfer(url, temporary)
                verify(temporary)
                publish(temporary, mime)
                notifications.notify(temporary.name.hashCode(), notice("Saved to Downloads / MediaSaver"))
            } catch (_: Exception) {
                notifications.notify(temporary.name.hashCode(), notice("Download failed or format unsupported"))
            } finally {
                temporary.delete()
                if (pending.decrementAndGet() == 0) stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun notice(text: String): Notification {
        val open = Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS)
        val action = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "mediasaver")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("MediaSaver")
            .setContentText(text)
            .setContentIntent(action)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun addressAllowed(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress) return false
        val b = address.address
        val x = b[0].toInt() and 255
        val y = b[1].toInt() and 255
        val z = b[2].toInt() and 255
        if (b.size == 16) return (x and 224) == 32 && !(x == 32 && y == 1 && z == 13 && (b[3].toInt() and 255) == 184)
        return !(x == 0 || x >= 224 || x == 100 && y in 64..127 ||
            x == 192 && (y == 0 || y == 88 && z == 99) ||
            x == 198 && (y == 18 || y == 19 || y == 51 && z == 100) ||
            x == 203 && y == 0 && z == 113)
    }

    private fun transfer(raw: String, temporary: File): String {
        val uri = Uri.parse(raw)
        require(uri.scheme == "https" && uri.userInfo == null && (uri.port == -1 || uri.port == 443) && uri.host != null)
        require(InetAddress.getAllByName(uri.host).all(::addressAllowed))
        val connection = URL(raw).openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 12000
        connection.readTimeout = 18000
        connection.setRequestProperty("Accept-Encoding", "identity")
        try {
            require(connection.responseCode == 200)
            val mime = connection.contentType?.substringBefore(';')?.lowercase()?.trim().orEmpty()
            require(mime in setOf("video/mp4", "video/webm", "audio/mpeg", "audio/mp4", "audio/webm", "audio/x-m4a"))
            val length = connection.contentLengthLong
            require(length < 0 || length <= temporary.parentFile!!.usableSpace / 2)
            connection.inputStream.use { source ->
                FileOutputStream(temporary).use { target ->
                    val buffer = ByteArray(65536)
                    var bytes = 0L
                    while (true) {
                        val n = source.read(buffer)
                        if (n < 0) break
                        bytes += n
                        require(bytes < 2_000_000_000L && temporary.parentFile!!.usableSpace > 16_777_216L)
                        target.write(buffer, 0, n)
                    }
                }
            }
            require(temporary.length() > 0 && (length < 0 || temporary.length() == length))
            return mime
        } finally {
            connection.disconnect()
        }
    }

    private fun verify(file: File) {
        val reader = MediaExtractor()
        try {
            reader.setDataSource(file.absolutePath)
            require((0 until reader.trackCount).any { i ->
                val type = reader.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
                if (!type.startsWith("audio/") && !type.startsWith("video/")) false
                else {
                    reader.selectTrack(i)
                    reader.sampleSize > 0
                }
            })
        } finally {
            reader.release()
        }
    }

    private fun publish(file: File, mime: String) {
        val extension = when (mime) {
            "audio/mpeg" -> "mp3"
            "video/webm", "audio/webm" -> "webm"
            "audio/mp4", "audio/x-m4a" -> "m4a"
            else -> "mp4"
        }
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "MediaSaver-" + UUID.randomUUID().toString().take(8) + "." + extension)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, "Download/MediaSaver")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException()
        try {
            contentResolver.openOutputStream(uri)!!.use { destination ->
                FileInputStream(file).use { it.copyTo(destination) }
            }
            contentResolver.openFileDescriptor(uri, "r").use { descriptor: ParcelFileDescriptor? ->
                require(descriptor != null && descriptor.statSize == file.length())
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            require(contentResolver.update(uri, values, null, null) == 1)
        } catch (error: Exception) {
            contentResolver.delete(uri, null, null)
            throw error
        }
    }

    override fun onDestroy() {
        workers.shutdownNow()
        super.onDestroy()
    }
}
