package io.manoe.agent.core.diagnostics

import io.manoe.agent.core.device.TouchStroke
import io.manoe.agent.core.device.policy.Frame
import io.manoe.agent.core.device.policy.ReviewTarget
import io.manoe.agent.core.device.policy.WindowGeometry
import io.manoe.agent.core.device.policy.windowTypeName
import io.manoe.agent.core.device.vision.Box
import io.manoe.agent.core.json.JArr
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.JsonCodec
import io.manoe.agent.core.json.jArr
import io.manoe.agent.core.json.jObj
import io.manoe.agent.core.task.TaskRecord
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal data class HudPassThroughDebug(
    val enabled: Boolean,
    val visible: Boolean,
    val attached: Boolean,
    val lpRect: Box? = null,
    val screenRect: Box? = null,
    val intersected: Boolean = false,
    val action: String = "none", // "none" | "moved" | "hidden" | "failed"
    val movedTo: Pair<Int, Int>? = null,
    val waitMs: Long = 0L
) {
    fun toJson(): JObj = jObj(
        "enabled" to enabled,
        "visible" to visible,
        "attached" to attached,
        "intersected" to intersected,
        "action" to action,
        "wait_ms" to waitMs
    ).also { obj ->
        lpRect?.let { obj.put("lp_rect", it.toJsonArray()) }
        screenRect?.let { obj.put("screen_rect", it.toJsonArray()) }
        movedTo?.let { obj.put("moved_to", jArr(it.first, it.second)) }
    }
}

internal data class GestureDebugEvent(
    val timestampMs: Long,
    val op: String,
    val pkg: String,
    val width: Int,
    val height: Int,
    val rotation: Int,
    val surfaceBounds: Box?,
    val imeBounds: Box?,
    val gestureRect: Box?,
    val hud: HudPassThroughDebug?,
    val strokes: List<TouchStroke>,
    val result: String, // "completed" | "cancelled" | "dispatch_failed" | "rejected" | "error"
    val errorCode: String = "",
    val errorDetail: String = "",
    val totalMs: Long = 0L
) {
    fun toJson(): JObj {
        val strokeArr = JArr()
        for (s in strokes) {
            val st = jObj(
                "x" to s.x,
                "y" to s.y,
                "end_x" to s.endX,
                "end_y" to s.endY,
                "duration_ms" to s.duration,
                "start_ms" to s.start,
                "hold_ms" to s.holdMs
            )
            s.slowTail()?.let { tail ->
                st.put(
                    "slow_tail",
                    jObj(
                        "x" to tail.x,
                        "y" to tail.y,
                        "end_x" to tail.endX,
                        "end_y" to tail.endY,
                        "duration_ms" to tail.duration
                    )
                )
            }
            strokeArr.add(st)
        }
        return jObj(
            "timestamp_ms" to timestampMs,
            "op" to op,
            "screen" to jObj(
                "package" to pkg,
                "width" to width,
                "height" to height,
                "rotation" to rotation
            ),
            "strokes" to strokeArr,
            "result" to result,
            "total_ms" to totalMs
        ).also { obj ->
            surfaceBounds?.let { obj.put("surface_bounds", it.toJsonArray()) }
            imeBounds?.let { obj.put("ime_bounds", it.toJsonArray()) }
            gestureRect?.let { obj.put("gesture_rect", it.toJsonArray()) }
            hud?.let { obj.put("hud", it.toJson()) }
            if (errorCode.isNotEmpty()) obj.put("error_code", errorCode)
            if (errorDetail.isNotEmpty()) obj.put("error_detail", errorDetail)
        }
    }
}

internal data class DebugBundleStats(
    val fileName: String,
    val bytesWritten: Long,
    val frameCount: Int,
    val rawEventCount: Int,
    val gestureCount: Int
)

