package com.galiais.agent.acceptance

import android.app.Application
import android.app.Activity
import android.os.Build
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnitRunner
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

class DeviceAcceptanceRunner : AndroidJUnitRunner() {
    private val events = JSONArray()

    override fun sendStatus(resultCode: Int, results: Bundle?) {
        if (results != null && (results.containsKey("class") || results.containsKey("test"))) {
            events.put(JSONObject().put("method", "${results.getString("class")}.${results.getString("test")}")
                .put("code", resultCode).put("count", results.getInt("numtests", -1)))
        }
        super.sendStatus(resultCode, results)
    }

    private fun apkHash(path: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        File(path).inputStream().use { stream ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    // Tests drive the real adapters with protocol fixtures and must not boot a Linux runtime.
    override fun callApplicationOnCreate(app: Application) {
        if (InstrumentationRegistry.getArguments().getString("liveRuntime") == "true") super.callApplicationOnCreate(app)
    }

    override fun finish(resultCode: Int, results: Bundle) {
        val report = JSONObject().put("resultCode", resultCode)
            .put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("android", Build.VERSION.RELEASE).put("sdk", Build.VERSION.SDK_INT)
        for (key in results.keySet()) report.put(key, results.get(key)?.toString())
        // Only hash installed APKs for a requested evidence run, after all frame sampling.
        val args = InstrumentationRegistry.getArguments()
        args.getString("maintenanceRun")?.let { run ->
            report.put("maintenance", JSONObject().put("run", run)
                .put("ok", resultCode == Activity.RESULT_OK).put("events", events)
                .put("target", targetContext.packageName).put("runner", context.packageName)
                .put("liveRuntime", args.getString("liveRuntime") == "true")
                .put("appSha256", apkHash(targetContext.applicationInfo.sourceDir))
                .put("testSha256", apkHash(context.applicationInfo.sourceDir)))
        }
        DeviceEvidence.write("result.json", report.toString(2).toByteArray(), "application/json")
        super.finish(resultCode, results)
    }
}

object DeviceEvidence {
    fun write(name: String, bytes: ByteArray, mime: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val dir = File(instrumentation.targetContext.getExternalFilesDir(null), "device-acceptance").apply { mkdirs() }
        File(dir, name).writeBytes(bytes)
        val endpoint = InstrumentationRegistry.getArguments().getString("reportUrl").orEmpty()
        if (endpoint.isBlank()) return
        runCatching {
            val connection = URL("$endpoint/$name").openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "POST"
                connection.connectTimeout = 5000
                connection.readTimeout = 5000
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", mime)
                connection.outputStream.use { it.write(bytes) }
                check(connection.responseCode == 200)
            } finally { connection.disconnect() }
        }
    }
}
