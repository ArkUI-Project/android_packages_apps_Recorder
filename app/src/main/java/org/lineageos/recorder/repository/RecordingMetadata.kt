/*
 * SPDX-FileCopyrightText: 2026 The ArkUI Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.recorder.repository

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

data class RecordingMark(val timeMs: Long, val photo: String? = null)

/** Private sidecar data. Audio stays in MediaStore and can be shared independently. */
data class RecordingMetadata(
    var source: Int = 1,
    var durationMs: Long = 0,
    var sampleMs: Long = 100,
    val amplitudes: MutableList<Int> = mutableListOf(),
    val marks: MutableList<RecordingMark> = mutableListOf(),
    var notes: String = "",
    var transcript: String = "",
) {
    fun addAmplitude(timeMs: Long, amplitude: Int) {
        durationMs = timeMs
        // Resample before filling any missed time slots (for example after a delayed tick).
        while (timeMs / sampleMs >= 18000) {
            val compact = amplitudes.chunked(2).map { it.maxOrNull() ?: 0 }
            amplitudes.clear()
            amplitudes.addAll(compact)
            sampleMs *= 2
        }
        val index = (timeMs / sampleMs).toInt()
        while (index >= amplitudes.size) amplitudes.add(0)
        amplitudes[index] = maxOf(amplitudes[index], amplitude)
        // Bound memory even for an all-day recording, retaining peaks when resampling.
        if (amplitudes.size >= 18000) {
            val compact = amplitudes.chunked(2).map { it.maxOrNull() ?: 0 }
            amplitudes.clear()
            amplitudes.addAll(compact)
            sampleMs *= 2
        }
    }

    fun json() = JSONObject().apply {
        put("source", source)
        put("duration", durationMs)
        put("sampleMs", sampleMs)
        put("amplitudes", JSONArray(amplitudes))
        put("marks", JSONArray().apply {
            marks.forEach { put(JSONObject().put("time", it.timeMs).put("photo", it.photo)) }
        })
        put("notes", notes)
        put("transcript", transcript)
    }.toString()

    companion object {
        private val writes = java.util.concurrent.Executors.newSingleThreadExecutor()

        fun saveAsync(context: Context, uri: Uri, data: RecordingMetadata) {
            // Elements are immutable. Serialize the snapshot on the writer thread.
            val snapshot = data.copy(amplitudes = ArrayList(data.amplitudes), marks = ArrayList(data.marks))
            val app = context.applicationContext
            writes.execute {
                runCatching { save(app, uri, snapshot) }
                    .onFailure { android.util.Log.e("RecordingMetadata", "Failed to save annotations", it) }
            }
        }
        fun parse(text: String): RecordingMetadata = runCatching {
            val json = JSONObject(text)
            RecordingMetadata(
                source = json.optInt("source", 1),
                durationMs = json.optLong("duration"),
                sampleMs = json.optLong("sampleMs", 100).coerceAtLeast(1),
                notes = json.optString("notes"),
                transcript = json.optString("transcript"),
            ).apply {
                json.optJSONArray("amplitudes")?.let { values ->
                    for (i in 0 until values.length()) amplitudes.add(values.optInt(i))
                }
                json.optJSONArray("marks")?.let { values ->
                    for (i in 0 until values.length()) {
                        val mark = values.getJSONObject(i)
                        marks.add(RecordingMark(mark.getLong("time"),
                            if (mark.isNull("photo")) null else mark.getString("photo")))
                    }
                }
            }
        }.getOrDefault(RecordingMetadata())

        private fun file(context: Context, uri: Uri, canonical: Boolean = true): File {
            // MediaStore insert returns external_primary; library queries use its external alias.
            val name = if (canonical) uri.toString().replace("content://media/external_primary/",
                "content://media/external/") else uri.toString()
            val key = MessageDigest.getInstance("SHA-256").digest(name.toByteArray())
                .joinToString("") { "%02x".format(it) }
            return File(context.filesDir, "recording_metadata/$key.json")
        }

        private fun legacyFile(context: Context, uri: Uri) = file(context,
            Uri.parse(uri.toString().replace("content://media/external/", "content://media/external_primary/")), false)

        // AtomicFile.openRead may remove a pending .new file. Share the writer's
        // lock so a category refresh cannot discard an in-flight annotation edit.
        @Synchronized fun read(context: Context, uri: Uri): RecordingMetadata {
            for (candidate in listOf(file(context, uri), legacyFile(context, uri))) {
                runCatching {
                    parse(AtomicFile(candidate).openRead().bufferedReader().use { it.readText() })
                }.getOrNull()?.let { return it }
            }
            return RecordingMetadata()
        }

        @Synchronized fun save(context: Context, uri: Uri, data: RecordingMetadata) {
            val destination = file(context, uri)
            destination.parentFile!!.mkdirs()
            val atomic = AtomicFile(destination)
            val stream = atomic.startWrite()
            try {
                stream.write(data.json().toByteArray())
                atomic.finishWrite(stream)
                legacyFile(context, uri).takeIf { it != destination }?.delete()
            } catch (e: Exception) {
                atomic.failWrite(stream)
                throw e
            }
        }

        fun delete(context: Context, uri: Uri) {
            val app = context.applicationContext
            writes.submit {
                read(app, uri).marks.mapNotNull { it.photo }.forEach {
                    File(app.filesDir, "recording_photos/${File(it).name}").delete()
                }
                AtomicFile(file(app, uri)).delete()
                AtomicFile(legacyFile(app, uri)).delete()
            }.get()
        }
    }
}
