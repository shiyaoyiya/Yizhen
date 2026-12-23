package com.yizhen.frame.util

import android.util.Log

/** 性能计时日志，统一 tag 便于用 adb logcat -s YizhenPerf 对比优化前后耗时。 */
object PerfLog {
    const val TAG = "YizhenPerf"

    fun i(message: String) {
        try {
            Log.i(TAG, message)
        } catch (_: Throwable) {
        }
    }

    fun msSince(startNanos: Long): Long = (System.nanoTime() - startNanos) / 1_000_000L
}