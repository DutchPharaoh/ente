package io.ente.photos.platform.flutter

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.Executors

/**
 * DutchPharaoh: removes media from the device without an Activity, so it also
 * works from Ente's background engine. Requires "All files access"
 * (MANAGE_EXTERNAL_STORAGE). Attached to every Flutter engine via the plugin.
 */
internal class DirectDeleteChannelAdapter : MethodChannel.MethodCallHandler {
    private var channel: MethodChannel? = null
    private var context: Context? = null
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun attach(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        channel = MethodChannel(binding.binaryMessenger, CHANNEL).also {
            it.setMethodCallHandler(this)
        }
    }

    fun detach() {
        channel?.setMethodCallHandler(null)
        channel = null
        context = null
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        val ctx = context ?: return result.error("detached", "No context", null)
        when (call.method) {
            "hasAllFilesAccess" -> result.success(hasAllFilesAccess())
            "openAllFilesAccessSettings" -> {
                openSettings(ctx)
                result.success(null)
            }

            "removeAssets" -> {
                val ids = call.argument<List<String>>("ids") ?: emptyList()
                val permanent = call.argument<Boolean>("permanent") ?: false
                if (!hasAllFilesAccess()) {
                    result.error("no_access", "All files access not granted", null)
                    return
                }
                executor.execute {
                    val out = try {
                        removeAssets(ctx, ids, permanent)
                    } catch (e: Exception) {
                        Log.w(TAG, "removeAssets failed", e)
                        mapOf("error" to e.toString())
                    }
                    mainHandler.post { result.success(out) }
                }
            }

            else -> result.notImplemented()
        }
    }

    private fun hasAllFilesAccess(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            Environment.isExternalStorageManager()

    private fun openSettings(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val appIntent = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:${ctx.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            ctx.startActivity(appIntent)
        } catch (_: Exception) {
            ctx.startActivity(
                Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    private fun removeAssets(
        ctx: Context,
        ids: List<String>,
        permanent: Boolean,
    ): Map<String, Any?> {
        val resolver = ctx.contentResolver
        val trashed = ArrayList<String>()
        val deleted = ArrayList<String>()
        val missing = ArrayList<String>()
        val failed = ArrayList<String>()
        val notes = ArrayList<String>()
        val filesUri = MediaStore.Files.getContentUri("external")
        for (id in ids) {
            val numeric = id.toLongOrNull()
            if (numeric == null) {
                missing.add(id)
                continue
            }
            val uri = ContentUris.withAppendedId(filesUri, numeric)
            val exists = resolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns._ID),
                null,
                null,
                null,
            )?.use { it.moveToFirst() } ?: false
            if (!exists) {
                missing.add(id)
                continue
            }
            if (!permanent && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_TRASHED, 1)
                    }
                    if (resolver.update(uri, values, null, null) > 0) {
                        trashed.add(id)
                        continue
                    }
                    notes.add("$id: prullenbak gaf 0 rijen")
                } catch (e: Exception) {
                    notes.add("$id: prullenbak mislukt (${e.javaClass.simpleName})")
                }
            }
            try {
                if (resolver.delete(uri, null, null) > 0) {
                    deleted.add(id)
                } else {
                    failed.add(id)
                }
            } catch (e: Exception) {
                failed.add(id)
                notes.add("$id: verwijderen mislukt (${e.javaClass.simpleName}: ${e.message})")
            }
        }
        return mapOf(
            "trashed" to trashed,
            "deleted" to deleted,
            "missing" to missing,
            "failed" to failed,
            "notes" to notes,
        )
    }

    companion object {
        private const val TAG = "DirectDelete"
        const val CHANNEL = "io.ente.photos.platform/dp_direct_delete"
    }
}
