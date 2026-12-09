package com.javcabr.printerbridge.service

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The phone itself, for `phone_status` and `service.phone`: battery, thermal state, power saving, network, storage, memory, screen and the
 * app's uptime. Every value the system does not give is `null`: nothing is guessed or defaulted. Needs only the normal permissions
 * ACCESS_NETWORK_STATE and ACCESS_WIFI_STATE. Each group is read on its own, so one failing group leaves the others intact.
 */
object PhoneStatus {
    fun collect(ctx: Context, storageDir: File? = null): JSONObject {
        val o = JSONObject()
        o.put("battery", group { battery(ctx) })
        o.put("thermal", group { thermal(ctx) })
        o.put("power", group { power(ctx) })
        o.put("network", group { network(ctx) })
        o.put("storage", group { storage(storageDir ?: ctx.filesDir) })
        o.put("memory", group { memory(ctx) })
        o.put("screen", group { JSONObject().put("interactive", (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive) })
        o.put("app", group { JSONObject().put("uptime_s", (SystemClock.elapsedRealtime() - processStart()) / 1000)
            .put("package", ctx.packageName) })
        o.put("collected_at", System.currentTimeMillis())
        return o
    }

    private fun processStart(): Long = if (Build.VERSION.SDK_INT >= 24) Process.getStartElapsedRealtime() else SystemClock.elapsedRealtime()

    private fun group(f: () -> JSONObject): Any = try { f() } catch (e: Exception) { JSONObject.NULL }
    private fun n(v: Any?): Any = v ?: JSONObject.NULL

    private fun battery(ctx: Context): JSONObject {
        val i: Intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return JSONObject()
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)
        val temp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        val volt = i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)
        return JSONObject()
            .put("level_percent", if (level >= 0 && scale > 0) Math.round(level * 100f / scale) else JSONObject.NULL)
            .put("status", when (status) {
                BatteryManager.BATTERY_STATUS_CHARGING -> "charging"; BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
                BatteryManager.BATTERY_STATUS_FULL -> "full"; BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not_charging"; else -> null }.let(::n))
            .put("charging", if (status < 0) JSONObject.NULL else status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL)
            .put("plugged", if (plugged < 0) JSONObject.NULL else when {
                plugged == 0 -> "none"; plugged and BatteryManager.BATTERY_PLUGGED_AC != 0 -> "ac"; plugged and BatteryManager.BATTERY_PLUGGED_USB != 0 -> "usb"
                plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS != 0 -> "wireless"; else -> "other" })
            .put("temperature_c", if (temp == Int.MIN_VALUE) JSONObject.NULL else temp / 10.0)
            .put("voltage_mv", if (volt < 0) JSONObject.NULL else volt)
            .put("health", when (i.getIntExtra(BatteryManager.EXTRA_HEALTH, -1)) {
                BatteryManager.BATTERY_HEALTH_GOOD -> "good"; BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheat"; BatteryManager.BATTERY_HEALTH_DEAD -> "dead"
                BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "over_voltage"; BatteryManager.BATTERY_HEALTH_COLD -> "cold"
                BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "failure"; else -> null }.let(::n))
    }

    private fun thermal(ctx: Context): JSONObject {
        if (Build.VERSION.SDK_INT < 29) return JSONObject().put("status", JSONObject.NULL).put("note", "needs Android 10")
        val s = (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus
        return JSONObject().put("status", when (s) {
            PowerManager.THERMAL_STATUS_NONE -> "none"; PowerManager.THERMAL_STATUS_LIGHT -> "light"; PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
            PowerManager.THERMAL_STATUS_SEVERE -> "severe"; PowerManager.THERMAL_STATUS_CRITICAL -> "critical"; PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"; else -> null }.let(::n)).put("level", s)
    }

    private fun power(ctx: Context): JSONObject {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        return JSONObject().put("power_save_mode", pm.isPowerSaveMode).put("device_idle_mode", pm.isDeviceIdleMode)
            .put("ignoring_battery_optimizations", pm.isIgnoringBatteryOptimizations(ctx.packageName))
    }

    @Suppress("DEPRECATION")
    private fun network(ctx: Context): JSONObject {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val active = cm.activeNetwork
        val caps = active?.let { cm.getNetworkCapabilities(it) }
        val transports = JSONArray()
        if (caps != null) for ((t, name) in listOf(NetworkCapabilities.TRANSPORT_WIFI to "wifi", NetworkCapabilities.TRANSPORT_CELLULAR to "cellular",
            NetworkCapabilities.TRANSPORT_ETHERNET to "ethernet", NetworkCapabilities.TRANSPORT_VPN to "vpn", NetworkCapabilities.TRANSPORT_BLUETOOTH to "bluetooth"))
            if (caps.hasTransport(t)) transports.put(name)
        // a VPN (Tailscale) is usually not the default network's own transport on every Android version: look at all networks
        val vpn = cm.allNetworks.any { nw -> cm.getNetworkCapabilities(nw)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
        val wifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val rssi = if (wifi) (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.connectionInfo?.rssi?.takeIf { it > -127 && it < 0 } else null
        val signal = if (Build.VERSION.SDK_INT >= 29) caps?.signalStrength?.takeIf { it != Int.MIN_VALUE } else null
        return JSONObject().put("connected", caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
            .put("validated", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ?: JSONObject.NULL)
            .put("transports", transports).put("wifi", wifi).put("cellular", caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ?: JSONObject.NULL)
            .put("vpn_up", vpn).put("wifi_rssi_dbm", n(rssi)).put("signal_strength_dbm", n(signal))
            .put("metered", if (caps == null) JSONObject.NULL else cm.isActiveNetworkMetered)
    }

    private fun storage(dir: File): JSONObject {
        val f = StatFs(dir.path)
        return JSONObject().put("path_kind", "gcode folder").put("free_bytes", f.availableBytes).put("total_bytes", f.totalBytes)
    }

    private fun memory(ctx: Context): JSONObject {
        val mi = ActivityManager.MemoryInfo()
        (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mi)
        return JSONObject().put("available_bytes", mi.availMem).put("total_bytes", mi.totalMem).put("low_memory", mi.lowMemory).put("low_memory_threshold_bytes", mi.threshold)
    }
}
