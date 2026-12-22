package com.javcabr.printerbridge.printer

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Identity and live state of one long operation. Created before the [Operation] exists, so a command that turns out to be slow can
 * be adopted into the registry after it started without losing its partial output or progress.
 */
class OpToken {
    @Volatile var op: Operation? = null
    @Volatile var progress: JSONObject = JSONObject()
    private val output = ArrayDeque<String>()
    fun addOutput(line: String) = synchronized(output) {
        if (output.lastOrNull() == line) return          // the firmware repeats `echo:busy: processing` every second
        output.addLast(line); while (output.size > MAX_OUTPUT_LINES) output.removeFirst()
    }
    fun outputLines(): List<String> = synchronized(output) { output.toList() }
    companion object { const val MAX_OUTPUT_LINES = 200 }
}

/** Thrown to a caller that tries to use the printer while [operation] owns it. The message says what is running and what to do. */
class OperationBusyException(msg: String, val operation: JSONObject) : BusyException(msg)

/**
 * One entry of the [OperationRegistry]. [exclusive] operations own the machine (an async G-code command, a `hold_temperature` soak): at
 * most one at a time, and other callers are refused while it runs. Watchers (`wait_for`, a scheduled notification) only read and never block anything.
 * [blocksLink] is true when the printer-io worker thread itself is stuck inside the firmware command, so even a read-only command would just queue.
 */
class Operation(val id: String, val kind: String, val title: String, val exclusive: Boolean, val blocksLink: Boolean, val token: OpToken) {
    val startedAt = System.currentTimeMillis()
    @Volatile var endedAt = 0L
    /** running, done, failed, cancelled */
    @Volatile var state = "running"
    @Volatile var result: JSONObject? = null
    @Volatile var error: String? = null
    @Volatile var reason: String? = null
    @Volatile var cancelRequested = false
    /** True when the firmware command cannot be stopped from here (it runs to its end, then the operation is marked cancelled). */
    @Volatile var cancelNote: String? = null
    val finished = CountDownLatch(1)
    private val sleeper = Object()

    fun cancel() { cancelRequested = true; synchronized(sleeper) { sleeper.notifyAll() } }

    /** Sleeps up to [ms], waking early when a cancel is requested or the operation was ended by someone else. Returns true when it should stop. */
    fun sleep(ms: Long): Boolean {
        val end = System.currentTimeMillis() + ms
        synchronized(sleeper) {
            while (!cancelRequested && state == "running") {
                val left = end - System.currentTimeMillis()
                if (left <= 0) break
                sleeper.wait(left)
            }
        }
        return cancelRequested || state != "running"
    }

    fun wake() = synchronized(sleeper) { sleeper.notifyAll() }

    fun json(withOutput: Boolean = true): JSONObject {
        val end = if (endedAt > 0) endedAt else System.currentTimeMillis()
        val o = JSONObject().put("job_id", id).put("kind", kind).put("title", title).put("state", state)
            .put("exclusive", exclusive).put("started_at", startedAt).put("ended_at", if (endedAt > 0) endedAt else JSONObject.NULL)
            .put("elapsed_s", (end - startedAt) / 1000)
            .put("progress", token.progress).put("cancel_requested", cancelRequested)
            .put("result", result ?: JSONObject.NULL).put("error", error ?: JSONObject.NULL).put("reason", reason ?: JSONObject.NULL)
        cancelNote?.let { o.put("cancel_note", it) }
        if (withOutput) o.put("output", JSONArray(token.outputLines().takeLast(60)))
        return o
    }
}

/** What [OperationRegistry.runBounded] returns. */
sealed class Bounded {
    /** The work ended within the wait. [op] is set when it had been registered (it is already finished then). */
    class Finished(val result: JSONObject?, val error: Throwable?, val op: Operation?) : Bounded()
    /** The wait ran out: the work continues in the background as [op]. */
    class Running(val op: Operation) : Bounded()
}

/**
 * The service's list of long operations. One exclusive operation at a time; the HTTP layer never holds a request past its wait limit:
 * [runBounded] runs the work on its own thread and hands back either the result or the operation to poll.
 */
class OperationRegistry(private val onChange: () -> Unit = {}) {
    private val lock = Any()
    private val ops = LinkedHashMap<String, Operation>()
    private val current = ThreadLocal<OpToken?>()

    private fun newId() = UUID.randomUUID().toString().substring(0, 8)

