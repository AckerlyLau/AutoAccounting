package net.ankio.auto.ui.screen.agent

import androidx.compose.runtime.rememberUpdatedState

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import net.ankio.auto.R
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton

/** 语音只填入输入框。用户检查后再点发送。 */
@Composable
internal fun VoiceInput(enabled: Boolean, onResult: (String) -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestResult by rememberUpdatedState(onResult)
    var pendingListen by remember { mutableStateOf(false) }
    var recognizer by remember { mutableStateOf<SpeechRecognizer?>(null) }

    fun release() {
        val old = recognizer
        recognizer = null
        runCatching { old?.destroy() }
    }
    fun failed() {
        release()
        ToastUtils.warn(R.string.agent_voice_error)
    }
    fun listen() {
        if (!enabled || recognizer != null || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        try {
            val engine = SpeechRecognizer.createSpeechRecognizer(context)
            recognizer = engine
            engine.setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    if (recognizer !== engine) return
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    release()
                    if (text.isNullOrBlank()) failed() else latestResult(text)
                }
                override fun onError(error: Int) { if (recognizer === engine) failed() }
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            engine.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            })
        } catch (_: Exception) { failed() }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        pendingListen = it && enabled && !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        if (!it) failed() else if (!pendingListen) listen()
    }
    DisposableEffect(lifecycle, enabled) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START, Lifecycle.Event.ON_RESUME -> if (pendingListen) {
                    pendingListen = false
                    listen()
                }
                Lifecycle.Event.ON_STOP -> release()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { pendingListen = false; lifecycle.removeObserver(observer); release() }
    }
    ThemeIconButton({
        try {
            when {
                recognizer != null -> release()
                !SpeechRecognizer.isRecognitionAvailable(context) -> failed()
                context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED -> listen()
                else -> permission.launch(Manifest.permission.RECORD_AUDIO)
            }
        } catch (_: Exception) { failed() }
    }, Modifier.testTag("agent:voice"), enabled) {
        ThemeIcon(R.drawable.ic_agent_mic, stringResource(if (recognizer == null) R.string.agent_voice else R.string.agent_listening),
            tint = if (recognizer == null) AnkioTheme.colorScheme.primary else AnkioTheme.colorScheme.error)
    }
}
