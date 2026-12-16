package com.hujiayucc.hook.hooker.util

import android.os.Handler
import android.os.Looper

internal object HookerRetryScheduler {
    private val main = Handler(Looper.getMainLooper())

    fun post(block: () -> Unit) {
        main.post(block)
    }

    fun postDelayed(delayMillis: Long, block: () -> Unit) {
        main.postDelayed(block, delayMillis)
    }
}
