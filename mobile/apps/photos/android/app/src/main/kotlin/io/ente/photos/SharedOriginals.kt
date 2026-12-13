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
        val debug = StringBuilder()
        debug.append("uri=").append(uri).append("; perm=").append(permissionState(context))
        val (displayName, size) = queryNameAndSize(context, uri)
        debug.append("; naam=").append(displayName).append("; grootte=").append(size)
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
        // Some gallery FileProviders expose the real file path.
        queryDataPath(context, uri)?.let { path ->
            debug.append("; pad=").append(path)
            findByPath(context, path)?.let { candidates.add(it) }
        }
        debug.append("; kandidaten=").append(candidates)

        var mediaId: Long? = candidates.firstOrNull { verify(context, it, displayName, size) }
        if (mediaId == null && displayName != null) {
            val matches = findByName(context, displayName)
            debug.append("; opNaam=").append(matches.map { it.first })
            mediaId = when {
                matches.size == 1 -> matches[0].first
                size != null && size > 0 ->
                    matches.filter { it.second == size }.singleOrNull()?.first
                else -> null
            }
        }
        debug.append("; gekozen=").append(mediaId)
        Log.i(TAG, debug.toString())
        return mapOf(
            "displayName" to displayName,
            "mediaId" to mediaId?.toString(),
            "debug" to debug.toString(),
        )
    }

    private fun permissionState(context: Context): String {
        fun granted(p: String) =
            context.checkSelfPermission(p) == android.content.pm.PackageManager.PERMISSION_GRANTED
        return if (Build.VERSION.SDK_INT >= 33) {
            val images = granted("android.permission.READ_MEDIA_IMAGES")
            val partial = Build.VERSION.SDK_INT >= 34 &&
                granted("android.permission.READ_MEDIA_VISUAL_USER_SELECTED")
            when {
                images -> "volledig"
                partial -> "BEPERKT"
                else -> "GEEN"
            }
        } else {
            if (granted("android.permission.READ_EXTERNAL_STORAGE")) "volledig" else "GEEN"
        }
    }

    @Suppress("DEPRECATION")
    private fun queryDataPath(context: Context, uri: Uri): String? = try {
        context.contentResolver.query(
            uri,
            arrayOf(MediaStore.MediaColumns.DATA),
            null,
            null,
            null,
        )?.use { c ->
            if (c.moveToFirst() && c.columnCount > 0 && !c.isNull(0)) c.getString(0) else null
        }
    } catch (_: Exception) {
        null
    }

    @Suppress("DEPRECATION")
    private fun findByPath(context: Context, path: String): Long? = try {
        context.contentResolver.query(
            MediaStore.Files.getContentUri("external"),
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DATA}=?",
            arrayOf(path),
            null,
        )?.use { c -> if (c.count == 1 && c.moveToFirst()) c.getLong(0) else null }
    } catch (_: Exception) {
        null
    }

    /** Image/video rows with this exact display name: (id, size). */
    private fun findByName(context: Context, name: String): List<Pair<Long, Long?>> {
        val out = ArrayList<Pair<Long, Long?>>()
        try {
            context.contentResolver.query(
                MediaStore.Files.getContentUri("external"),
                arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.SIZE),
                "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND " +
                    "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (?,?)",
                arrayOf(
                    name,
                    MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString(),
                    MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString(),
                ),
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    out.add(Pair(c.getLong(0), if (c.isNull(1)) null else c.getLong(1)))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "name query failed", e)
        }
        return out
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
            if (size != null && size > 0 && rowSize != null && rowSize == size) return true
            if (name != null && rowName != null && name == rowName) return true
            return size == null && name == null
        }
        return false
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
