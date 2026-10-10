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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import java.util.Locale

/** Injects this recording's decoded audio into an installed on-device recognizer. */
object OfflineTranscriber {
    suspend fun transcribe(context: Context, uri: Uri): String {
        val pipe = ParcelFileDescriptor.createPipe()
        val output = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
        val completed = CompletableDeferred<String>()
        val ready = CompletableDeferred<Unit>()
        val segments = mutableListOf<String>()
        var recognizer: SpeechRecognizer? = null
        // A pipe write can block inside native IO. Close it as soon as the user cancels,
        // independently of the decoder coroutine reaching its next suspension point.
        val cancellationWatcher = CoroutineScope(currentCoroutineContext()).launch(Dispatchers.Main) {
            try { awaitCancellation() } finally {
                runCatching { output.close() }
                runCatching { pipe[0].close() }
            }
        }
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
                            runCatching { output.close() }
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
                AudioDecoder.decode(context, uri, onFormat = { sampleRate, channels ->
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
                                    recognizer?.startListening(intent)
                                }
                                override fun onError(error: Int) {
                                    ready.completeExceptionally(IllegalStateException("Unsupported recognition $error"))
                                }
                            })
                    }
                    withTimeout(15000) { ready.await() }
                }) { buffer, _ ->
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    output.write(bytes)
                }
                output.close()
            }
            return withTimeout(30000) { completed.await() }
        } finally {
            cancellationWatcher.cancel()
            runCatching { output.close() }
            runCatching { pipe[0].close() }
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) { recognizer?.destroy() }
        }
    }
}
