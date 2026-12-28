package io.github.theaeltra.lacecode.editor

import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.FrameMetrics
import android.view.Window

/** Collects what Android reports about the frames of a window. */
internal class FrameMeter(private val window: Window) : AutoCloseable {
    private val thread = HandlerThread("lace-frames").apply { start() }
    private val times = ArrayList<Long>()
    private var missed = 0

    private val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
        if (metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) != 1L) {
            val time = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            synchronized(times) {
                times += time
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && time > metrics.getMetric(FrameMetrics.DEADLINE)) {
                    missed++
                }
            }
        }
    }

    init {
        window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper))
    }

    /** The frames since the last call. */
    fun take(): FrameStats = synchronized(times) {
        val stats = FrameStats.of(times, missed.takeIf { Build.VERSION.SDK_INT >= Build.VERSION_CODES.S })
        times.clear()
        missed = 0
        stats
    }

    override fun close() {
        window.removeOnFrameMetricsAvailableListener(listener)
        thread.quitSafely()
    }
}