internal class DebugTraceStore(
    private val rootDir: File,
    private val maxBundles: Int = 10,
    private val maxFramesPerTask: Int = 200
) {
    private val lock = Any()
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "manoe-debug-trace").apply { isDaemon = true }
    }

    private fun safeTaskDir(taskId: String): File {
        val safe = taskId.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(48).ifEmpty { "task" }
        return File(rootDir, safe)
    }

    private fun flushIo() {
        runCatching { ioExecutor.submit {}.get() }
    }

    fun startSession(taskId: String, stepOffset: Int = 0): DebugTraceSession {
        flushIo()
        synchronized(lock) {
            rootDir.mkdirs()
            val dir = safeTaskDir(taskId)
            dir.mkdirs()
            val framesDir = File(dir, "frames").apply { mkdirs() }
            val existingFrames = framesDir.listFiles()?.size ?: 0
            trimOldBundlesLocked(keepId = dir.name)
            return DebugTraceSession(this, dir, stepOffset, AtomicInteger(existingFrames))
        }
    }

    fun deleteAll(ids: Set<String>) {
        ioExecutor.execute {
            synchronized(lock) {
                for (id in ids) runCatching { safeTaskDir(id).deleteRecursively() }
            }
        }
    }

    private fun trimOldBundlesLocked(keepId: String) {
        val dirs = rootDir.listFiles()?.filter { it.isDirectory } ?: return
        if (dirs.size <= maxBundles) return
        val victims = dirs
            .filter { it.name != keepId }
            .sortedBy { it.lastModified() }
            .take((dirs.size - maxBundles).coerceAtLeast(0))
        for (v in victims) {
            runCatching { v.deleteRecursively() }
        }
    }

    internal fun appendEvent(dir: File, event: JObj) {
        val line = JsonCodec.stringify(event) + "\n"
        ioExecutor.execute {
            synchronized(lock) {
                runCatching {
                    dir.mkdirs()
                    File(dir, "events.jsonl").appendText(line, Charsets.UTF_8)
                    dir.setLastModified(System.currentTimeMillis())
                }
            }
        }
    }

    private fun decodedBase64Size(b64: String): Int {
        val len = b64.length
        if (len < 4) return 0
        val pad = if (b64[len - 1] == '=') (if (b64[len - 2] == '=') 2 else 1) else 0
        return (len / 4) * 3 - pad
    }

    internal fun saveFrame(
        dir: File,
        frameCounter: AtomicInteger,
        step: Int,
        seq: Int,
        toolName: String,
        mime: String,
        dataBase64: String
    ): Pair<String, Int>? {
        if (dataBase64.isBlank()) return null
        val index = frameCounter.getAndIncrement()
        if (index >= maxFramesPerTask) {
            frameCounter.decrementAndGet()
            return null
        }
        val ext = when {
            mime.contains("png", ignoreCase = true) -> "png"
            mime.contains("webp", ignoreCase = true) -> "webp"
            else -> "jpg"
        }
        val safeTool = toolName.filter { it.isLetterOrDigit() || it == '_' }.take(24).ifEmpty { "frame" }
        val fileName = "step%03d_%02d_%s.%s".format(Locale.US, step.coerceAtLeast(0), seq.coerceAtLeast(1), safeTool, ext)
        val estimatedBytes = decodedBase64Size(dataBase64)
        ioExecutor.execute {
            synchronized(lock) {
                runCatching {
                    val framesDir = File(dir, "frames")
                    framesDir.mkdirs()
                    val bytes = Base64.getDecoder().decode(dataBase64)
                    var target = File(framesDir, fileName)
                    var suffix = 2
                    while (target.exists() && suffix < 100) {
                        val alt = "step%03d_%02d_%s_%d.%s".format(Locale.US, step.coerceAtLeast(0), seq.coerceAtLeast(1), safeTool, suffix++, ext)
                        target = File(framesDir, alt)
                    }
                    target.writeBytes(bytes)
                    dir.setLastModified(System.currentTimeMillis())
                }
            }
        }
        return ("frames/$fileName") to estimatedBytes
    }

    fun suggestedZipName(record: TaskRecord, nowMs: Long = System.currentTimeMillis()): String {
        val fmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
        val ts = fmt.format(Date(if (record.sortTimeMs > 0L) record.sortTimeMs else nowMs))
        val safeId = record.id.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(24).ifEmpty { "trace" }
        return "manoe-debug-$ts-$safeId.zip"
    }

    fun writeZipBundle(
        record: TaskRecord,
        env: DebugTraceEnv,
        output: OutputStream,
        exportedAtMs: Long = System.currentTimeMillis()
    ): DebugBundleStats {
        flushIo()
        val dir = safeTaskDir(record.id)
        val rawEvents = JArr()
        val gestures = JArr()
        val frameFiles = ArrayList<File>()

        synchronized(lock) {
            val eventsFile = File(dir, "events.jsonl")
            if (eventsFile.isFile) {
                runCatching {
                    eventsFile.forEachLine(Charsets.UTF_8) { line ->
                        val trimmed = line.trim()
                        if (trimmed.isEmpty()) return@forEachLine
                        val obj = runCatching { JsonCodec.parseObject(trimmed) }.getOrNull() ?: return@forEachLine
                        if (obj.strOrNull("event") == "gesture") {
                            gestures.add(obj)
                        } else {
                            rawEvents.add(obj)
                        }
                    }
                }
            }
            val framesDir = File(dir, "frames")
            if (framesDir.isDirectory) {
                framesDir.listFiles()
                    ?.filter { it.isFile }
                    ?.sortedBy { it.name }
                    ?.let { frameFiles.addAll(it) }
            }
        }

        val traceObj = DebugTraceExporter.buildTrace(record, env, exportedAtMs, rawEvents)
        traceObj.put("schema_version", 2)
        traceObj.put("raw_trace_mode", "complete_untruncated")
        traceObj.objOrNull("summary")?.apply {
            put("raw_events_count", rawEvents.size)
            put("gestures_count", gestures.size)
            put("frames_count", frameFiles.size)
        }
        traceObj.put("raw_events", rawEvents)
        traceObj.put("gestures", gestures)
        val frameList = JArr()
        for (f in frameFiles) {
            frameList.add(jObj("file" to ("frames/" + f.name), "bytes" to f.length()))
        }
        traceObj.put("frames", frameList)

        val traceBytes = JsonCodec.prettyStringify(traceObj).toByteArray(Charsets.UTF_8)
        var totalBytes = 0L
        ZipOutputStream(output).use { zos ->
            zos.putNextEntry(ZipEntry("trace.json"))
            zos.write(traceBytes)
            zos.closeEntry()
            totalBytes += traceBytes.size

            for (frame in frameFiles) {
                val bytes = runCatching { frame.readBytes() }.getOrNull() ?: continue
                zos.putNextEntry(ZipEntry("frames/" + frame.name))
                zos.write(bytes)
                zos.closeEntry()
                totalBytes += bytes.size
            }
            zos.finish()
        }

        return DebugBundleStats(
            fileName = suggestedZipName(record, exportedAtMs),
            bytesWritten = totalBytes,
            frameCount = frameFiles.size,
            rawEventCount = rawEvents.size,
            gestureCount = gestures.size
        )
    }
}

