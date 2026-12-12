/*
 * SPDX-FileCopyrightText: 2026 The ArkUI Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.recorder.utils

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.Locale

/** Injects this recording's decoded audio into an installed on-device recognizer. */
object OfflineTranscriber {
    suspend fun transcribe(context: Context, uri: Uri): String {
        val pipe = ParcelFileDescriptor.createPipe()
        val output = pipe[1]
        val completed = CompletableDeferred<String>()
        val ready = CompletableDeferred<Unit>()
        val segments = mutableListOf<String>()
        var recognizer: SpeechRecognizer? = null
        try {
            withContext(Dispatchers.Main) {
                check(SpeechRecognizer.isOnDeviceRecognitionAvailable(context))
                recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context).apply {
                    setRecognitionListener(object : RecognitionListener {
                        override fun onReadyForSpeech(params: Bundle?) { ready.complete(Unit) }
                        override fun onBeginningOfSpeech() { }
                        override fun onRmsChanged(rmsdB: Float) { }
                        override fun onBufferReceived(buffer: ByteArray?) { }
                        override fun onEndOfSpeech() { }
                        override fun onError(error: Int) {
                            val failure = IllegalStateException("Recognition error $error")
                            ready.completeExceptionally(failure)
                            completed.completeExceptionally(failure)
                        }
                        override fun onResults(results: Bundle?) {
                            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                            if (!text.isNullOrBlank()) segments.add(text)
                            completed.complete(segments.joinToString("\n"))
                        }
                        override fun onSegmentResults(results: Bundle) {
                            results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                                ?.takeIf { it.isNotBlank() }?.let(segments::add)
                        }
                        override fun onEndOfSegmentedSession() { completed.complete(segments.joinToString("\n")) }
                        override fun onPartialResults(partialResults: Bundle?) { }
                        override fun onEvent(eventType: Int, params: Bundle?) { }
                    })
                }
            }
            withContext(Dispatchers.IO) {
                // A recognizer may stop reading without closing its copy of the pipe.
                // Non-blocking writes keep cancellation and the timeout effective.
                val fd = output.fileDescriptor
                val flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0)
                Os.fcntlInt(fd, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
                AudioDecoder.decode(context, uri, finished = { completed.isCompleted }, onFormat = { sampleRate, channels ->
                    withContext(Dispatchers.Main) {
                        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, channels)
                            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, sampleRate)
                            .putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
                        recognizer!!.checkRecognitionSupport(intent, context.mainExecutor,
                            object : RecognitionSupportCallback {
                                override fun onSupportResult(support: RecognitionSupport) {
                                    if (!ready.isCompleted) {
                                        runCatching { recognizer?.startListening(intent) }
                                            .onFailure { ready.completeExceptionally(it) }
                                    }
                                }
                                override fun onError(error: Int) {
                                    ready.completeExceptionally(IllegalStateException("Unsupported recognition $error"))
                                }
                            })
                    }
                    withTimeout(15000) { ready.await() }
                }) { buffer, _ ->
                    withTimeout(30_000) {
                        while (buffer.hasRemaining() && !completed.isCompleted) {
                            try {
                                if (Os.write(fd, buffer) == 0) delay(10)
                            } catch (error: ErrnoException) {
                                if (error.errno != OsConstants.EAGAIN) throw error
                                delay(10)
                            }
                        }
                    }
                }
                output.close()
            }
            return withTimeout(30000) { completed.await() }
        } finally {
            runCatching { output.close() }
            runCatching { pipe[0].close() }
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                ready.cancel()
                recognizer?.destroy()
                recognizer = null
            }
        }
    }
}
