package io.droidbox.ime

import android.content.Context
import android.content.res.Configuration
import android.os.Looper
import android.os.UserHandle
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Invoked by app_process on the ADB shell, independent of IME installation. */
object AppCatalog {
    @JvmStatic
    fun main(args: Array<String>) {
        val user = args.single().toInt()
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
        val thread = Class.forName("android.app.ActivityThread")
        val instance = thread.getMethod("systemMain").invoke(null)
        val system = thread.getMethod("getSystemContext").invoke(instance) as Context
        val ctx = Context::class.java.getMethod("createContextAsUser", UserHandle::class.java,
            Int::class.javaPrimitiveType).invoke(system, UserHandle.getUserHandleForUid(user * 100000), 0) as Context
        val pm = ctx.packageManager
        val zh = ctx.createConfigurationContext(Configuration().apply { setLocale(Locale.SIMPLIFIED_CHINESE) })
        val apps = pm.getInstalledApplications(0)
        require(apps.size <= 2048)
        val rows = JSONArray()
        for (app in apps) {
            val labels = linkedSetOf(app.loadLabel(pm).toString())
            if (app.labelRes != 0) {
                val resources = zh.packageManager.getResourcesForApplication(app.packageName)
                labels.add(resources.getText(app.labelRes).toString())
            }
            require(labels.all { it.length <= 256 })
            rows.put(JSONObject().put("package", app.packageName).put("labels", JSONArray(labels)))
        }
        println(rows)
    }
}
