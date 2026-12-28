package io.github.theaeltra.lacecode.editor

import android.app.Application
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Keeps the text of the test screen while the activity is recreated. */
internal class EditorTestViewModel(application: Application) : AndroidViewModel(application) {
    var sample by mutableStateOf(EditorSample.Large)
        private set
    var document by mutableStateOf<EditorDocument?>(null)
        private set
    var openMs by mutableStateOf(0L)
        private set
    var measurement by mutableStateOf<EditorMeasurement?>(null)
    var wrap by mutableStateOf(true)

    private var opening: Job? = null

    fun openFirst() {
        if (document == null && opening?.isActive != true) open(sample)
    }

    fun open(next: EditorSample) {
        close()
        sample = next
        opening = viewModelScope.launch {
            val content = withContext(Dispatchers.IO) { read(next) }
            val start = SystemClock.elapsedRealtime()
            // Not cancelled halfway, so that a document is never left open.
            var opened: EditorDocument? = null
            try {
                withContext(NonCancellable + Dispatchers.Default) {
                    opened = EditorDocument.open(content, next.fileName)
                }
                ensureActive()
            } catch (cancelled: CancellationException) {
                opened?.close()
                throw cancelled
            }
            openMs = SystemClock.elapsedRealtime() - start
            document = opened
        }
    }

    private fun read(sample: EditorSample): ByteArray =
        if (sample == EditorSample.Large) {
            largeRust().toByteArray()
        } else {
            getApplication<Application>().assets.open("samples/${sample.fileName}").use { it.readBytes() }
        }

    fun close() {
        opening?.cancel()
        opening = null
        measurement = null
        document?.close()
        document = null
    }

    override fun onCleared() = close()
}
