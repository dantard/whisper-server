package com.kneadingcat.whisperserver

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class WhisperSmokeTest {
    @Test
    fun transcribesOverBinder() {
        val text = transcribe(null).single()
        assertTrue(text, text.contains("ask not what your country", ignoreCase = true))
    }

    @Test
    fun comparesAllModelsOnTheSameAudio() {
        val text = transcribe(IWhisperService.MODEL_ALL).single()
        val results = text.split("\n\n")
        val models = listOf("Base FP16", "Base Q5_1", "Tiny Q5_1", "Small Q5_1")
        assertTrue(text, results.size == models.size)
        models.zip(results).forEach { (model, result) ->
            assertTrue(text, result.startsWith("$model ("))
        }
        assertTrue(text, results.all { it.contains("ask not what your country", ignoreCase = true) })
        android.util.Log.i("WhisperSmokeTest", results.joinToString { it.lineSequence().first() })
    }

    @Test
    fun repeatsTranscriptionOnTheSameBinding() {
        val results = transcribe(IWhisperService.MODEL_TINY_Q5, IWhisperService.MODEL_TINY_Q5)
        assertTrue(results[0], results[0].contains("ask not what your country", ignoreCase = true))
        assertTrue(results[1], results[1] == results[0])
    }

    @Test
    fun transcribesSpanishWithAnExplicitLanguage() {
        val results = transcribe(
            IWhisperService.MODEL_BASE_Q5, IWhisperService.MODEL_BASE_Q5,
            IWhisperService.MODEL_BASE_Q5,
            asset = "whisper-spanish.wav",
            languages = listOf(
                IWhisperService.LANGUAGE_SPANISH, IWhisperService.LANGUAGE_AUTO,
                IWhisperService.LANGUAGE_SPANISH
            )
        )
        results.forEach { text ->
            assertTrue(text, text.contains("Buenos días", ignoreCase = true))
            assertTrue(text, text.contains("de voz en español", ignoreCase = true))
        }
    }

    private fun transcribe(
        vararg models: Int?,
        asset: String = "whisper-smoke.wav",
        languages: List<Int> = emptyList()
    ): List<String> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val audio = File.createTempFile("whisper-smoke", ".wav", context.cacheDir)
        instrumentation.context.assets.open(asset).use { source ->
            audio.outputStream().use { destination -> source.copyTo(destination) }
        }
        val service = CompletableFuture<IWhisperService>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                service.complete(IWhisperService.Stub.asInterface(binder))
            }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        assertTrue(context.bindService(Intent(context, WhisperService::class.java), connection,
            Context.BIND_AUTO_CREATE))
        try {
            return models.mapIndexed { index, model ->
                transcribeFile(service.get(20, TimeUnit.SECONDS), audio, model, languages.getOrNull(index))
            }
        } finally {
            context.unbindService(connection)
            audio.delete()
        }
    }

    private fun transcribeFile(
        target: IWhisperService, audio: File, model: Int?, language: Int?
    ): String {
        val transcript = CompletableFuture<String>()
        val callback = object : IWhisperCallback.Stub() {
            override fun onSuccess(jobId: Long, text: String) {
                transcript.complete(text)
            }
            override fun onFailure(jobId: Long, message: String?) {
                transcript.completeExceptionally(AssertionError(message))
            }
        }
        val id = ParcelFileDescriptor.open(audio, ParcelFileDescriptor.MODE_READ_ONLY).use {
            when {
                model == null -> target.transcribe(it, callback)
                language == null -> target.transcribeWithModel(it, model, callback)
                else -> target.transcribeWithLanguage(it, model, language, callback)
            }
        }
        assertTrue(id > 0)
        return transcript.get(120, TimeUnit.SECONDS)
    }
}
