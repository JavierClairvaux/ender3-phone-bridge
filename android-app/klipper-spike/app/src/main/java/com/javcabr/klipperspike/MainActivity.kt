package com.javcabr.klipperspike

import android.app.Activity
import android.os.Bundle
import android.util.Log
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.File
import kotlin.concurrent.thread

/** Runs the klippy feasibility checks (spike.py) on a worker thread and logs the result as SPIKE_RESULT. */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        copyAssets("", File(filesDir, "spike"))
        if (!Python.isStarted()) Python.start(AndroidPlatform(this))
        val checks = intent.getStringExtra("checks") ?: "all"
        thread(name = "klippy-spike") {
            val result = try {
                Python.getInstance().getModule("spike")
                    .callAttr("run", filesDir.path, applicationInfo.nativeLibraryDir, checks).toString()
            } catch (e: Throwable) { "{\"ok\": false, \"error\": \"${e.message}\"}" }
            File(filesDir, "spike_result.json").writeText(result)
            Log.i("KlipperSpike", "SPIKE_RESULT $result")
        }
    }

    /** Copies the staged klippy tree out of the APK: klippy wants real files, not a zip importer. */
    private fun copyAssets(path: String, dest: File) {
        val names = assets.list(path) ?: return
        if (names.isEmpty()) { // a file
            dest.parentFile?.mkdirs()
            assets.open(path).use { i -> dest.outputStream().use { o -> i.copyTo(o) } }
        } else {
            dest.mkdirs()
            for (n in names) copyAssets(if (path.isEmpty()) n else "$path/$n", File(dest, n))
        }
    }
}
