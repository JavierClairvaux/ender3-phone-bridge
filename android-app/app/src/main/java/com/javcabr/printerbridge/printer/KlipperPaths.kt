package com.javcabr.printerbridge.printer

import android.content.Context
import com.javcabr.printerbridge.BuildConfig
import java.io.File

/**
 * Where klippy lives on the phone. klippy wants real files, so its sources (bundled as assets when the app is
 * built with `-PklipperDir`, see docs/KLIPPER.md) are copied to the app's files dir once per Klipper version.
 * `printer.cfg` is the user's: it is seeded from the bundled starting point only if it does not exist yet.
 */
class KlipperPaths(private val context: Context) {
    val root = File(context.filesDir, "klipper")
    val klippyDir = File(root, "klippy")
    val config = File(root, "printer.cfg")
    val simConfig = File(root, "sim-printer.cfg")
    /** Config for [com.javcabr.printerbridge.usb.SimKlipperUsbIo]: no pins, because the host MCU has no GPIO. */
    val simUsbConfig = File(root, "sim-usb-printer.cfg")
    val simDict = File(root, "sim.dict")
    val log = File(root, "klippy.log")
    val simOut = File(root, "sim.serial")

    /** True when this build has klippy bundled (`-PklipperDir`). */
    val builtIn: Boolean get() = BuildConfig.KLIPPER
    val hasSimDict: Boolean get() = builtIn && assetExists("klipper/sim.dict")

    /** Copy klippy out of the APK if the bundled version changed, seed the config. Returns the klippy version. */
    @Synchronized
    fun prepare(): String {
        check(builtIn) { NOT_BUILT_IN }
        root.mkdirs()
        val bundled = context.assets.open("klipper/VERSION").bufferedReader().use { it.readText().trim() }
        val stamp = File(root, ".version")
        if (!klippyDir.isDirectory || !stamp.isFile || stamp.readText().trim() != bundled) {
            klippyDir.deleteRecursively()
            copyAsset("klipper/klippy", klippyDir)
            if (assetExists("klipper/sim.dict")) copyAsset("klipper/sim.dict", simDict)
            stamp.writeText(bundled)
        }
        copyAsset("klipper/sim-printer.cfg", simConfig)                       // test files, always the bundled ones
        copyAsset("klipper/sim-usb-printer.cfg", simUsbConfig)
        if (!config.isFile) copyAsset("klipper/printer.cfg", config)          // never overwrites the user's config
        return bundled
    }

    private fun assetExists(path: String) = try { context.assets.open(path).close(); true } catch (_: Exception) {
        (context.assets.list(path)?.isNotEmpty()) == true
    }

    private fun copyAsset(path: String, dest: File) {
        val names = context.assets.list(path)
        if (names.isNullOrEmpty()) {
            dest.parentFile?.mkdirs()
            context.assets.open(path).use { i -> dest.outputStream().use { o -> i.copyTo(o) } }
        } else {
            dest.mkdirs()
            for (n in names) copyAsset("$path/$n", File(dest, n))
        }
    }

    companion object {
        const val NOT_BUILT_IN = "this build of the app does not include Klipper (build with -PklipperDir=<Klipper checkout>, see docs/KLIPPER.md)"
    }
}
