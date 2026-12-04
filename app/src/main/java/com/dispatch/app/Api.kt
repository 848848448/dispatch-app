package com.dispatch.app

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

object Api {
    const val BASE = "https://dispatch-api.dispatch-avrumy500.workers.dev"
    fun prefs(ctx: Context) = ctx.getSharedPreferences("dispatch", Context.MODE_PRIVATE)
    fun token(ctx: Context) = prefs(ctx).getString("token", "") ?: ""
    fun role(ctx: Context) = prefs(ctx).getString("role", "") ?: ""
    fun save(ctx: Context, token: String, role: String, label: String) {
        prefs(ctx).edit().putString("token", token).putString("role", role).putString("label", label).apply()
    }
    fun clear(ctx: Context) = prefs(ctx).edit().clear().apply()

    fun call(ctx: Context, method: String, path: String, body: JSONObject? = null, cb: (Int, JSONObject) -> Unit) {
        thread {
            var code = 0; var out = JSONObject()
            try {
                val c = URL(BASE + path).openConnection() as HttpURLConnection
                c.requestMethod = method; c.connectTimeout = 15000; c.readTimeout = 15000
                c.setRequestProperty("Content-Type", "application/json")
                val t = token(ctx); if (t.isNotEmpty()) c.setRequestProperty("Authorization", "Bearer $t")
                if (body != null) { c.doOutput = true; c.outputStream.write(body.toString().toByteArray()) }
                code = c.responseCode
                val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
                if (text.isNotEmpty()) out = JSONObject(text)
            } catch (e: Exception) { out = JSONObject().put("error", e.message ?: "network") }
            cb(code, out)
        }
    }
}