private fun Frame.traceBounds() = jArr(left, top, right, bottom)

internal fun WindowGeometry.traceEvent(status: String) = jObj(
    "event" to "window_geometry", "status" to status, "package" to screen.pkg,
    "window_id" to id, "window_type" to windowTypeName(type),
    "window_bounds" to window.traceBounds(), "root_bounds" to root.traceBounds()
)

internal fun ReviewTarget.traceEvent(status: String, waitMs: Long? = null): JObj {
    val event = geometry?.traceEvent(status) ?: jObj("package" to screen.pkg, "status" to status)
    event.put("event", "window_review").put("reason", if (contentOnly) "node_content" else "window_overlap")
    if (!contentOnly) event.put("blocker_id", blockerId).put("blocker_type", windowTypeName(type))
        .put("blocker_bounds", frame.traceBounds()).put("blocker_package", owner)
    if (waitMs != null) event.put("wait_ms", waitMs)
    return event
}

internal class DebugTraceSession(
    private val store: DebugTraceStore,
    private val dir: File,
    private val stepOffset: Int,
    private val frameCounter: AtomicInteger
) {
    fun recordEvent(event: JObj) {
        val copy = event.copy()
        val rawStep = copy.intOrNull("step")
        if (rawStep != null && rawStep > 0 && stepOffset > 0) {
            copy.put("step", rawStep + stepOffset)
        }
        if (!copy.has("timestamp_ms")) {
            copy.put("timestamp_ms", System.currentTimeMillis())
        }
        store.appendEvent(dir, copy)
    }

    fun recordGesture(gesture: GestureDebugEvent) {
        val obj = gesture.toJson()
        obj.put("event", "gesture")
        store.appendEvent(dir, obj)
    }

    fun saveFrame(step: Int, seq: Int, toolName: String, mime: String, dataBase64: String): Pair<String, Int>? =
        store.saveFrame(dir, frameCounter, step + stepOffset, seq, toolName, mime, dataBase64)
}
