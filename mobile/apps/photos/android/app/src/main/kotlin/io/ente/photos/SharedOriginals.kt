package io.ente.photos

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import android.app.NotificationChannel
import android.app.NotificationManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.Executors

/**
 * DutchPharaoh: remembers the original content URIs of media shared to Ente,
 * so the Dart side can upload the real MediaStore asset (with full metadata)
 * instead of the plugin's cache copy, and delete it from the gallery after a
 * successful backup.
 */
object SharedOriginals {
    private const val TAG = "SharedOriginals"
    const val CHANNEL = "io.ente.photos/shared_originals"

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var pending: List<Uri> = emptyList()

    fun capture(intent: Intent?) {
        intent ?: return
        val uris: List<Uri> = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(intent.streamUri())
            Intent.ACTION_SEND_MULTIPLE -> intent.streamUris()
            else -> return
        }
        pending = uris
        Log.i(TAG, "Captured ${uris.size} shared uris: $uris")
    }

    fun register(context: Context, messenger: BinaryMessenger) {
        val appContext = context.applicationContext
        MethodChannel(messenger, CHANNEL).setMethodCallHandler { call, result ->
            when (call.method) {
                "takePendingOriginals" -> {
                    val uris = pending
                    pending = emptyList()
                    executor.execute {
                        val resolved = uris.map { uri ->
                            try {
                                resolve(appContext, uri)
                            } catch (e: Exception) {
                                Log.w(TAG, "Failed to resolve $uri", e)
                                mapOf(
                                    "displayName" to null,
                                    "mediaId" to null,
                                    "uri" to uri.toString(),
                                    "error" to e.toString(),
                                )
                            }
                        }
                        mainHandler.post { result.success(resolved) }
                    }
                }

                "toast" -> {
                    val msg = call.argument<String>("message") ?: ""
                    Toast.makeText(appContext, msg, Toast.LENGTH_LONG).show()
                    notifyDiag(appContext, msg)
                    result.success(null)
                }

                else -> result.notImplemented()
            }
        }
    }

    private var diagId = 7300

    /** Diagnostics stay visible in the notification shade. */
    private fun notifyDiag(context: Context, msg: String) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        "dp_shared_originals_diag",
                        "Ente-opruimen diagnose",
                        NotificationManager.IMPORTANCE_DEFAULT,
                    ),
                )
            }
            val n = NotificationCompat.Builder(context, "dp_shared_originals_diag")
                .setSmallIcon(context.applicationInfo.icon)
                .setContentTitle("Ente-opruimen")
                .setContentText(msg)
                .setStyle(NotificationCompat.BigTextStyle().bigText(msg))
                .setWhen(System.currentTimeMillis())
                .setShowWhen(true)
                .build()
            nm.notify(diagId++, n)
        } catch (e: Exception) {
            Log.w(TAG, "diag notification failed", e)
        }
    }

    private fun resolve(context: Context, uri: Uri): Map<String, Any?> {
        val (displayName, size) = queryNameAndSize(context, uri)
        val candidates = LinkedHashSet<Long>()

        if (uri.authority == MediaStore.AUTHORITY) {
            uri.lastPathSegment?.toLongOrNull()?.let { candidates.add(it) }
        }
        if (DocumentsContract.isDocumentUri(context, uri) &&
            uri.authority == "com.android.providers.media.documents"
        ) {
            DocumentsContract.getDocumentId(uri).split(":").getOrNull(1)
                ?.toLongOrNull()?.let { candidates.add(it) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            DocumentsContract.isDocumentUri(context, uri)
        ) {
            try {
                MediaStore.getMediaUri(context, uri)?.let { mediaUri ->
                    mediaUri.lastPathSegment?.toLongOrNull()?.let { candidates.add(it) }
                }
            } catch (_: Exception) {
            }
        }
        // Wrapped provider URIs (e.g. Google Photos) often embed the media URI.
        MEDIA_URI_REGEX.findAll(Uri.decode(uri.toString())).lastOrNull()
            ?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { candidates.add(it) }

        var mediaId: Long? = candidates.firstOrNull { verify(context, it, displayName, size) }
        if (mediaId == null && displayName != null && size != null && size > 0) {
            mediaId = findByNameAndSize(context, displayName, size)
        }
        Log.i(TAG, "Resolved $uri -> $mediaId ($displayName, $size)")
        return mapOf(
            "displayName" to displayName,
            "mediaId" to mediaId?.toString(),
            "uri" to uri.toString(),
            "size" to size,
            "candidates" to candidates.joinToString(","),
        )
    }

    private fun queryNameAndSize(context: Context, uri: Uri): Pair<String?, Long?> {
        var name: String? = null
        var size: Long? = null
        try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val s = c.getColumnIndex(OpenableColumns.SIZE)
                    if (n >= 0 && !c.isNull(n)) name = c.getString(n)
                    if (s >= 0 && !c.isNull(s)) size = c.getLong(s)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "name/size query failed for $uri", e)
        }
        return Pair(name, size)
    }

    /** Only accept an id if the MediaStore row matches what was shared. */
    private fun verify(context: Context, id: Long, name: String?, size: Long?): Boolean {
        val filesUri = MediaStore.Files.getContentUri("external")
        context.contentResolver.query(
            ContentUris.withAppendedId(filesUri, id),
            arrayOf(
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.Files.FileColumns.MEDIA_TYPE,
            ),
            null,
            null,
            null,
        )?.use { c ->
            if (!c.moveToFirst()) return false
            val type = c.getInt(2)
            if (type != MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE &&
                type != MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
            ) {
                return false
            }
            val rowName = c.getString(0)
            val rowSize = if (c.isNull(1)) null else c.getLong(1)
            if (size != null && size > 0 && rowSize != null && rowSize > 0) {
                return rowSize == size
            }
            if (name != null && rowName != null) return name == rowName
            return size == null && name == null
        }
        return false
    }

    private fun findByNameAndSize(context: Context, name: String, size: Long): Long? {
        val filesUri = MediaStore.Files.getContentUri("external")
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND " +
            "${MediaStore.MediaColumns.SIZE}=? AND " +
            "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (?,?)"
        val args = arrayOf(
            name,
            size.toString(),
            MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString(),
            MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString(),
        )
        context.contentResolver.query(
            filesUri,
            arrayOf(MediaStore.MediaColumns._ID),
            selection,
            args,
            null,
        )?.use { c ->
            // Ambiguous matches are never deleted.
            if (c.count != 1 || !c.moveToFirst()) return null
            return c.getLong(0)
        }
        return null
    }

    private val MEDIA_URI_REGEX =
        Regex("content://media/external[^/]*/(?:images|video|file)/media/(\\d+)")

    @Suppress("DEPRECATION")
    private fun Intent.streamUri(): Uri? =
        if (Build.VERSION.SDK_INT >= 33) {
            getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
        }

    @Suppress("DEPRECATION")
    private fun Intent.streamUris(): List<Uri> =
        (
            if (Build.VERSION.SDK_INT >= 33) {
                getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
            }
            )?.toList() ?: emptyList()
}
