package com.hujiayucc.hook.ui.dashboard

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.graphics.ColorUtils
import androidx.core.view.allViews
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import androidx.lifecycle.ViewModelProvider
import com.google.android.material.R.attr
import com.hujiayucc.hook.BuildConfig
import com.hujiayucc.hook.R
import com.hujiayucc.hook.autoskip.AccessFixture
import com.hujiayucc.hook.data.Item
import com.hujiayucc.hook.ui.activity.MainActivity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.Shadows.shadowOf
import java.io.File

internal fun View.captureDashboard(name: String, heightDp: Int? = null) {
    val w = context.dp(resources.configuration.screenWidthDp)
    layoutDirection = resources.configuration.layoutDirection
    measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
        if (heightDp == null) View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        else View.MeasureSpec.makeMeasureSpec(context.dp(heightDp), View.MeasureSpec.EXACTLY))
    layout(0, 0, w, measuredHeight)
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.drawColor(color(attr.colorSurface))
    draw(canvas)
    System.getenv("FKAD_PROFILE_PREVIEW")?.let { path ->
        File("$path-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
