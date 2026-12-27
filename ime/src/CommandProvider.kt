package io.droidbox.ime

import android.Manifest
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class CommandProvider : ContentProvider() {
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        // call() does not automatically enforce the provider's read/write permissions.
        val uid = Binder.getCallingUid()
        val dump = context?.checkCallingPermission(Manifest.permission.DUMP)
        if (!authorized(uid, dump == PackageManager.PERMISSION_GRANTED)) throw SecurityException()

        val cmd = try {
            if (arg != null || (extras?.size() ?: 0) > 4) return result(Reply("invalid"))
            val fields = mutableMapOf<String, String>()
            extras?.keySet()?.forEach { key ->
                @Suppress("DEPRECATION")
                val value = extras.get(key) as? String ?: return result(Reply("invalid"))
                fields[key] = value
            }
            Command.parse(method, fields)
        } catch (_: RuntimeException) {
            null
        } ?: return result(Reply("invalid"))

        val deadline = SystemClock.elapsedRealtime() + 2500
        val task = FutureTask {
            DroidBoxIme.session?.run(cmd) { SystemClock.elapsedRealtime() >= deadline }
                ?: Reply("not_ready")
        }
        if (!main.post(task)) return result(Reply("unknown"))
        try {
            return result(task.get(2500, TimeUnit.MILLISECONDS))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: TimeoutException) {
            // A write already handed to another process cannot be recalled.
        } catch (_: ExecutionException) {
            // Never forward editor exceptions or their messages.
        } finally {
            task.cancel(false)
            main.removeCallbacks(task)
        }
        return result(Reply("unknown"))
    }

    private fun result(reply: Reply) = Bundle().apply {
        putString("code", reply.code)
        reply.focus?.let { putString("focus", it) }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
}
