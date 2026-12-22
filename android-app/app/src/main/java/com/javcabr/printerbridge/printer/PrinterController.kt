package com.javcabr.printerbridge.printer

import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * PAUSING  = pause requested: no further job lines are sent; first the in-flight
 *            command (e.g. a firmware M190/M109 heat wait the host cannot interrupt)
 *            completes, then the park sequence runs (pause.stage "waiting_in_flight"
 *            -> "parking"); PAUSED once the park move has finished (M400).
 * RESUMING = resume requested: reheat waits (M109/M190, in flight) and the restore
 *            sequence run; PRINTING only when streaming of the next job line resumes.
 */
enum class JobState { QUEUED, PRINTING, PAUSING, PAUSED, RESUMING, DONE, CANCELLED, ERROR;
    val wire get() = name.lowercase()
    val active get() = this == QUEUED || this == PRINTING || this == PAUSING || this == PAUSED || this == RESUMING
}

/** Pause/park behaviour (see docs/DESIGN.md "Pause design"). */
data class PauseSettings(
    val parkEnabled: Boolean = true,
    val parkX: Double = 10.0,          // Marlin NOZZLE_PARK_POINT default: X_MIN+10
    val parkY: Double = 210.0,         //   Y_MAX-10 (Ender 3: bed pulled toward the user)
    val zRaiseMm: Double = 10.0,
    val retractMm: Double = 5.0,
    val extraPurgeMm: Double = 1.5,
    val nozzleStandbyS: Int = 300,     // <= 0: never cool the nozzle while paused
    val zMaxMm: Double = 250.0,        // Ender 3
    val bedMaxX: Double = 220.0,
    val bedMaxY: Double = 220.0,
)

class PrinterHaltedException(msg: String) : IOException(msg)
open class BusyException(msg: String) : IllegalStateException(msg)

data class ControllerSettings(
    val idleTempPoll: Boolean = true,
    val idlePollMs: Long = 2000,
    val printTempPollMs: Long = 3000,
    /** Marlin does not report its heater limits: the ceilings the heat tools enforce, set per hotend (Klipper uses printer.cfg max_temp instead). */
    val nozzleMaxC: Double = 240.0,    // stock PTFE-lined hotend; an all-metal hotend needs a higher value
    val bedMaxC: Double = 120.0,
    val idleShutdownS: Int = 300,      // M85 at print start: firmware heater cutoff if the host goes away
    val silenceMs: Long = 30_000,      // no bytes for this long while waiting for ok -> poke with M105
    val maxPokes: Int = 3,
    val notifyOnCancel: Boolean = false,
    val pause: PauseSettings = PauseSettings(),
)

interface ControllerEvents {
    /** Job reached DONE, CANCELLED or ERROR. */
    fun onJobFinished(job: JSONObject)
    /** Fatal printer error or lost connection while no job was running. */
    fun onPrinterError(message: String)
    /** An informational notice that is not an error (a planned Klipper restart finished or did not come back). [kind] names it for the notification log. */
    fun onNotice(kind: String, message: String) {}
    /**
     * The link to the printer was lost (USB unplugged, board powered off, klippy's own "Disconnect"), as opposed to a fault the printer reports itself.
     * The default is the old behaviour: a "Printer error" notice. The service overrides it with the context-aware rule (silent when idle).
     */
    fun onLinkLost(loss: LinkLoss) = onPrinterError(loss.message)
    /** The link came back (a connect succeeded). */
    fun onLinkRestored() {}
    fun onStateChanged() {}
}

/** What was going on when the link dropped, captured before anything is cleaned up. */
class LinkLoss(val message: String, val at: Long, val kind: String, val active: List<String>,
               val hotend: Double?, val hotendTarget: Double?, val bed: Double?, val bedTarget: Double?,
               val lastDataAgoS: Long?, val cutoff: JSONObject)

/**
 * Owns the active [PrinterConnection] and all print-job state. Every
 * connection access happens on ONE worker thread ("printer-io"): API calls
 * post tasks to it and wait for the result, and between tasks it streams the
 * active job one line at a time (send, wait for "ok"), with Marlin line
 * numbers + checksums and Resend handling, polling M105 in between.
 */