    /** Registers a running operation. Throws [OperationBusyException] when it is exclusive and another exclusive one runs. */
    fun begin(kind: String, title: String, exclusive: Boolean, blocksLink: Boolean = false, token: OpToken = OpToken()): Operation {
        val op = synchronized(lock) {
            if (exclusive) activeExclusiveLocked()?.let { throw OperationBusyException(busyMessage(it, title), it.json(false)) }
            else if (ops.values.count { !it.exclusive && it.state == "running" } >= MAX_WATCHES) throw BusyException("at most $MAX_WATCHES waits and timers can run at once: cancel one first")
            Operation(newId(), kind, title, exclusive, blocksLink, token).also { ops[it.id] = it; token.op = it; trimLocked() }
        }
        onChange()
        return op
    }

    private fun trimLocked() {
        while (ops.size > MAX_KEPT) {
            val oldest = ops.values.firstOrNull { it.state != "running" } ?: return
            ops.remove(oldest.id)
        }
    }

    /** Ends [op] (once). */
    fun finish(op: Operation, state: String, result: JSONObject? = null, error: String? = null, reason: String? = null) {
        synchronized(lock) {
            if (op.state != "running") return
            op.result = result; op.error = error; op.reason = reason
            op.endedAt = System.currentTimeMillis(); op.state = state
        }
        op.finished.countDown(); op.wake()
        onChange()
    }

    /** Removes an operation that never really started (its command was refused before anything was sent). */
    fun discard(op: Operation) {
        synchronized(lock) { ops.remove(op.id); if (op.state == "running") { op.state = "failed"; op.endedAt = System.currentTimeMillis() } }
        op.finished.countDown(); op.wake()
        onChange()
    }

    fun get(id: String): Operation? = synchronized(lock) { ops[id] }
    fun activeExclusive(): Operation? = synchronized(lock) { activeExclusiveLocked() }
    private fun activeExclusiveLocked(): Operation? = ops.values.firstOrNull { it.exclusive && it.state == "running" }
    fun watches(): List<Operation> = synchronized(lock) { ops.values.filter { !it.exclusive && it.state == "running" } }
    fun running(): List<Operation> = synchronized(lock) { ops.values.filter { it.state == "running" } }
    fun recent(n: Int = 10): List<Operation> = synchronized(lock) { ops.values.toList().takeLast(n).reversed() }
    fun latest(): Operation? = synchronized(lock) { ops.values.lastOrNull() }

    /** True when an exclusive operation runs and the printer-io worker is stuck inside its firmware command. */
    fun linkBlocked(): Boolean = activeExclusive()?.blocksLink == true

    /**
     * Ends every running operation that is not a G-code batch with [reason] (the link was lost, the printer halted, klippy restarted).
     * A G-code batch ends by itself: its own command fails with the same cause.
     */
    fun failRunning(reason: String, includeWatches: Boolean = false, includeGcode: Boolean = false) {
        val victims = synchronized(lock) { ops.values.filter { it.state == "running" && (it.exclusive || includeWatches) && (includeGcode || it.kind != "gcode") && (it.kind != "timer") } }
        for (o in victims) finish(o, "failed", error = reason, reason = reason)
    }

    fun <T> runAs(token: OpToken, block: () -> T): T {
        val prev = current.get()
        current.set(token)
        try { return block() } finally { current.set(prev) }
    }

    fun ownedByCaller(op: Operation): Boolean = current.get() === op.token

    fun busyMessage(op: Operation, wanted: String): String {
        val el = (System.currentTimeMillis() - op.startedAt) / 1000
        val how = when {
            op.kind == "gcode" -> "It is a firmware command: it cannot be interrupted and ends by itself (cancel_operation marks it cancelled and switches the heaters off when it returns; send_gcode M112 with confirm is the emergency stop)."
            else -> "cancel_operation job_id=${op.id} stops it (a heat hold switches the heaters off)."
        }
        return "refused: ${op.title} (operation ${op.id}, running for $el s) owns the printer, so '$wanted' was not sent. get_status shows it under `operation`; get_operation job_id=${op.id} gives its progress. $how"
    }

