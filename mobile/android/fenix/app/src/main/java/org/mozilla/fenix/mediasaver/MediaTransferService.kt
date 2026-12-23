package org.mozilla.fenix.mediasaver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.graphics.drawable.Icon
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
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Direct, anonymous, clear media only. Outputs are published after media validation. */
class MediaTransferService : Service() {
    private val workers = Executors.newFixedThreadPool(2)
    private val pending = java.util.concurrent.atomic.AtomicInteger(0)
    private lateinit var notifications: NotificationManager
    private lateinit var ledger: SaveLedger
    private val canceled = ConcurrentHashMap<String, AtomicBoolean>()

    override fun onCreate() {
        super.onCreate()
        notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel("mediasaver", "MediaSaver downloads", NotificationManager.IMPORTANCE_LOW))
        ledger = SaveLedger(this)
        ledger.recover()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "org.mozilla.fenix.mediasaver.CANCEL") {
            intent.getStringExtra("job")?.let { canceled[it]?.set(true) }
            if (pending.get() == 0) stopSelf(startId)
            return START_NOT_STICKY
        }
        startForeground(7712, notice("Saving selected media"))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val urls = intent?.getStringArrayListExtra("urls").orEmpty().filter { it.startsWith("https://") }.take(30)
        val batch = intent?.getStringExtra("batch")?.takeIf { it.matches(Regex("[a-f0-9-]{36}")) }
        if (urls.isEmpty() || batch == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val ids = ledger.enqueue(batch, urls.size)
        val queued = urls.mapIndexedNotNull { index, url ->
            ids[index].takeIf { ledger.claim(it) }?.let { it to url }
        }
        pending.addAndGet(queued.size)
        for ((id, url) in queued) {
            val cancel = AtomicBoolean(false)
            canceled[id] = cancel
            workers.execute {
            val temporary = File(filesDir, "mediasaver-" + UUID.randomUUID() + ".part")
            try {
                val mime = transfer(url, temporary, cancel) { bytes, total ->
                    ledger.update(id, "TRANSFERRING", bytes)
                    notifications.notify(id.hashCode(), notice("Saving ${bytes / 1_048_576} MB", progress = bytes, total = total, job = id))
                }
                if (cancel.get()) throw IOException("Cancelled")
                ledger.update(id, "VERIFYING", temporary.length())
                verify(temporary, mime)
                if (cancel.get()) throw IOException("Cancelled")
                ledger.update(id, "PUBLISHING", temporary.length())
                val output = publish(temporary, mime, cancel)
                ledger.update(id, "COMPLETE", temporary.length(), output.toString())
                notifications.notify(id.hashCode(), notice("Saved to Downloads / MediaSaver", output, mime))
            } catch (_: Exception) {
                ledger.update(id, if (cancel.get()) "CANCELED" else "FAILED", temporary.length())
                notifications.notify(id.hashCode(), notice(if (cancel.get()) "Download cancelled" else "Download failed or format unsupported"))
            } finally {
                temporary.delete()
                canceled.remove(id)
                if (pending.decrementAndGet() == 0) stopSelf(startId)
            }
            }
        }
        if (pending.get() == 0) stopSelf(startId)
        return START_NOT_STICKY
    }

    private fun notice(text: String, uri: Uri? = null, mime: String? = null, progress: Long = 0, total: Long = -1, job: String? = null): Notification {
        val open = if (uri == null) Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS) else
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val action = PendingIntent.getActivity(this, uri?.hashCode() ?: 0, open,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val builder = Notification.Builder(this, "mediasaver")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("MediaSaver")
            .setContentText(text)
            .setContentIntent(action)
            .setProgress(if (total > 0) 100 else 0, if (total > 0) (progress * 100 / total).toInt() else 0, total <= 0)
            .setOnlyAlertOnce(true)
        if (job != null) {
            val cancel = Intent(this, MediaTransferService::class.java)
                .setAction("org.mozilla.fenix.mediasaver.CANCEL").putExtra("job", job)
            builder.addAction(Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                "Cancel",
                PendingIntent.getService(this, job.hashCode(), cancel,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
            ).build())
        }
        return builder.build()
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

    private fun transfer(raw: String, temporary: File, cancel: AtomicBoolean, onProgress: (Long, Long) -> Unit): String {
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
                    var reported = 0L
                    while (true) {
                        if (cancel.get()) throw IOException("Cancelled")
                        val n = source.read(buffer)
                        if (n < 0) break
                        bytes += n
                        require(bytes < 2_000_000_000L && temporary.parentFile!!.usableSpace > 16_777_216L)
                        target.write(buffer, 0, n)
                        if (bytes - reported >= 1_048_576) {
                            reported = bytes
                            onProgress(bytes, length)
                        }
                    }
                }
            }
            require(temporary.length() > 0 && (length < 0 || temporary.length() == length))
            return mime
        } finally {
            connection.disconnect()
        }
    }

    private fun verify(file: File, mime: String) {
        val reader = MediaExtractor()
        try {
            reader.setDataSource(file.absolutePath)
            val expected = if (mime.startsWith("audio/")) "audio/" else "video/"
            require((0 until reader.trackCount).any { i ->
                val type = reader.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
                if (!type.startsWith(expected)) false
                else {
                    reader.selectTrack(i)
                    reader.sampleSize > 0
                }
            })
        } finally {
            reader.release()
        }
    }

    private fun publish(file: File, mime: String, cancel: AtomicBoolean): Uri {
        if (cancel.get()) throw IOException("Cancelled")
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
                FileInputStream(file).use { source ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        if (cancel.get()) throw IOException("Cancelled")
                        val count = source.read(buffer)
                        if (count < 0) break
                        destination.write(buffer, 0, count)
                    }
                }
            }
            if (cancel.get()) throw IOException("Cancelled")
            contentResolver.openFileDescriptor(uri, "r").use { descriptor: ParcelFileDescriptor? ->
                require(descriptor != null && descriptor.statSize == file.length())
            }
            require(digest(FileInputStream(file)) == digest(contentResolver.openInputStream(uri) ?: throw IOException()))
            if (cancel.get()) throw IOException("Cancelled")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            require(contentResolver.update(uri, values, null, null) == 1)
            return uri
        } catch (error: Exception) {
            contentResolver.delete(uri, null, null)
            throw error
        }
    }

    private fun digest(source: java.io.InputStream): List<Byte> = source.use { input ->
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            hash.update(buffer, 0, count)
        }
        hash.digest().toList()
    }

    override fun onDestroy() {
        workers.shutdownNow()
        ledger.close()
        super.onDestroy()
    }
}