class PrinterController(
    private val historyFile: File,
    private val gcodeDir: File,
    private val events: ControllerEvents,
    @Volatile var settings: ControllerSettings = ControllerSettings(),
) {
    private class Task(val name: String, val body: () -> Any?) { val result = CompletableFuture<Any?>() }

    private val tasks = LinkedBlockingQueue<Task>()
    @Volatile private var conn: PrinterConnection? = null
    @Volatile var connState = "disconnected"; private set
    @Volatile var connError: String? = null; private set
    @Volatile var firmware: String? = null; private set
    @Volatile var machineType: String? = null; private set
    /** Identity parsed from the M115 reply on connect (see [BoardInfo]); null until connected. */
    @Volatile var board: BoardInfo? = null; private set
    /** What the board can do (M115 + M211 + M503 + quirks), built at connect; null until then. See [CapabilityProfile]. */
    @Volatile var profile: CapabilityProfile? = null; private set
    /** Known boards and firmware builds; the service loads it from the `quirks.json` asset. */
    @Volatile var quirks: QuirkRegistry = QuirkRegistry.EMPTY
    @Volatile var halted = false; private set
    /** Long operations (async G-code, heat holds, waits, timers): one exclusive at a time, shown in get_status as `operation`. */
    val operations = OperationRegistry { events.onStateChanged() }
    /** Every line the printer sends is also given to this (the output of a long command, for get_operation). */
    @Volatile private var lineTap: ((String) -> Unit)? = null
    /** elapsedRealtime of the last command other than M105 we wrote: Marlin's M85 inactivity timer counts from it. */
    @Volatile private var lastCmdAt = 0L
    /** Seconds the M85 timer was armed with, while it is. */
    @Volatile private var idleKillSeconds = 0
    /** Smoothed round trip of the idle/print M105 poll in ms (null until measured): the phone alert for slow responses reads it. */
    @Volatile var pollRttMs: Double? = null; private set

    // temperatures / position
    @Volatile var hotend: Double? = null; @Volatile var hotendTarget: Double? = null
    @Volatile var bed: Double? = null; @Volatile var bedTarget: Double? = null
    @Volatile var tempsAt = 0L
    @Volatile var pos: DoubleArray? = null; @Volatile var posAt = 0L
    /** Counts parsed position reports, so a caller can tell whether its M114 was answered (the old CH340 board sometimes answers only "ok"). */
    @Volatile var posUpdates = 0L; private set
    /** Marlin or Klipper side of the read-only machine state (settings, endstops, fans, leveling); null until a profile exists. */
    @Volatile var machine: MachineBackend? = null; private set
    private val tempHistory = ArrayDeque<DoubleArray>()   // [t_ms, h, ht, b, bt]

    // job
    private inner class Job(val file: String, val lines: List<String>) {
        val id: String = UUID.randomUUID().toString().substring(0, 8)
        @Volatile var state = JobState.QUEUED
        var queuedAt = System.currentTimeMillis()
        var startedAt = 0L; var endedAt = 0L
        var startMono = 0L; var pausedMs = 0L; var pausedSince = 0L
        @Volatile var done = 0
        var slicerRemainingMin: Int? = null
        var resends = 0
        var error: String? = null
        @Volatile var cancelRequested = false
        @Volatile var inFlight: String? = null      // command written, "ok" not yet received
        @Volatile var inFlightSince = 0L
        @Volatile var pause: PauseInfo? = null       // current (or last) pause
        @Volatile var pauseRequested = false         // pause asked for while RESUMING
        @Volatile var resumeRequested = false        // resume asked for while the park is running
        @Volatile var pauses = 0
        val backend = conn?.kind
        /** Batch 5: how far `safe_stop` asked the cancel to lift the head (0 = no lift), what the cancel did, and a retried first write. */
        @Volatile var cancelLiftMm = 0.0
        @Volatile var cancelInfo: JSONObject? = null
        @Volatile var firstWriteRetry: String? = null
    }

    /** What a pause did and saved, for the restore and for /api/status. */
    private class PauseInfo {
        @Volatile var stage = "waiting_in_flight"
        val requestedAt = System.currentTimeMillis()
        var parked = false
        var parkSkipped: String? = null
        var retractedMm = 0.0
        @Volatile var nozzleCooled = false
        var standbyAt = 0L                           // elapsedRealtime deadline for the nozzle standby cooldown
        var x: Double? = null; var y: Double? = null; var z: Double? = null; var e: Double? = null
        var hotendTarget = 0.0; var bedTarget = 0.0
        var fan = 0; var feedrate: Double? = null
        var relativeXyz = false; var relativeE = false
        var reheated = false
        fun json(): JSONObject {
            fun n(v: Any?) = v ?: JSONObject.NULL
            return JSONObject().put("stage", stage).put("requested_at", requestedAt).put("parked", parked)
                .put("park_skipped", n(parkSkipped)).put("retracted_mm", retractedMm).put("nozzle_cooled", nozzleCooled)
                .put("nozzle_standby_in_s", if (standbyAt > 0 && !nozzleCooled) maxOf(0L, (standbyAt - SystemClock.elapsedRealtime()) / 1000) else JSONObject.NULL)
                .put("reheated", reheated)
                .put("saved", JSONObject().put("x", n(x)).put("y", n(y)).put("z", n(z)).put("e", n(e))
                    .put("hotend_target", hotendTarget).put("bed_target", bedTarget).put("fan", fan)
                    .put("feedrate", n(feedrate)).put("relative_xyz", relativeXyz).put("relative_e", relativeE))
        }
    }
    private class Abort : RuntimeException()
    @Volatile private var job: Job? = null
    private val history = mutableListOf<JSONObject>()

    // protocol
    private var lineNo = 0L
    private val sent = HashMap<Long, String>()
    private var lastPoll = 0L
    private var pollCount = 0L
    @Volatile var linesSentTotal = 0L; private set
    /** True after we sent M85 S<n> (n>0): Marlin 1.1.6 kill()s after n s without a (non-M105) command. */
    @Volatile var idleKillArmed = false; private set

    // Modal state tracked from every command we send (job lines included), needed to restore after a pause.
    @Volatile var relativeXyz = false; private set      // G91 (Marlin 1.1: also makes E relative)
    @Volatile var relativeE = false; private set        // M83
    @Volatile var feedrate: Double? = null; private set // last F on G0/G1
    @Volatile var fanSpeed = 0; private set             // M106 S / M107
    /** A full G28 completed on this connection, so M114 is a real machine position. */
    @Volatile var homed = false; private set
    @Volatile var lastLineRx: String? = null; private set
    private val log = ArrayDeque<String>()

    init {
        loadHistory()
        Thread(::workerLoop, "printer-io").apply { isDaemon = true; start() }
    }

    // ------------------------------------------------------------------ public API

    fun connection(): PrinterConnection? = conn

    /** Current job state without building JSON (safe to call from connection callbacks). */
    val currentJobState: String? get() = job?.state?.wire
    /** True while a job is queued, printing, pausing, paused or resuming: the machine belongs to the job. */
    val jobActive: Boolean get() = job?.state?.active == true

    /** Replace the connection (closing the old one, never resetting anything) and open [c]. */
    fun connect(c: PrinterConnection): JSONObject {
        refuseIfOperation(false, "connect")
        return connectTask(c)
    }

    private fun connectTask(c: PrinterConnection): JSONObject = call("connect", 60_000) {
        if (job?.state?.active == true) throw BusyException("a job is active (${job?.state?.wire}); cancel it first")
        closeConn()
        connState = "connecting"; connError = null; halted = false; homed = false
        firmware = null; machineType = null; board = null; profile = null; machine = null   // a different board may be behind this connection
        pos = null    // a (re)connect to Klipper starts a fresh klippy: nothing is homed and M114 means nothing until it is (a Marlin board keeps its state, M114 re-reads it)
        conn = c
        try {
            c.open()
            connState = "connected"
            say("connected (${c.kind})")
            // Firmware identity (M115, read-only), then M211 and M503 for the capability profile (also read-only).
            // A native-USB board can lose bytes out of a long burst (the SKR's CDC transmit buffer
            // overflows; on 2026-10-16 about half of the M115 replies came back with missing ranges),
            // so ask up to M115_ATTEMPTS times, keep the most complete answer and stop as soon as two
            // consecutive answers agree on the number of capability lines.
            var reply = emptyList<String>()
            var best: BoardInfo? = null
            var prevCaps = -1
            for (attempt in 1..M115_ATTEMPTS) {
                val r = sendAndWait("M115", numbered = false, poke = false, maxWaitMs = 10_000)
                val b = BoardInfo.parse(r)
                if (b != null && b.complete && (best == null || b.capabilities.size > best.capabilities.size)) { best = b; reply = r }
                else if (best == null) reply = r
                val caps = if (b?.complete == true) b.capabilities.size else -1
                if (caps >= 0 && caps == prevCaps) break
                prevCaps = caps
            }
            reply.firstOrNull { it.contains("FIRMWARE_NAME:") }?.let { l ->
                firmware = l.substringAfter("FIRMWARE_NAME:").substringBefore(" SOURCE_CODE_URL").substringBefore(" FIRMWARE_VERSION:").trim()
                machineType = Regex("MACHINE_TYPE:(.*?) EXTRUDER_COUNT").find(l)?.groupValues?.get(1)
            }
            board = BoardInfo.parse(reply)
            Log.i(TAG, "M115 reply (${reply.size} lines): ${reply.joinToString(" | ")}")
            say("firmware=$firmware machine=$machineType family=${board?.family} emergency_parser=${board?.emergencyParser}")
            profile = board?.let { buildProfile(it) }
            machine = MachineBackend.forProfile(this)
            lastPoll = 0
            // A job that lost its link earlier may have left the board's M85 timer running
            // (reconnecting doesn't reset the board). Only sends anything if we armed it.
            disarmIdleKill("reconnect")
            plannedRestartDone()
            events.onLinkRestored()
        } catch (e: Exception) {
            connState = "error"; connError = e.message
            try { c.close() } catch (_: Throwable) {}
            conn = null
            throw e
        }
        connectionJson()
    } as JSONObject

    /** Read-only `M211` and `M503` right after M115; a failure only leaves those fields empty (noted in the profile). */
    private fun buildProfile(b: BoardInfo): CapabilityProfile {
        val notes = ArrayList<String>()
        fun ask(cmd: String): List<String> = try {
            val r = sendAndWait(cmd, numbered = false, poke = false, maxWaitMs = 10_000)
            if (r.any { it.contains("Unknown command") }) { notes.add("$cmd: unknown command"); emptyList() } else r
        } catch (e: PrinterHaltedException) { throw e
        } catch (e: SafetyLockException) { notes.add("$cmd refused by the safety lock"); emptyList()
        } catch (e: Exception) { if (conn?.isOpen != true) throw e; notes.add("$cmd failed: ${e.message}"); emptyList() }
        val m211 = if (b.kind == "marlin") ask("M211") else emptyList()
        val m503 = if (b.kind == "marlin") ask("M503") else emptyList()
        val q = quirks.find(b.firmwareName)
        if (q == null) notes.add("firmware build not in the quirks registry")
        say("profile: board=${q?.key ?: "unknown"} limits=${CapabilityProfile.parseLimits(m211)} notes=$notes")
        // Klipper: M211/M503/M115 capability lines do not exist; klippy itself is asked (no G-code involved).
        val kp = if (b.kind == "klipper") conn?.klipperProfile() else null
        if (b.kind == "klipper" && kp == null) notes.add("this Klipper backend did not report klippy's state (no profile details)")
        return CapabilityProfile(b, q, m211, m503, notes, kp)
    }

    /**
     * Klipper only: ask klippy again (its state changes after connect: ready, shutdown ...). Does no G-code, so it is safe
     * from any thread and while a job runs. Returns the profile (null when not connected). A klippy that does not answer
     * is recorded as state `unknown`, and a halted controller as `shutdown`.
     */
    fun refreshKlipperProfile(): CapabilityProfile? {
        val p = profile ?: return null
        if (!p.isKlipper) return p
        val c = conn
        if (c != null && c.isOpen) c.klipperProfile()?.let { p.updateKlipper(it) }
        if (halted && p.klipperState == "ready") p.updateKlipper(JSONObject(p.klipper.toString()).put("state", "shutdown")
            .put("state_message", "the controller saw a Klipper fault (// Klipper state: Shutdown/Disconnect); FIRMWARE_RESTART, then reconnect"))
        return p
    }

    fun disconnect(): JSONObject {
        refuseIfOperation(false, "disconnect")
        return disconnectTask()
    }

    private fun disconnectTask(): JSONObject = call("disconnect", 10_000) {
        if (job?.state?.active == true) throw BusyException("a job is active (${job?.state?.wire}); cancel it first")
        disarmIdleKill("disconnect")
        closeConn(); connState = "disconnected"; connectionJson()
    } as JSONObject

    /** Called from the USB_DEVICE_DETACHED receiver: the link is gone, whatever it was doing. */
    fun onDeviceDetached(why: String) {
        tasks.put(Task("detached") { connectionLost(IOException(why)) })
    }

    fun startPrint(fileName: String): JSONObject {
        refuseIfOperation(false, "start_print")
        return startPrintTask(fileName)
    }

    private fun startPrintTask(fileName: String): JSONObject = call("start_print", 10_000) {
        val c = conn
        if (c == null || !c.isOpen) throw IllegalStateException("printer not connected")
        if (halted) throw IllegalStateException("printer is halted (reset/power-cycle it first)")
        if (job?.state?.active == true) throw BusyException("a job is already ${job?.state?.wire}: ${job?.file}")
        val f = safeFile(fileName)
        if (!f.isFile) throw IllegalArgumentException("no such file: $fileName")
        val lines = f.bufferedReader().useLines { seq -> seq.map { it.substringBefore(';').trim() }.filter { it.isNotEmpty() }.toList() }
        if (lines.isEmpty()) throw IllegalArgumentException("file has no G-code commands: $fileName")
        val j = Job(fileName, lines)
        job = j
        say("job ${j.id} queued: $fileName (${lines.size} commands)")
        jobJson(j)
    } as JSONObject

    /**
     * Pause/resume/cancel do NOT go through the worker queue: the worker may be blocked
     * for minutes inside a firmware heat wait (M190/M109) that the host can't interrupt
     * (no EMERGENCY_PARSER on this Marlin). They flip job flags under the job's lock and
     * return at once with the truthful state: "paused" if no command is in flight (the
     * worker is between lines), else "pausing" plus "in_flight" = the command it waits on.
     */
    fun pause(): JSONObject {
        val j = job ?: throw IllegalStateException("no job")
        synchronized(j) {
            when (j.state) {
                JobState.PAUSED, JobState.PAUSING -> return jobJson(j)
                JobState.PRINTING -> {
                    j.state = JobState.PAUSING; j.pause = PauseInfo(); j.pauses++
                    say("job ${j.id} pause requested at ${j.done}/${j.lines.size}" + (j.inFlight?.let { " (waiting for in-flight '$it')" } ?: ""))
                }
                JobState.RESUMING -> { j.pauseRequested = true; say("job ${j.id} pause requested while resuming (takes effect after the in-flight command)") }
                else -> throw IllegalStateException("job is ${j.state.wire}, not printing")
            }
        }
        // Give a short in-flight line + the park a moment so the reply can already say "paused".
        settle(j) { it == JobState.PAUSING }
        events.onStateChanged()
        return jobJson(j)
    }

    fun resume(): JSONObject {
        val j = job ?: throw IllegalStateException("no job")
        synchronized(j) {
            when (j.state) {
                JobState.PAUSING ->
                    if (j.pause?.stage == "waiting_in_flight") {
                        j.state = JobState.PRINTING; j.pause = null; say("job ${j.id} pause withdrawn before it took effect")
                    } else { j.resumeRequested = true; say("job ${j.id} resume requested while parking (runs after the park completes)") }
                JobState.PAUSED -> { j.state = JobState.RESUMING; j.pause?.stage = "resuming"; say("job ${j.id} resume requested") }
                JobState.RESUMING -> if (j.pauseRequested) { j.pauseRequested = false; say("job ${j.id} pending pause withdrawn") }
                else -> throw IllegalStateException("job is ${j.state.wire}, not paused")
            }
        }
        settle(j) { it == JobState.RESUMING || it == JobState.PAUSING }
        events.onStateChanged()
        return jobJson(j)
    }

    private fun settle(j: Job, transient: (JobState) -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 1500
        while (transient(j.state) && SystemClock.elapsedRealtime() < end) Thread.sleep(20)
    }

    /**
     * Returns immediately with "cancel_requested": true. The worker then (after any
     * in-flight command, e.g. a heat wait, completes) disarms M85 and sends heaters off,
     * fan off, steppers off, and the job becomes "cancelled".
     */
    fun cancel(liftMm: Double = 0.0): JSONObject {
        val j = job ?: throw IllegalStateException("no job")
        if (!j.state.active) throw IllegalStateException("job is already ${j.state.wire}")
        if (liftMm > 0) j.cancelLiftMm = liftMm
        j.cancelRequested = true
        say("job ${j.id} cancel requested" + (j.inFlight?.let { " (takes effect after in-flight '$it' completes)" } ?: ""))
        events.onStateChanged()
        // Batch 5: wait a moment for the worker to run the stop sequence, so the answer says "cancelled" instead of a stale "printing";
        // not while the worker sits in a firmware wait (it cannot be interrupted, so waiting would only hold the call)
        val end = SystemClock.elapsedRealtime() + 2500
        while (j.state.active && SystemClock.elapsedRealtime() < end && !isFirmwareWait(j.inFlight)) Thread.sleep(20)
        val o = jobJson(j)
        val wait = j.inFlight?.takeIf { j.state.active && isFirmwareWait(it) }
        if (j.state.active) o.put("job_state", j.state.wire).put("state", "cancelling")
        o.put("firmware_wait", if (wait == null) JSONObject.NULL else JSONObject().put("command", wait).put("since_s", (SystemClock.elapsedRealtime() - j.inFlightSince) / 1000)
            .put("interruptible", false)
            .put("note", "the printer is inside a firmware wait ('$wait'): ${if (profile?.isKlipper == true) "klippy" else "Marlin"} answers only when it ends, so the stop sequence (heaters off, fan off, motors off) runs after that. " +
                "Nothing the app sends can end it sooner except an emergency stop (send_gcode M112, confirm on Klipper; the board then needs a reset)"))
        o.put("motion_stop", if (profile?.isKlipper == true) "klippy has no planner flush short of M112: the moves it already queued (about a second) finish, then nothing more is sent"
            else "M410 (quickstop) is sent first: it empties the planner, so the head stops at once instead of finishing the buffered moves")
        return o
    }

    /** A command the firmware sits in until a condition is met (heat waits, the queue drain, homing, probing): the host cannot interrupt it. */
    private fun isFirmwareWait(cmd: String?): Boolean = cmd != null && RealPrinterConnection.commandWord(cmd).let { it in setOf("M109", "M190", "M400", "M116", "G4", "G28", "G29", "TEMPERATURE_WAIT") }

    /** Batch 5 (`job_health`): the last [n] lines the current (or last) job sent, with their line numbers in the job. */
    fun jobRecentLines(n: Int): JSONArray {
        val j = job ?: return JSONArray()
        val to = minOf(j.done, j.lines.size); val from = maxOf(0, to - n)
        return JSONArray((from until to).map { JSONObject().put("n", it + 1).put("line", j.lines[it]) })
    }

    /** G28, then M114. Refused while a job is active. */
    fun home(): JSONObject {
        refuseIfJobActive()   // fast 409 even while the worker is busy inside a heat wait / park
        refuseIfOperation(false, "home (G28)")
        return homeTask()
    }

    private fun homeTask(): JSONObject = call("home", 120_000) {
        requireIdleConnected()
        val r = sendAndWait("G28", numbered = false)
        sendAndWait("M114", numbered = false)
        JSONObject().put("ok", true).put("reply", JSONArray(r)).put("position", posJson())
    } as JSONObject

    /** Fresh M105 if connected (else last known values). */
    fun checkTemps(): JSONObject {
        val c = conn
        if (c != null && c.isOpen && !halted && !operations.linkBlocked()) {
            try { call("check_temps", 10_000) { sendAndWait("M105", numbered = false) } } catch (e: Exception) { Log.w(TAG, "check_temps: $e") }
        }
        return tempsJson()
    }

    /** Send one ad-hoc command and return the reply lines. While a job is active, only M105/M114/M115/M119/M503. */
    fun sendGcode(cmd: String, timeoutMs: Long = 120_000): JSONObject {
        if (!readOnlyForBoard(cmd)) refuseIfJobActive(gcode = true)
        refuseIfOperation(readOnlyForBoard(cmd), cmd.trim().take(40))
        noteHeaterCommand(cmd)
        return gcodeTask(cmd, timeoutMs)
    }

    /**
     * Counts every heater-target command that goes through [sendGcode] (the app's own tools, REST, the dashboard, a hold's re-sends). A heat hold reads these
     * to tell a target someone set on purpose (it stops holding that heater) from one that just vanished (klippy's idle timeout, a firmware reset: it re-sends).
     */
    @Volatile var hotendCmdSeq = 0L
    @Volatile var bedCmdSeq = 0L
    @Volatile var lastHeaterCmd: String? = null
    private fun noteHeaterCommand(cmd: String) {
        val w = cmd.trim().uppercase()
        val word = w.substringBefore(' ')
        val klipperHeater = word == "SET_HEATER_TEMPERATURE"
        val hot = word == "M104" || word == "M109" || word == "TURN_OFF_HEATERS" || (klipperHeater && w.contains("HEATER=EXTRUDER"))
        val bed = word == "M140" || word == "M190" || word == "TURN_OFF_HEATERS" || (klipperHeater && w.contains("HEATER=HEATER_BED"))
        if (!hot && !bed) return
        lastHeaterCmd = cmd.trim().take(60)
        if (hot) hotendCmdSeq++
        if (bed) bedCmdSeq++
    }

    /** G-code with the wait limit of an operation (a long command: it is not given up on after 120 s). */
    fun sendGcodeLong(cmd: String): JSONObject = sendGcode(cmd, LONG_COMMAND_MS)

    private fun gcodeTask(cmd: String, timeoutMs: Long): JSONObject = call("gcode", timeoutMs) {
        val c = conn ?: throw IllegalStateException("printer not connected")
        if (!c.isOpen) throw IllegalStateException("printer not connected")
        val j = job
        // Any active job state (queued/printing/pausing/paused/resuming) owns the machine: a paused
        // job is parked and will move back to its saved position on resume, so manual motion or
        // heater changes in between would ruin the print or crash the head.
        if (j != null && j.state.active && !readOnlyForBoard(cmd))
            throw BusyException("refused: a print job is ${j.state.wire}; only read-only commands " +
                "(${RealPrinterConnection.READ_ONLY.joinToString()}, M211 without arguments) are allowed until it is done or cancelled")
        JSONObject().put("command", cmd).put("reply", JSONArray(sendAndWait(cmd.trim(), numbered = false)))
    } as JSONObject

    /** Read-only for the guard: Marlin's set, plus Klipper's STATUS and GET_POSITION (no arguments) when the board runs Klipper. */
    fun readOnlyForBoard(cmd: String): Boolean =
        if (profile?.isKlipper == true) KlipperConnection.isReadOnly(cmd) else RealPrinterConnection.isReadOnly(cmd)

    /** Deliberate board reboot (DTR pulse on real hardware). Never called implicitly. */
    fun resetBoard(): JSONObject {
        refuseIfJobActive()
        refuseIfOperation(false, "reset_board")
        return resetTask()
    }

    private fun resetTask(): JSONObject = call("reset_board", 10_000) {
        requireIdleConnected()
        val c = conn!!
        // Discard anything already queued from before the reboot (e.g. the rest of a
        // kill() message), so it can't re-latch "halted" afterwards.
        var drained = 0
        while (c.readLine(150) != null && drained < 500) drained++
        c.resetBoard(); halted = false; lineNo = 0; idleKillArmed = false; homed = false; pos = null
        relativeXyz = false; relativeE = false; fanSpeed = 0
        JSONObject().put("ok", true).put("note", "board reboot requested; wait for the boot banner to go quiet before printing")
    } as JSONObject

    fun history(limit: Int = 50): JSONArray = synchronized(history) {
        JSONArray(history.takeLast(limit).reversed())
    }

    fun listFiles(): JSONArray = JSONArray((gcodeDir.listFiles() ?: emptyArray()).filter { it.isFile }.sortedBy { it.name }.map {
        JSONObject().put("name", it.name).put("bytes", it.length()).put("modified", it.lastModified())
    })

    fun safeFile(name: String): File {
        require(name.isNotBlank() && !name.contains('/') && !name.contains("..") && name.length < 200) { "bad file name: $name" }
        return File(gcodeDir, name)
    }

    // ------------------------------------------------------------------ JSON views

    /**
     * [refresh] asks the firmware for the machine block first (Marlin: M119/M503 when idle and the cache is old; Klipper: klippy's objects,
     * in-process); the default only shows the cache, so the many internal callers stay cheap and never block.
     */
    fun statusJson(refresh: Boolean = false): JSONObject {
        val m = machine
        if (refresh && m != null && !operations.linkBlocked()) try { m.refresh() } catch (e: Exception) { Log.w(TAG, "machine refresh: $e") }
        return JSONObject()
            .put("connection", connectionJson())
            .put("temps", tempsJson())
            .put("position", posJson())
            .put("machine", m?.let { try { it.statusJson() } catch (e: Exception) { JSONObject().put("error", e.message) } } ?: JSONObject.NULL)
            .put("job", job?.let { jobJson(it) } ?: JSONObject.NULL)
            .put("operation", operations.activeExclusive()?.json(false) ?: operations.watches().firstOrNull()?.json(false) ?: JSONObject.NULL)
            .put("watches", JSONArray(operations.watches().map { it.json(false) }))
            .put("server_time", System.currentTimeMillis())
    }

    /** Klipper: take the temperatures from klippy's own heater objects (in-process, no G-code), so they are fresh even when idle polling is off. A newer M105 reading wins. */
    fun adoptKlipperTemps(heaters: JSONObject?) {
        if (heaters == null || System.currentTimeMillis() - tempsAt < 1000) return
        val ex = heaters.optJSONObject("extruder"); val bd = heaters.optJSONObject("heater_bed")
        var any = false
        if (ex != null && !ex.isNull("temperature")) { hotend = ex.getDouble("temperature"); if (!ex.isNull("target")) hotendTarget = ex.getDouble("target"); any = true }
        if (bd != null && !bd.isNull("temperature")) { bed = bd.getDouble("temperature"); if (!bd.isNull("target")) bedTarget = bd.getDouble("target"); any = true }
        if (any) tempsAt = System.currentTimeMillis()
    }

    /** M114, asked a second time when the first answer carried no position. Returns the position JSON. Read-only: allowed during a job. */
    fun refreshPosition(): JSONObject {
        val before = posUpdates
        sendGcode("M114")
        if (posUpdates == before) sendGcode("M114")
        return posJson()
    }

    fun connectionJson(): JSONObject {
        val o = JSONObject().put("state", connState).put("backend", conn?.kind ?: JSONObject.NULL)
            .put("error", connError ?: JSONObject.NULL).put("firmware", firmware ?: JSONObject.NULL)
            .put("machine_type", machineType ?: JSONObject.NULL).put("board", board?.toJson() ?: JSONObject.NULL)
            .put("profile", profile?.toJson() ?: JSONObject.NULL)
            .put("halted", halted)
            .put("lines_sent_total", linesSentTotal).put("last_rx", lastLineRx ?: JSONObject.NULL)
        conn?.info()?.let { info -> o.put("details", JSONObject(info.mapValues { it.value ?: JSONObject.NULL })) }
        return o
    }

    fun tempsJson(): JSONObject = JSONObject()
        .put("hotend", hotend ?: JSONObject.NULL).put("hotend_target", hotendTarget ?: JSONObject.NULL)
        .put("bed", bed ?: JSONObject.NULL).put("bed_target", bedTarget ?: JSONObject.NULL)
        .put("updated_at", if (tempsAt > 0) tempsAt else JSONObject.NULL)
        .also { o -> if (conn?.isOpen != true) { o.put("stale", true); lastKnownTemps?.let { o.put("last_known", it) } } }

    fun tempHistoryJson(): JSONArray = synchronized(tempHistory) { JSONArray(tempHistory.map { JSONArray(it.toList()) }) }

    fun posJson(): JSONObject {
        val p = pos ?: return JSONObject().put("known", false).put("homed", homed)
        // Klipper answers M114 before anything is homed (all zeros): that is not a position. Marlin's flag is the plain "an M114 parsed".
        val klipper = profile?.isKlipper == true
        val known = !klipper || homed
        return JSONObject().put("known", known).put("homed", homed).put("x", p[0]).put("y", p[1]).put("z", p[2]).put("e", p[3]).put("updated_at", posAt)
            .also { if (!known) it.put("note", "klippy has not homed since it started: these numbers are not a machine position") }
    }

    fun recentLog(): JSONArray = synchronized(log) { JSONArray(log.toList()) }

    private fun jobJson(j: Job): JSONObject {
        val total = j.lines.size
        val elapsedMs = when {
            j.startMono == 0L -> 0L
            j.state.active && j.pausedSince > 0 -> j.pausedSince - j.startMono - j.pausedMs
            j.state.active -> SystemClock.elapsedRealtime() - j.startMono - j.pausedMs
            else -> j.endedAt - j.startedAt - j.pausedMs
        }
        val pct = if (total == 0) 0.0 else 100.0 * j.done / total
        var remainingSource = "none"
        val remaining: Long? = when {
            !j.state.active -> 0L
            j.slicerRemainingMin != null -> { remainingSource = "slicer_m73"; j.slicerRemainingMin!! * 60L }
            j.done > 0 -> { remainingSource = "linear_estimate"; (elapsedMs / 1000.0 * (total - j.done) / j.done).toLong() }
            else -> null
        }
        return JSONObject().put("id", j.id).put("file", j.file).put("state", j.state.wire)
            .put("progress_pct", Math.round(pct * 10) / 10.0).put("lines_done", j.done).put("lines_total", total)
            .put("queued_at", j.queuedAt).put("started_at", if (j.startedAt > 0) j.startedAt else JSONObject.NULL)
            .put("ended_at", if (j.endedAt > 0) j.endedAt else JSONObject.NULL)
            .put("elapsed_s", elapsedMs / 1000).put("remaining_s", remaining ?: JSONObject.NULL)
            .put("remaining_source", remainingSource).put("resends", j.resends)
            .put("backend", j.backend ?: JSONObject.NULL)
            .put("error", j.error ?: JSONObject.NULL)
            .put("cancel_requested", j.cancelRequested)
            .put("in_flight", j.inFlight ?: JSONObject.NULL)
            .put("in_flight_s", if (j.inFlight != null) (SystemClock.elapsedRealtime() - j.inFlightSince) / 1000 else JSONObject.NULL)
            .put("pause", j.pause?.json() ?: JSONObject.NULL)
            .put("pause_requested", j.pauseRequested).put("resume_requested", j.resumeRequested)
            .put("pauses", j.pauses)
            .put("cancelling", j.cancelRequested && j.state.active)
            .also { o -> j.cancelInfo?.let { o.put("cancel_info", it) }; j.firstWriteRetry?.let { o.put("first_write_retry", it) } }
    }

    // ------------------------------------------------------------------ worker

    private fun call(name: String, timeoutMs: Long, body: () -> Any?): Any? {
        val t = Task(name, body)
        tasks.put(t)
        try {
            return t.result.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        } catch (e: TimeoutException) {
            throw IllegalStateException("$name timed out after ${timeoutMs}ms")
        }
    }

    private fun runTask(t: Task) {
        try { t.result.complete(t.body()) } catch (e: Throwable) {
            when (e) {
                is SafetyLockException -> say("safety lock: ${e.message}")
                is PrinterHaltedException -> fatal(e.message ?: "printer halted")
                is IOException -> if (conn?.isOpen == true) connectionLost(e)
            }
            t.result.completeExceptionally(e)
        }
        events.onStateChanged()
    }

    private fun workerLoop() {
        while (true) {
            try {
                val pendingTask = tasks.poll()
                if (pendingTask != null) { runTask(pendingTask); continue }
                val c = conn
                val j = job
                if (c == null || !c.isOpen) { tasks.poll(200, TimeUnit.MILLISECONDS)?.let(::runTask); continue }
                when {
                    j != null && j.state.active && j.cancelRequested -> finishCancel(j)
                    j != null && j.state == JobState.QUEUED -> beginJob(j)
                    j != null && j.state == JobState.PRINTING -> { streamOne(j); pollTempsIfDue(settings.printTempPollMs) }
                    // Reached only between commands, i.e. once the in-flight one has completed.
                    j != null && j.state == JobState.PAUSING -> doPause(j)
                    j != null && j.state == JobState.RESUMING -> doResume(j)
                    else -> {
                        if (j != null && j.state == JobState.PAUSED) pausedTick(j)
                        if (settings.idleTempPoll && !halted) pollTempsIfDue(settings.idlePollMs)
                        val t = tasks.poll(50, TimeUnit.MILLISECONDS)
                        if (t != null) runTask(t) else c.readLine(50)?.let { handleLine(it) }
                    }
                }
            } catch (e: PrinterHaltedException) {
                fatal(e.message ?: "printer halted")
            } catch (e: SafetyLockException) {
                job?.takeIf { it.state.active }?.let { finish(it, JobState.ERROR, e.message) }
                say("safety lock: ${e.message}")
            } catch (e: IOException) {
                connectionLost(e)
            } catch (e: Throwable) {
                Log.e(TAG, "worker error", e)
                job?.takeIf { it.state.active }?.let { finish(it, JobState.ERROR, "internal error: $e") }
                Thread.sleep(200)
            }
        }
    }

    private fun beginJob(j: Job) {
        lineNo = 0; sent.clear()
        try { sendAndWait("M110 N0", numbered = false) } catch (e: IOException) {
            // seen once on the real board: `USB write failed (-1 of 8 bytes)` on the very first write of a job. Retry that one write once, then give up as before.
            if (e is PrinterHaltedException || e.message?.contains("write failed") != true || conn?.isOpen != true) throw e
            j.firstWriteRetry = "first write failed (${e.message}); retried once"
            say("job ${j.id}: first write failed (${e.message}); retrying once")
            Thread.sleep(300)
            sendAndWait("M110 N0", numbered = false)
            j.firstWriteRetry = "first write failed (${e.message}); the retry worked"
        }
        if (settings.idleShutdownS > 0) {
            sendAndWait("M85 S${settings.idleShutdownS}", numbered = false)
            idleKillArmed = true; idleKillSeconds = settings.idleShutdownS
        }
        j.startedAt = System.currentTimeMillis(); j.startMono = SystemClock.elapsedRealtime()
        j.state = JobState.PRINTING
        say("job ${j.id} printing: ${j.file}")
        events.onStateChanged()
    }

    private fun streamOne(j: Job) {
        val cmd = j.lines[j.done]
        Regex("^M73\\s.*R(\\d+)").find(cmd)?.let { j.slicerRemainingMin = it.groupValues[1].toInt() }
        j.inFlight = cmd; j.inFlightSince = SystemClock.elapsedRealtime()
        try {
            j.resends += sendAndWait(cmd, numbered = true).count { it.startsWith("Resend") || it.startsWith("rs ") }
        } finally { j.inFlight = null }
        j.done++
        if (j.done >= j.lines.size) {
            finish(j, JobState.DONE, null)
        } else if (j.done % 200 == 0) {
            Log.i(TAG, "job ${j.id} progress ${j.done}/${j.lines.size} (%.1f%%)".format(100.0 * j.done / j.lines.size))
        }
    }

    // ------------------------------------------------------------------ pause / resume sequences

    private fun fmtN(v: Double) = String.format(java.util.Locale.US, "%.3f", v).trimEnd('0').trimEnd('.')

    /** One command of a pause/resume sequence: aborts if a cancel arrived, shows up as in_flight. */
    private fun step(j: Job, cmd: String): List<String> {
        if (j.cancelRequested) throw Abort()
        j.inFlight = cmd; j.inFlightSince = SystemClock.elapsedRealtime()
        try { return sendAndWait(cmd, numbered = false) } finally { j.inFlight = null }
    }

    /** Non-essential command: false if the safety lock refused it. */
    private fun trySend(cmd: String): Boolean = try { sendAndWait(cmd, numbered = false); true } catch (e: SafetyLockException) { say("'$cmd' refused by safety lock"); false }

    /**
     * PAUSE (worker; the in-flight job line has completed):
     *  1. M85 S0 (a long pause must not trip the inactivity kill)
     *  2. save heater targets, fan, feedrate, G90/G91 + M82/M83
     *  3. if parking is enabled, motion is allowed (safety lock OFF) and the position is
     *     known (full G28 on this connection + fresh M114 after M400):
     *     retract (only if the nozzle is >= 170 C), raise Z (clamped to Z max), park XY, fan off, M400
     *     else: no motion at all, park_skipped says why
     *  4. PAUSED; bed stays on; the nozzle target is dropped to 0 after nozzleStandbyS (pausedTick)
     */
    private fun doPause(j: Job) {
        val p = synchronized(j) {
            if (j.state != JobState.PAUSING) return
            (j.pause ?: PauseInfo().also { j.pause = it }).also { it.stage = "parking" }
        }
        if (j.pausedSince == 0L) j.pausedSince = SystemClock.elapsedRealtime()
        say("job ${j.id} pausing at ${j.done}/${j.lines.size}")
        try {
            disarmIdleKill("pause")
            park(j, p)
        } catch (e: Abort) { return }
        synchronized(j) {
            if (j.state != JobState.PAUSING) return
            j.state = JobState.PAUSED
            p.stage = if (p.parked) "parked" else "paused_unparked"
            val ps = settings.pause
            if (ps.nozzleStandbyS > 0 && p.hotendTarget > 0) p.standbyAt = SystemClock.elapsedRealtime() + ps.nozzleStandbyS * 1000L
            say("job ${j.id} paused at ${j.done}/${j.lines.size}: " + (if (p.parked) "parked" else "not parked (${p.parkSkipped})"))
            if (j.resumeRequested) { j.resumeRequested = false; j.state = JobState.RESUMING; p.stage = "resuming" }
        }
        events.onStateChanged()
    }

    private fun park(j: Job, p: PauseInfo) {
        p.hotendTarget = hotendTarget ?: 0.0; p.bedTarget = bedTarget ?: 0.0
        p.fan = fanSpeed; p.feedrate = feedrate; p.relativeXyz = relativeXyz; p.relativeE = relativeE
        val ps = settings.pause
        val c = conn ?: return
        p.parkSkipped = when {
            !ps.parkEnabled -> "parking disabled in settings"
            !c.allowsMotion() -> "real-printer safety lock is ON (read-only): no parking motion"
            !homed -> "position unknown: no full G28 on this connection"
            else -> null
        }
        if (p.parkSkipped != null) return
        step(j, "M400")
        val before = posAt
        step(j, "M114")
        val q = pos
        if (q == null || posAt == before) { p.parkSkipped = "position unknown: no M114 position reply"; return }
        p.x = q[0]; p.y = q[1]; p.z = q[2]; p.e = q[3]
        if (ps.retractMm > 0 && (hotend ?: 0.0) >= MIN_EXTRUDE_C) {
            step(j, "M83"); step(j, "G1 E-${fmtN(ps.retractMm)} F1800"); p.retractedMm = ps.retractMm
        }
        step(j, "G90")
        val zPark = minOf(q[2] + ps.zRaiseMm, ps.zMaxMm)
        if (zPark > q[2]) step(j, "G1 Z${fmtN(zPark)} F600")
        val px = ps.parkX.coerceIn(0.0, ps.bedMaxX); val py = ps.parkY.coerceIn(0.0, ps.bedMaxY)
        step(j, "G1 X${fmtN(px)} Y${fmtN(py)} F6000")
        step(j, "M107")
        step(j, "M400")
        step(j, "M114")
        p.parked = true
    }

    /** While PAUSED (worker otherwise idle): nozzle standby cooldown once its deadline passes. */
    private fun pausedTick(j: Job) {
        val p = j.pause ?: return
        if (p.nozzleCooled || p.standbyAt == 0L || SystemClock.elapsedRealtime() < p.standbyAt) return
        if (trySend("M104 S0")) { p.nozzleCooled = true; say("job ${j.id} paused > ${settings.pause.nozzleStandbyS}s: nozzle standby cooldown (bed stays at ${fmtN(p.bedTarget)})"); events.onStateChanged() }
        else p.standbyAt = 0
    }

    /**
     * RESUME (worker): reheat (M104+M140, then M190/M109 waits, only if needed); a pause
     * requested during the reheat aborts back to PAUSED. Then, if parked: unretract +
     * extra purge, travel back at park Z, lower to the saved Z, G92 E<saved E>, restore
     * G90/G91 + M82/M83, feedrate and fan; re-arm M85; PRINTING (next job line).
     */
    private fun doResume(j: Job) {
        val p = j.pause
        if (p == null) { synchronized(j) { if (j.state == JobState.RESUMING) j.state = JobState.PRINTING }; return }
        fun pauseAgain(): Boolean = synchronized(j) {
            if (!j.pauseRequested) return@synchronized false
            j.pauseRequested = false; j.state = JobState.PAUSED
            p.stage = if (p.parked) "parked" else "paused_unparked"; p.nozzleCooled = false
            val ps = settings.pause
            p.standbyAt = if (ps.nozzleStandbyS > 0 && p.hotendTarget > 0) SystemClock.elapsedRealtime() + ps.nozzleStandbyS * 1000L else 0
            say("job ${j.id} paused again during reheat"); true
        }
        try {
            p.stage = "reheating"
            step(j, "M105")   // decide on fresh temperatures, not a possibly stale poll
            val needNozzle = p.hotendTarget > 0 && (p.nozzleCooled || (hotendTarget ?: 0.0) < p.hotendTarget - 0.5 || (hotend ?: 0.0) < p.hotendTarget - 5)
            val needBed = p.bedTarget > 0 && ((bedTarget ?: 0.0) < p.bedTarget - 0.5 || (bed ?: 0.0) < p.bedTarget - 3)
            if (needNozzle) step(j, "M104 S${fmtN(p.hotendTarget)}")
            if (needBed) { step(j, "M140 S${fmtN(p.bedTarget)}"); step(j, "M190 S${fmtN(p.bedTarget)}"); if (pauseAgain()) return }
            if (needNozzle) { step(j, "M109 S${fmtN(p.hotendTarget)}"); p.reheated = true; p.nozzleCooled = false; if (pauseAgain()) return }
            if (pauseAgain()) return
            p.stage = "restoring"
            if (p.parked) {
                val ps = settings.pause
                if (p.retractedMm > 0) {
                    step(j, "M83")
                    step(j, "G1 E${fmtN(p.retractedMm)} F1800")
                    if (ps.extraPurgeMm > 0) step(j, "G1 E${fmtN(ps.extraPurgeMm)} F300")
                }
                step(j, "G90")
                step(j, "G1 X${fmtN(p.x!!)} Y${fmtN(p.y!!)} F6000")
                step(j, "G1 Z${fmtN(p.z!!)} F600")
                step(j, "G92 E${String.format(java.util.Locale.US, "%.5f", p.e!!)}")
                step(j, if (p.relativeE) "M83" else "M82")
                if (p.relativeXyz) step(j, "G91")
                p.feedrate?.let { step(j, "G1 F${fmtN(it)}") }
                step(j, if (p.fan > 0) "M106 S${p.fan}" else "M107")
            }
            if (settings.idleShutdownS > 0 && trySend("M85 S${settings.idleShutdownS}")) { idleKillArmed = true; idleKillSeconds = settings.idleShutdownS }
        } catch (e: Abort) { return }
        synchronized(j) {
            if (j.state != JobState.RESUMING) return
            if (j.pausedSince > 0) { j.pausedMs += SystemClock.elapsedRealtime() - j.pausedSince; j.pausedSince = 0 }
            p.stage = "resumed"
            j.state = JobState.PRINTING
            say("job ${j.id} resumed at line ${j.done + 1}/${j.lines.size}")
            if (j.pauseRequested) {
                j.pauseRequested = false; j.state = JobState.PAUSING; j.pause = PauseInfo(); j.pauses++
                say("job ${j.id} pausing again (requested during resume)")
            }
        }
        events.onStateChanged()
    }

    private fun finishCancel(j: Job) {
        say("job ${j.id} cancelling at ${j.done}/${j.lines.size}: motion stop, idle-kill timer off, heaters off, fan off, ${if (j.cancelLiftMm > 0) "lift, " else ""}steppers off")
        val info = JSONObject()
        val klipper = profile?.isKlipper == true
        // Batch 5: stop motion at once. Marlin's M410 empties the planner (the worker is between lines here, so the board reads it straight away);
        // klippy has no such command (only M112), so its queued moves run out.
        if (!klipper && profile?.isMissing("M410") != true) {
            try { sendAndWait("M410", numbered = false); info.put("quickstop", "M410") } catch (e: SafetyLockException) { info.put("quickstop", "refused by the safety lock") }
        } else info.put("quickstop", if (klipper) "none: klippy has no planner flush short of M112" else "none: the board does not know M410")
        disarmIdleKill("cancel")
        for (c in listOf("M104 S0", "M140 S0", "M107")) {
            try { sendAndWait(c, numbered = false) } catch (e: SafetyLockException) { say("cancel: $c refused by safety lock") }
        }
        if (j.cancelLiftMm > 0) info.put("lift", cancelLift(j.cancelLiftMm))
        try { sendAndWait("M84", numbered = false) } catch (e: SafetyLockException) { say("cancel: M84 refused by safety lock") }
        j.cancelInfo = info
        finish(j, JobState.CANCELLED, null)
    }

    /** Raise the head by [mm] (clamped to Z max) before the motors go off; only with a known position. Never throws for a refusal. */
    private fun cancelLift(mm: Double): JSONObject {
        val o = JSONObject().put("requested_mm", mm)
        if (!homed) return o.put("lifted", false).put("why", "not homed: the position is unknown")
        if (conn?.allowsMotion() != true) return o.put("lifted", false).put("why", "real-printer safety lock is ON")
        return try {
            sendAndWait("M400", numbered = false)
            val before = posAt
            sendAndWait("M114", numbered = false)
            val q = pos
            if (q == null || posAt == before) return o.put("lifted", false).put("why", "no M114 position reply")
            val zMax = (try { machine?.softLimits()?.get("z_max") } catch (_: Exception) { null }) ?: settings.pause.zMaxMm
            val target = minOf(q[2] + mm, zMax)
            o.put("from_z", q[2]).put("to_z", target)
            if (target <= q[2]) return o.put("lifted", false).put("why", "already at Z max")
            sendAndWait("G90", numbered = false)
            sendAndWait("G1 Z${fmtN(target)} F600", numbered = false)
            o.put("lifted", true)
        } catch (e: SafetyLockException) { o.put("lifted", false).put("why", "refused by the safety lock") }
    }

    /**
     * Best-effort "M85 S0". Marlin 1.1.6 kill()s the board when the M85 timer expires
     * and our idle M105 polling doesn't count as activity, so a timer armed at job start
     * must be disarmed when the job ends, or the board halts n seconds after the print
     * (seen on the real printer: "KILL caused by too much inactive time"). Skipped if the
     * link is gone or the board already halted. Never throws.
     */
    private fun disarmIdleKill(why: String) {
        if (!idleKillArmed) return
        val c = conn
        if (c == null || !c.isOpen || halted) return
        try {
            sendAndWait("M85 S0", numbered = false, poke = false, maxWaitMs = 5_000)
            idleKillArmed = false
            say("M85 idle-kill timer disarmed ($why)")
        } catch (e: Exception) {
            if (e is PrinterHaltedException) halted = true
            say("could not disarm M85 ($why): ${e.message}")
        }
    }

    private fun finish(j: Job, st: JobState, err: String?) {
        if (!j.state.active) return
        disarmIdleKill("job ${st.wire}")
        if (j.pausedSince > 0) { j.pausedMs += SystemClock.elapsedRealtime() - j.pausedSince; j.pausedSince = 0 }
        j.state = st; j.error = err; j.endedAt = System.currentTimeMillis()
        if (j.startedAt == 0L) j.startedAt = j.endedAt
        val snap = jobJson(j)
        say("job ${j.id} ${st.wire}${err?.let { ": $it" } ?: ""}")
        synchronized(history) { history.add(snap); while (history.size > 200) history.removeAt(0) }
        saveHistory()
        events.onJobFinished(snap)
        events.onStateChanged()
    }

    private fun fatal(msg: String) {
        val wasHalted = halted
        halted = true; homed = false
        val j = job
        if (wasHalted && (j == null || !j.state.active)) { say("(already halted) $msg"); return }
        // klippy's "Disconnect" (the host side went away or restarted) is a lost link; a "Shutdown" or a Marlin kill() is a fault the printer reports itself
        val disconnect = msg.startsWith("Klipper state: Disconnect")
        val loss = if (disconnect) linkLoss(msg, "klippy_disconnect") else null
        if ((j == null || !j.state.active) && msg.contains("Klipper state") && swallowPlannedRestart(msg)) {
            operations.failRunning("klippy was restarted on purpose ($msg)", includeWatches = true)
            return
        }
        operations.failRunning(if (disconnect) "klippy disconnected: $msg" else "the printer halted: $msg", includeWatches = true)
        if (j != null && j.state.active) finish(j, JobState.ERROR, msg)
        else if (loss != null) events.onLinkLost(loss) else events.onPrinterError(msg)
    }

    private fun connectionLost(e: IOException) {
        val msg = "connection lost: ${e.message}"
        say(msg)
        val loss = linkLoss(msg, "usb")        // before closeConn(): the profile and machine are still there for the cut-off text
        closeConn()
        connState = "error"; connError = msg
        val j = job
        if ((j == null || !j.state.active) && swallowPlannedRestart(msg)) {
            operations.failRunning("the link dropped for a planned klippy restart ($msg)", includeWatches = true)
            return
        }
        operations.failRunning(msg, includeWatches = true)
        // an active print gets its own "PRINT ERROR" notice from finish(); the link notice adds the cut-off countdown and the follow-ups
        if (j != null && j.state.active) { finish(j, JobState.ERROR, msg); events.onLinkLost(loss) } else events.onLinkLost(loss)
    }

    private fun closeConn() {
        val c = conn ?: return
        try { c.close() } catch (t: Throwable) { Log.w(TAG, "close: $t") }
        conn = null
        profile = null; machine = null   // capabilities belong to a live connection; tools then answer "not connected"
        // Readings belong to a live connection too: while the link is down the heaters are whatever the board did, not what we last saw
        // (an unplugged board cuts them), so status must not keep showing "bed 35 / target 35". The last values stay in `last_known`.
        if (hotend != null || bed != null) lastKnownTemps = JSONObject().put("hotend", hotend ?: JSONObject.NULL).put("hotend_target", hotendTarget ?: JSONObject.NULL)
            .put("bed", bed ?: JSONObject.NULL).put("bed_target", bedTarget ?: JSONObject.NULL).put("at", if (tempsAt > 0) tempsAt else JSONObject.NULL)
        hotend = null; hotendTarget = null; bed = null; bedTarget = null; tempsAt = 0L
    }

    /** The readings from just before the link dropped (null when the link never carried any). Shown under `temps.last_known` while the link is down. */
    @Volatile var lastKnownTemps: JSONObject? = null

    /** Caller-thread pre-check (the worker re-checks authoritatively before sending anything). */
    private fun refuseIfJobActive(gcode: Boolean = false) {
        val j = job ?: return
        if (!j.state.active) return
        throw BusyException(if (gcode) "refused: a print job is ${j.state.wire}; only read-only commands " +
            "(${RealPrinterConnection.READ_ONLY.joinToString()}, M211 without arguments) are allowed until it is done or cancelled"
            else "refused: a print job is ${j.state.wire}; homing, motion and board reset are not allowed until it is done or cancelled")
    }

    /**
     * An exclusive operation owns the printer: everyone but the operation itself is refused with a message that names it. While a heat hold
     * runs, read-only reports still pass (it polls the same way); while a firmware command blocks the worker, even those would only queue.
     */
    private fun refuseIfOperation(readOnly: Boolean, what: String) {
        val op = operations.activeExclusive() ?: return
        if (operations.ownedByCaller(op)) return
        if (readOnly && !op.blocksLink) return
        throw OperationBusyException(operations.busyMessage(op, what), op.json(false))
    }

    /** Same refusal as a message, for the MCP tools that check before they start (null when nothing is running that would refuse [what]). */
    fun operationRefusal(what: String, readOnly: Boolean = false): OperationBusyException? = try { refuseIfOperation(readOnly, what); null } catch (e: OperationBusyException) { e }

    /**
     * Runs [body] on its own thread, waiting at most [waitMs] (callers keep this under about 90 s so no HTTP request is held for long). The
     * outcome is the result, or a running [Operation] to poll. [blocksLink]: the body drives the printer-io worker (a firmware command).
     */
    fun runBounded(kind: String, title: String, registerAtStart: Boolean, waitMs: Long,
                   discard: (JSONObject?, Throwable?) -> Boolean = { _, _ -> false }, body: (OpToken) -> JSONObject): Bounded =
        operations.runBounded(kind, title, registerAtStart, true, waitMs, discard,
            onThreadStart = { t -> lineTap = { l -> t.addOutput(l) } }, onThreadEnd = { lineTap = null }, body = body)

    /** What is going on that makes a lost link matter: a job, an operation (not a plain timer) or a heater that is on. Empty = idle. */
    fun activity(): List<String> {
        val l = ArrayList<String>()
        job?.takeIf { it.state.active }?.let { j -> l += "print job ${j.file} (${j.state.wire}, ${Math.round(100.0 * j.done / maxOf(1, j.lines.size))}%)" }
        for (o in operations.running()) if (o.kind != "timer") l += "${o.title} (operation ${o.id})"
        val ht = hotendTarget ?: 0.0; val bt = bedTarget ?: 0.0
        if (ht > 0 || bt > 0) l += "heater target above 0 (nozzle ${if (ht > 0) "%.0f".format(ht) else "off"}, bed ${if (bt > 0) "%.0f".format(bt) else "off"})"
        return l
    }

    /** Marlin: seconds left on the M85 inactivity timer this app armed (it counts from the last command that was not M105), or null when none is armed. */
    fun marlinIdleKillRemainingS(): Long? {
        if (!idleKillArmed || idleKillSeconds <= 0) return null
        return maxOf(0L, idleKillSeconds - (SystemClock.elapsedRealtime() - lastCmdAt) / 1000)
    }
    fun marlinIdleKillSeconds(): Int = idleKillSeconds

    /** What happens to the heaters if the host goes away now (firmware specific, see [MachineBackend.hostLossCutoff]). */
    fun heaterCutoffJson(): JSONObject = try { machine?.hostLossCutoff() } catch (e: Exception) { null }
        ?: JSONObject().put("mechanism", "unknown").put("armed", JSONObject.NULL).put("note", "no printer profile: nothing is known about a heater cut-off")

    private fun linkLoss(msg: String, kind: String): LinkLoss {
        val ago = if (tempsAt > 0) (System.currentTimeMillis() - tempsAt) / 1000 else null
        return LinkLoss(msg, System.currentTimeMillis(), kind, activity(), hotend, hotendTarget, bed, bedTarget, ago, heaterCutoffJson())
    }

    private fun requireIdleConnected() {
        val c = conn
        if (c == null || !c.isOpen) throw IllegalStateException("printer not connected")
        val j = job
        if (j != null && j.state.active) throw BusyException("refused: a print job is ${j.state.wire}; homing, motion and " +
            "board reset are not allowed until it is done or cancelled")
    }

    private fun pollTempsIfDue(everyMs: Long) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastPoll < everyMs) return
        lastPoll = now
        sendAndWait("M105", numbered = false)
        SystemClock.elapsedRealtime().let { took -> pollRttMs = pollRttMs?.let { 0.7 * it + 0.3 * (took - now) } ?: (took - now).toDouble() }
        pollCount++
        if (job?.state != JobState.PRINTING && pollCount % 5 == 0L) sendAndWait("M114", numbered = false)
    }

    // ------------------------------------------------------------------ protocol

    private fun checksum(s: String): Int { var cs = 0; for (ch in s) cs = cs xor ch.code; return cs and 0xFF }

    /**
     * Write one command and read until its "ok". Numbered lines get "N<n> ... *<cs>"
     * framing and are kept for Resend. Silence for settings.silenceMs -> poke with
     * M105 (its ok then counts as the ack, like OctoPrint); after maxPokes pokes with
     * no byte at all, the printer is declared unresponsive.
     */
    private fun sendAndWait(cmd: String, numbered: Boolean, poke: Boolean = true, maxWaitMs: Long = 0): List<String> {
        val c = conn ?: throw IOException("not connected")
        // Klipper: after a fault FIRMWARE_RESTART/RESTART is the way out, so they pass (the controller stays halted until the next connect)
        if (halted && RealPrinterConnection.commandWord(cmd) != "M115" &&
            !(profile?.isKlipper == true && RealPrinterConnection.commandWord(cmd) in setOf("FIRMWARE_RESTART", "RESTART"))) throw PrinterHaltedException("printer is halted")
        val payload = if (numbered) {
            lineNo++
            val body = "N$lineNo $cmd"
            "$body*${checksum(body)}".also { sent[lineNo] = it; sent.remove(lineNo - 64) }
        } else cmd
        planRestartIfAny(cmd)
        if (RealPrinterConnection.commandWord(cmd) != "M105") lastCmdAt = SystemClock.elapsedRealtime()
        c.writeLine(payload); linesSentTotal++
        noteTargets(cmd)
        noteModes(cmd)
        val out = ArrayList<String>()
        val resendQueue = ArrayDeque<Long>()
        var lastRx = SystemClock.elapsedRealtime()
        var pokes = 0
        val started = SystemClock.elapsedRealtime()
        while (true) {
            val l = c.readLine(250)
            val now = SystemClock.elapsedRealtime()
            if (maxWaitMs > 0 && now - started > maxWaitMs) throw IOException("no 'ok' to '$cmd' within ${maxWaitMs / 1000}s (printer powered off / not responding?)")
            if (l == null) {
                if (!poke) continue
                if (now - lastRx > settings.silenceMs) {
                    if (pokes >= settings.maxPokes) throw IOException("printer not responding (no data for ${(now - lastRx) / 1000}s after $pokes M105 pokes) while waiting for ok to '$cmd'")
                    pokes++; say("no reply for ${settings.silenceMs / 1000}s to '$cmd': poking with M105 ($pokes)")
                    c.writeLine("M105"); lastRx = now
                }
                continue
            }
            lastRx = now
            // only when the firmware's echo names the word we sent: a byte lost on the link garbles the word and must not poison the profile
            if (l.contains("Unknown command")) RealPrinterConnection.commandWord(cmd).let { w -> if (w.isNotEmpty() && l.uppercase().contains("\"$w")) profile?.learnMissing(w) }
            handleLine(l)
            out.add(l)
            lineTap?.invoke(l)
            val rs = Regex("^(?:Resend:|rs)\\s*N?(\\d+)").find(l)
            if (rs != null) {
                val n = rs.groupValues[1].toLong()
                if (!sent.containsKey(n)) throw PrinterHaltedException("printer asked to resend line $n which is not in the resend buffer")
                for (k in n..lineNo) if (k !in resendQueue) resendQueue.addLast(k)
                continue
            }
            if (l.startsWith("ok")) {
                val k = resendQueue.removeFirstOrNull() ?: return out.also { noteHomed(cmd) }
                say("resending line $k"); c.writeLine(sent[k]!!); linesSentTotal++
            }
        }
    }

    /** Positioning/extrusion modes, feedrate and fan from a command we sent (Marlin 1.1 semantics). */
    private fun noteModes(cmd: String) {
        val w = cmd.substringBefore(';').trim().split(Regex("\\s+"))
        fun p(k: Char) = w.drop(1).firstOrNull { it.length > 1 && it[0].uppercaseChar() == k }?.substring(1)?.toDoubleOrNull()
        when (w[0].uppercase()) {
            "G90" -> relativeXyz = false
            "G91" -> relativeXyz = true
            "M82" -> relativeE = false
            "M83" -> relativeE = true
            "G0", "G1" -> p('F')?.let { feedrate = it }
            "M106" -> if (p('P') == null || p('P') == 0.0) fanSpeed = (p('S') ?: 255.0).toInt()   // P1 and up are other fans: the part fan is unchanged
            "M107" -> fanSpeed = 0
        }
    }

    // ---- planned Klipper restarts: RESTART, FIRMWARE_RESTART and SAVE_CONFIG make klippy report "Disconnect" and the link drop on purpose.
    // That is not a fault: no "Printer error" notice, one message when the link is back (or one when it did not come back).
    private class PlannedRestart(val word: String, val at: Long, val pending: List<String>, val hotend: Double?, val bed: Double?,
                                 val hotendTarget: Double?, val bedTarget: Double?, val wasHomed: Boolean) { @Volatile var seenAt = 0L }
    @Volatile private var plannedRestart: PlannedRestart? = null

    private fun planRestartIfAny(cmd: String) {
        if (profile?.isKlipper != true) return
        val w = RealPrinterConnection.commandWord(cmd)
        if (w != "RESTART" && w != "FIRMWARE_RESTART" && w != "SAVE_CONFIG") return
        val pending = if (w == "SAVE_CONFIG") try {
            conn?.klipperStatus()?.optJSONArray("save_config_pending_items")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
        } catch (_: Exception) { emptyList() } else emptyList()
        plannedRestart = PlannedRestart(w, System.currentTimeMillis(), pending, hotend, bed, hotendTarget, bedTarget, homed)
    }

    /** A Klipper "Disconnect" or a dropped link right after a restart this app asked for: note it, raise no error. */
    private fun swallowPlannedRestart(msg: String): Boolean {
        val p = plannedRestart ?: return false
        if (System.currentTimeMillis() - p.at > 90_000) { plannedRestart = null; return false }
        if (p.seenAt == 0L) {
            p.seenAt = System.currentTimeMillis()
            Thread({
                try { Thread.sleep(RESTART_BACK_TIMEOUT_MS) } catch (_: InterruptedException) { return@Thread }
                if (plannedRestart === p) {
                    plannedRestart = null
                    events.onNotice("klipper_restart_failed", "Klipper was restarted on purpose (${p.word}) but the printer has not come back after ${RESTART_BACK_TIMEOUT_MS / 1000} s " +
                        "(${connError ?: "no connection"}). Check the phone: the USB permission dialog, the cable, and POST /api/connection.")
                }
            }, "restart-watch").apply { isDaemon = true }.start()
        }
        say("(planned ${p.word}) $msg")
        return true
    }

    private fun plannedRestartDone() {
        val p = plannedRestart ?: return
        plannedRestart = null
        if (System.currentTimeMillis() - p.at > 90_000) return
        // the Disconnect line can be missed when the link is rebuilt quickly; a restart still happened, except for a SAVE_CONFIG with nothing pending
        if (p.seenAt == 0L && p.word == "SAVE_CONFIG" && p.pending.isEmpty()) return
        val secs = (System.currentTimeMillis() - p.at) / 1000
        fun t(v: Double?) = v?.let { "%.0f".format(it) } ?: "?"
        val what = when (p.word) {
            "SAVE_CONFIG" -> "SAVE_CONFIG" + (if (p.pending.isNotEmpty()) ": wrote ${p.pending.joinToString(", ")} to printer.cfg (the old file was kept as a dated backup)" else "")
            "FIRMWARE_RESTART" -> "FIRMWARE_RESTART (klippy and the board were re-initialised)"
            else -> "RESTART (klippy was restarted, the board kept running)"
        }
        val heat = if ((p.hotendTarget ?: 0.0) > 0 || (p.bedTarget ?: 0.0) > 0)
            "Heaters were on (nozzle ${t(p.hotend)} C of ${t(p.hotendTarget)}, bed ${t(p.bed)} C of ${t(p.bedTarget)}) and are off now." else "Heaters were off."
        val state = profile?.klipperState ?: "unknown"
        events.onNotice("klipper_restart", "Klipper restarted on purpose: $what. Back after $secs s, klippy state $state. $heat " +
            (if (p.wasHomed) "The printer was homed and is not homed now: home before moving. " else "") +
            "The saved bed mesh loads about 10 s after klippy is ready.")
    }

    /** Called after a G28 got its ok: a bare G28 (or one naming X, Y and Z) homes everything. */
    private fun noteHomed(cmd: String) {
        val w = cmd.substringBefore(';').trim().uppercase().split(Regex("\\s+"))
        // Klipper forgets what is homed when the motors are switched off and everything when klippy restarts
        if (profile?.isKlipper == true && w[0] in setOf("M84", "M18", "FIRMWARE_RESTART", "RESTART", "SAVE_CONFIG")) { homed = false; if (w[0] != "M84" && w[0] != "M18") pos = null }
        if (w[0] != "G28") return
        val axes = w.drop(1).map { it.take(1) }.toSet()
        if (axes.isEmpty() || axes.containsAll(setOf("X", "Y", "Z"))) homed = true
    }

    /** Heater targets we just commanded (Marlin's wait reports may lag behind). */
    private fun noteTargets(cmd: String) {
        val w = cmd.substringBefore(';').trim().split(Regex("\\s+"))
        val s = w.firstOrNull { it.startsWith("S") || it.startsWith("R") }?.substring(1)?.toDoubleOrNull() ?: return
        when (w[0].uppercase()) {
            "M104", "M109" -> hotendTarget = s
            "M140", "M190" -> bedTarget = s
        }
    }

    // Marlin prints `T:`; Klipper prints `T0:` for its first extruder (with `B:` first), so accept both.
    private val tRe = Regex("(?:^|\\s)T0?:\\s*(-?[\\d.]+)(?:\\s*/\\s*(-?[\\d.]+))?")
    private val bRe = Regex("(?:^|\\s)B:\\s*(-?[\\d.]+)(?:\\s*/\\s*(-?[\\d.]+))?")
    private val posRe = Regex("^X:(-?[\\d.]+) Y:(-?[\\d.]+) Z:(-?[\\d.]+) E:(-?[\\d.]+)")
    private val fatalWords = listOf("halted", "kill()", "Thermal Runaway", "MINTEMP", "MAXTEMP", "Heating failed", "system stopped")

    private fun handleLine(l: String) {
        lastLineRx = l
        // Klipper announces a fault as an info line, not a "!!" one: the MCU shut down or the link to it was lost.
        // It stays dead until FIRMWARE_RESTART, so treat it exactly like Marlin's "Printer halted".
        if (l.startsWith("// Klipper state: Shutdown") || l.startsWith("// Klipper state: Disconnect")) {
            say("printer: $l")
            throw PrinterHaltedException(l.removePrefix("// "))
        }
        if (l.startsWith("Error:") || l.startsWith("!!")) {
            say("printer: $l")
            if (fatalWords.any { l.contains(it, ignoreCase = true) }) throw PrinterHaltedException(l.removePrefix("Error:"))
            return
        }
        if (l.startsWith("echo:") && !l.startsWith("echo:busy")) say("printer: $l")
        val t = tRe.find(l)
        if (t != null) {
            hotend = t.groupValues[1].toDoubleOrNull(); t.groupValues[2].toDoubleOrNull()?.let { hotendTarget = it }
            bRe.find(l)?.let { b -> bed = b.groupValues[1].toDoubleOrNull(); b.groupValues[2].toDoubleOrNull()?.let { bedTarget = it } }
            tempsAt = System.currentTimeMillis()
            synchronized(tempHistory) {
                val last = tempHistory.lastOrNull()
                if (last == null || tempsAt - last[0] >= 2000) {
                    tempHistory.addLast(doubleArrayOf(tempsAt.toDouble(), hotend ?: 0.0, hotendTarget ?: 0.0, bed ?: 0.0, bedTarget ?: 0.0))
                    while (tempHistory.size > 900) tempHistory.removeFirst()
                }
            }
        }
        posRe.find(l)?.let { m -> pos = DoubleArray(4) { m.groupValues[it + 1].toDouble() }; posAt = System.currentTimeMillis(); posUpdates++ }
    }

    private fun say(s: String) {
        Log.i(TAG, s)
        synchronized(log) { log.addLast("${System.currentTimeMillis()} $s"); while (log.size > 100) log.removeFirst() }
    }

    // ------------------------------------------------------------------ history persistence

    private fun loadHistory() {
        try {
            if (!historyFile.isFile) return
            val a = JSONArray(historyFile.readText())
            synchronized(history) { for (i in 0 until a.length()) history.add(a.getJSONObject(i)) }
        } catch (e: Exception) { Log.w(TAG, "history load failed: $e") }
    }

    private fun saveHistory() {
        try {
            val txt = synchronized(history) { JSONArray(history).toString() }
            val tmp = File(historyFile.path + ".tmp"); tmp.writeText(txt); tmp.renameTo(historyFile)
        } catch (e: Exception) { Log.w(TAG, "history save failed: $e") }
    }

    companion object {
        const val TAG = "PrinterBridge.ctl"
        /** Upper bound on M115 requests at connect (see connect()). */
        const val M115_ATTEMPTS = 3
        /** How long a planned Klipper restart may take to come back before a "did not come back" notice goes out. */
        const val RESTART_BACK_TIMEOUT_MS = 75_000L
        const val MIN_EXTRUDE_C = 170.0   // Marlin EXTRUDE_MINTEMP
        /** Wait limit of a G-code command run as an operation: a slow command is not given up on after the usual 120 s. */
        const val LONG_COMMAND_MS = 30 * 60_000L
    }
}
