package com.hujiayucc.hook.hooker.util

import android.content.Context
import androidx.core.net.toUri
import com.hujiayucc.hook.BuildConfig
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Never hold a View or wait for the stats process on the host UI thread. */
internal object Dismissals {
    private val sender = ThreadPoolExecutor(0, 1, 5, TimeUnit.SECONDS, SynchronousQueue(),
        ThreadPoolExecutor.DiscardPolicy())
    fun confirmed(context: Context) {
        val app = context.applicationContext ?: return
        sender.execute {
            runCatching {
                app.contentResolver.call("content://${BuildConfig.APPLICATION_ID}.counter".toUri(), "dismissed", null, null)
            }
        }
    }
}