    /**
     * Runs [body] on its own thread and waits at most [waitMs]. Finished in time: the result (or the exception it ended with). Not finished: the
     * work keeps running and is returned as a registered [Operation] to poll with get_operation. With [registerAtStart] (a command known to be slow) the
     * operation exists from the first moment, so other callers are refused at once and a second start fails with [OperationBusyException].
     * [onThreadStart] / [onThreadEnd] let the caller wire up the live output tap.
     */
    fun runBounded(kind: String, title: String, registerAtStart: Boolean, blocksLink: Boolean, waitMs: Long,
                   discard: (JSONObject?, Throwable?) -> Boolean = { _, _ -> false },
                   onThreadStart: (OpToken) -> Unit = {}, onThreadEnd: (OpToken) -> Unit = {},
                   body: (OpToken) -> JSONObject): Bounded {
        val token = OpToken()
        if (registerAtStart) begin(kind, title, true, blocksLink, token)
        val box = AtomicReference<Pair<JSONObject?, Throwable?>?>(null)
        val latch = CountDownLatch(1)
        Thread({
            runAs(token) {
                onThreadStart(token)
                val outcome: Pair<JSONObject?, Throwable?> = try { body(token) to null } catch (t: Throwable) { null to t }
                try { onThreadEnd(token) } catch (_: Throwable) {}
                val op = synchronized(lock) { box.set(outcome); token.op }
                if (op != null) {
                    val (r, t) = outcome
                    when {
                        discard(r, t) -> discard(op)
                        op.cancelRequested -> finish(op, "cancelled", r, t?.message, "cancel was requested; the firmware command had already started and ran to its end")
                        t != null -> finish(op, "failed", null, t.message ?: t.javaClass.simpleName, t.message)
                        r != null && !r.optBoolean("ok", true) -> {
                            val why = r.optString("error").ifEmpty { firstFailure(r) ?: r.optString("reason").ifEmpty { "failed" } }
                            finish(op, "failed", r, why, why)
                        }
                        else -> finish(op, "done", r)
                    }
                }
                latch.countDown()
            }
        }, "op-$kind").apply { isDaemon = true; start() }
        if (latch.await(waitMs, TimeUnit.MILLISECONDS)) {
            val (r, t) = box.get()!!
            return Bounded.Finished(r, t, token.op)
        }
        // not done: adopt it (unless it is registered already, or finished while we looked)
        val adopted: Operation? = synchronized(lock) {
            if (box.get() != null) null
            else token.op ?: Operation(newId(), kind, title, true, blocksLink, token).also { ops[it.id] = it; token.op = it; trimLocked() }
        }
        if (adopted == null) { val (r, t) = box.get()!!; return Bounded.Finished(r, t, token.op) }
        onChange()
        return Bounded.Running(adopted)
    }

    companion object {
        const val MAX_KEPT = 30
        const val MAX_WATCHES = 10
    }
}

/**
 * Which G-code takes long enough to outlive an HTTP request. Both dialects: the Marlin words and the Klipper ones are in one table because the
 * app speaks Marlin's G-code to klippy, and a Klipper board can be sent either. Anything else that happens to run past the wait limit is adopted
 * as an operation while it runs ([OperationRegistry.runBounded]), so this list only decides which commands are registered, and refuse other callers, from the first moment.
 */
object SlowCommands {
    /** Waits for the firmware on both: homing, heat waits, waiting for the queue to drain, dwell. */
    private val BOTH = setOf("G28", "M109", "M190", "M400", "G4", "M116")
    /** Marlin: mesh probing, PID autotune, probe repeatability, gantry levelling, M303. */
    private val MARLIN = setOf("G29", "G30", "G32", "G33", "G34", "M303", "M48", "M600")
    /** Klipper: its own probing, calibration and waiting commands (a PROBE is a few seconds on a BLTouch: it deploys, descends slowly, stows). The commands that need `SAVE_CONFIG` afterwards are slow themselves. */
    private val KLIPPER = setOf("BED_MESH_CALIBRATE", "PID_CALIBRATE", "PROBE", "PROBE_ACCURACY", "PROBE_CALIBRATE", "Z_TILT_ADJUST", "QUAD_GANTRY_LEVEL",
        "SCREWS_TILT_CALCULATE", "TEMPERATURE_WAIT", "BED_SCREWS_ADJUST", "MANUAL_PROBE", "DELTA_CALIBRATE", "CALIBRATE_Z", "AXIS_TWIST_COMPENSATION_CALIBRATE")

    fun isSlow(word: String): Boolean { val w = word.uppercase(); return w in BOTH || w in MARLIN || w in KLIPPER }
}


/** The error of the first command that failed in a send_gcode style result ({data: {results: [{ok, error}]}}), or null. */
internal fun firstFailure(r: org.json.JSONObject): String? {
    val arr = r.optJSONObject("data")?.optJSONArray("results") ?: return null
    for (i in 0 until arr.length()) {
        val x = arr.optJSONObject(i) ?: continue
        if (!x.optBoolean("ok", true)) return x.optString("error").ifEmpty { null }
    }
    return null
}
