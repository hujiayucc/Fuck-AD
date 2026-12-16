package com.hujiayucc.hook.ui.activity

import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import android.graphics.Canvas
import android.graphics.Outline
import android.os.Bundle
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import com.hujiayucc.hook.R
import com.hujiayucc.hook.application.XYApplication
import io.github.libxposed.service.XposedService
import java.util.*

abstract class BaseActivity<T : Any> : AppCompatActivity(), XYApplication.ServiceStateListener {
    protected var service: XposedService? = null

    private val backAnimationInterpolator = DecelerateInterpolator()
    private var previousPagePreview: ImageView? = null
    private var backTargetOriginalClipToOutline: Boolean? = null
    private var backTargetOriginalOutlineProvider: ViewOutlineProvider? = null
    private var backTargetOriginalElevation: Float? = null
    private var backTargetOriginalTranslationZ: Float? = null
    private val backRoundedCornerProvider by lazy {
        object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val radius = BACK_CORNER_RADIUS_DP * resources.displayMetrics.density
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
    }
    private var backGestureInProgress = false
    private var backActionRunning = false
    private var backSwipeDirection = 1f
    private var backGestureProgress = 0f

    private var searchBackCallback: OnBackPressedCallback? = null
    private val pageBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackStarted(backEvent: BackEventCompat) {
            if (backActionRunning) return
            backGestureInProgress = true
            backSwipeDirection = if (backEvent.swipeEdge == BackEventCompat.EDGE_RIGHT) -1f else 1f
            ensurePreviousPagePreview()
            previousPagePreview?.animate()?.cancel()
            applyBackAnimation(backEvent.progress)
        }

        override fun handleOnBackProgressed(backEvent: BackEventCompat) {
            if (backGestureInProgress && !backActionRunning) applyBackAnimation(backEvent.progress)
        }

        override fun handleOnBackCancelled() {
            if (!backGestureInProgress || backActionRunning) return
            backGestureInProgress = false
            resetBackAnimation()
        }

        override fun handleOnBackPressed() {
            if (backActionRunning) return
            backActionRunning = true
            if (backGestureInProgress) {
                runBackCommitAnimation(::finishBackNavigation)
            } else {
                runBackPressAnimation { runBackCommitAnimation(::finishBackNavigation) }
            }
        }
    }

    private val configChangeListener = object : ComponentCallbacks2 {
        override fun onConfigurationChanged(newConfig: Configuration) {
            if (newConfig.locales[0] != Locale.getDefault()) {
                handleLanguageChange()
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onLowMemory() {
            clearPreviousPageBitmaps()
        }

        override fun onTrimMemory(level: Int) {
            if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
            ) {
                clearPreviousPageBitmaps()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 快捷方式和通知可直接启动子页。此时还需将系统记录的半透明窗口切换为不透明。
        val standalonePage = this !is MainActivity && isTaskRoot
        if (standalonePage) setTheme(R.style.Theme_XYHook_TaskRoot)
        delegate.onCreate(savedInstanceState)
        super.onCreate(savedInstanceState)
        if (standalonePage) setTranslucent(false)
        application.registerComponentCallbacks(configChangeListener)

        onBackPressedDispatcher.addCallback(this, pageBackCallback)
    }

    override fun onStart() {
        super.onStart()
        XYApplication.addServiceStateListener(this, true)
    }

    override fun onResume() {
        super.onResume()
        // 栈底没有上一页，禁用回调才能让系统预览桌面或上一个任务。
        pageBackCallback.isEnabled = !isTaskRoot
        RecentTaskController.applyConfiguredState(this)
    }

    override fun onStop() {
        XYApplication.removeServiceStateListener(this)
        super.onStop()
    }

    override fun onDestroy() {
        super.onDestroy()
        application.unregisterComponentCallbacks(configChangeListener)
    }

    private fun handleLanguageChange() {
        val currentLocale = AppCompatDelegate.getApplicationLocales()[0]
        val systemLocale = Locale.getDefault()
        if (currentLocale != systemLocale) recreate()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        delegate.onConfigurationChanged(newConfig)
        super.onConfigurationChanged(newConfig)
    }

    override fun onServiceStateChanged(service: XposedService?) {
        this.service = service
    }

    private fun backAnimationTarget(): View? {
        val content = findViewById<ViewGroup>(android.R.id.content) ?: return null
        for (index in 0 until content.childCount) {
            val child = content.getChildAt(index)
            if (child !== previousPagePreview) return child
        }
        return content
    }

    private fun backAnimationContainer(): ViewGroup? {
        return findViewById(android.R.id.content)
    }

    private fun ensurePreviousPagePreview() {
        if (previousPagePreview != null) return
        val preview = previousPageBitmaps[javaClass.name] ?: return
        val container = backAnimationContainer() ?: return
        val imageView = ImageView(this).apply {
            setImageBitmap(preview)
            scaleType = ImageView.ScaleType.FIT_XY
            alpha = 1f
            translationX = -backSwipeDirection * container.width * PREVIOUS_PAGE_OFFSET_RATIO
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        container.addView(imageView, 0)
        previousPagePreview = imageView
    }

    private fun applyPreviousPagePreview(progress: Float, targetWidth: Int) {
        val preview = previousPagePreview ?: return
        preview.translationX = previousPagePreviewTranslationX(targetWidth, progress)
        preview.alpha = previousPagePreviewAlpha(progress)
    }

    private fun previousPagePreviewTranslationX(targetWidth: Int, progress: Float): Float {
        return -backSwipeDirection * targetWidth * PREVIOUS_PAGE_OFFSET_RATIO * (1f - progress)
    }

    private fun previousPagePreviewAlpha(progress: Float): Float {
        return PREVIOUS_PAGE_MIN_ALPHA + (1f - PREVIOUS_PAGE_MIN_ALPHA) * progress
    }

    private fun resetPreviousPagePreview() {
        val preview = previousPagePreview ?: return
        val width = backAnimationTarget()?.width ?: preview.width
        preview.animate().cancel()
        preview.animate()
            .translationX(-backSwipeDirection * width * PREVIOUS_PAGE_OFFSET_RATIO)
            .alpha(PREVIOUS_PAGE_MIN_ALPHA)
            .setDuration(BACK_CANCEL_ANIMATION_DURATION_MS)
            .setInterpolator(backAnimationInterpolator)
            .start()
    }

    private fun applyBackAnimation(progress: Float) {
        val target = backAnimationTarget() ?: return
        applyBackRoundedCorners(target)
        backGestureProgress = progress.coerceIn(0f, 1f)
        val easedProgress = easeBackProgress(backGestureProgress)
        target.animate().cancel()
        target.translationX = backSwipeDirection * target.width * easedProgress
        applyPreviousPagePreview(easedProgress, target.width)
    }

    private fun runBackPressAnimation(onEnd: () -> Unit) {
        val target = backAnimationTarget()
        if (target == null || target.width == 0 || target.height == 0) {
            onEnd()
            return
        }

        backSwipeDirection = 1f
        animateBackAnimation(target, BACK_BUTTON_PROGRESS, BACK_PRESS_ANIMATION_DURATION_MS, onEnd)
    }

    private fun runBackCommitAnimation(onEnd: () -> Unit) {
        val target = backAnimationTarget()
        if (target == null || target.width == 0 || target.height == 0) {
            onEnd()
            return
        }

        val duration = backCommitAnimationDuration()
        val awaitEnd = awaitAnimationEnds(1 + if (previousPagePreview != null) 1 else 0, onEnd)
        animateBackAnimation(target, 1f, duration) { awaitEnd() }
        if (previousPagePreview != null) {
            animatePreviousPagePreview(duration) { awaitEnd() }
        }
    }

    private fun awaitAnimationEnds(count: Int, onEnd: () -> Unit): () -> Unit {
        var remainingAnimations = count
        return {
            remainingAnimations -= 1
            if (remainingAnimations <= 0) {
                onEnd()
            }
        }
    }

    private fun animatePreviousPagePreview(duration: Long, onEnd: (() -> Unit)? = null) {
        val preview = previousPagePreview ?: run {
            onEnd?.invoke()
            return
        }
        preview.animate().cancel()
        preview.animate()
            .translationX(0f)
            .alpha(1f)
            .setDuration(duration)
            .setInterpolator(backAnimationInterpolator)
            .withEndAction { onEnd?.invoke() }
            .start()
    }

    private fun animateBackAnimation(target: View, progress: Float, duration: Long, onEnd: () -> Unit) {
        applyBackRoundedCorners(target)
        val easedProgress = easeBackProgress(progress.coerceIn(0f, 1f))
        target.animate().cancel()
        target.animate()
            .translationX(backSwipeDirection * target.width * easedProgress)
            .setDuration(duration)
            .setInterpolator(backAnimationInterpolator)
            .withEndAction { onEnd() }
            .start()
    }

    private fun applyBackRoundedCorners(target: View) {
        if (backTargetOriginalClipToOutline == null) {
            backTargetOriginalClipToOutline = target.clipToOutline
            backTargetOriginalOutlineProvider = target.outlineProvider
            backTargetOriginalElevation = target.elevation
            backTargetOriginalTranslationZ = target.translationZ
        }
        target.outlineProvider = backRoundedCornerProvider
        target.clipToOutline = true
        target.elevation = BACK_CARD_ELEVATION_DP * resources.displayMetrics.density
        target.translationZ = BACK_CARD_TRANSLATION_Z_DP * resources.displayMetrics.density
        target.invalidateOutline()
    }

    private fun restoreBackRoundedCorners(target: View) {
        val clipToOutline = backTargetOriginalClipToOutline ?: return
        target.clipToOutline = clipToOutline
        target.outlineProvider = backTargetOriginalOutlineProvider
        target.elevation = backTargetOriginalElevation ?: target.elevation
        target.translationZ = backTargetOriginalTranslationZ ?: target.translationZ
        target.invalidateOutline()
        backTargetOriginalClipToOutline = null
        backTargetOriginalOutlineProvider = null
        backTargetOriginalElevation = null
        backTargetOriginalTranslationZ = null
    }

    private fun resetBackAnimation() {
        resetPreviousPagePreview()
        val target = backAnimationTarget() ?: return
        target.animate().cancel()
        target.animate()
            .translationX(0f)
            .setDuration(BACK_CANCEL_ANIMATION_DURATION_MS)
            .setInterpolator(backAnimationInterpolator)
            .withEndAction { restoreBackRoundedCorners(target) }
            .start()
    }

    private fun easeBackProgress(progress: Float): Float {
        val remaining = 1f - progress
        return 1f - remaining * remaining * remaining
    }

    private fun backCommitAnimationDuration(): Long {
        if (!backGestureInProgress) return BACK_COMMIT_ANIMATION_DURATION_MS
        val remainingProgress = (1f - backGestureProgress).coerceIn(0f, 1f)
        val easedRemaining = remainingProgress * remainingProgress
        return (BACK_COMMIT_ANIMATION_MIN_DURATION_MS +
            (BACK_COMMIT_ANIMATION_MAX_DURATION_MS - BACK_COMMIT_ANIMATION_MIN_DURATION_MS) * easedRemaining).toLong()
    }

    private fun finishBackNavigation() {
        pageBackCallback.isEnabled = false
        finish()
        clearPreviousPagePreview()
    }

    protected fun bindSearchBack(item: MenuItem, onCollapse: () -> Unit = {}) {
        // 菜单重建时移除旧回调。搜索展开期间只收起搜索，不移动整页。
        searchBackCallback?.remove()
        val callback = onBackPressedDispatcher.addCallback(this, enabled = item.isActionViewExpanded) {
            item.collapseActionView()
        }
        searchBackCallback = callback
        item.setOnActionExpandListener(object : MenuItem.OnActionExpandListener {
            override fun onMenuItemActionExpand(item: MenuItem): Boolean {
                callback.isEnabled = true
                return true
            }

            override fun onMenuItemActionCollapse(item: MenuItem): Boolean {
                callback.isEnabled = false
                onCollapse()
                return true
            }
        })
    }

    fun preparePreviousPagePreview(targetClass: Class<out BaseActivity<*>>) {
        val targetName = targetClass.name
        previousPageBitmaps.remove(targetName)?.recycle()
        createBackPreviewBitmap()?.let { preview ->
            previousPageBitmaps[targetName] = preview
        }
    }

    private fun clearPreviousPageBitmaps() {
        previousPageBitmaps.clear()
    }

    private fun clearPreviousPagePreview() {
        previousPagePreview?.let { preview ->
            (preview.parent as? ViewGroup)?.removeView(preview)
        }
        previousPagePreview = null
        previousPageBitmaps.remove(javaClass.name)?.recycle()
    }

    private fun createBackPreviewBitmap(): Bitmap? {
        val target = backAnimationTarget() ?: return null
        val width = target.width
        val height = target.height
        if (width == 0 || height == 0) return null
        val scale = minOf(
            1f,
            BACK_PREVIEW_MAX_WIDTH.toFloat() / width,
            BACK_PREVIEW_MAX_HEIGHT.toFloat() / height
        )
        val bitmapWidth = (width * scale).toInt().coerceAtLeast(1)
        val bitmapHeight = (height * scale).toInt().coerceAtLeast(1)
        return runCatching {
            createBitmap(bitmapWidth, bitmapHeight, Bitmap.Config.RGB_565).also { bitmap ->
                Canvas(bitmap).apply {
                    scale(scale, scale)
                    target.draw(this)
                }
            }
        }.getOrNull()
    }

    companion object {
        private val previousPageBitmaps = mutableMapOf<String, Bitmap>()

        private const val BACK_CORNER_RADIUS_DP = 50f
        private const val BACK_CARD_ELEVATION_DP = 18f
        private const val BACK_CARD_TRANSLATION_Z_DP = 18f
        private const val PREVIOUS_PAGE_OFFSET_RATIO = 0.36f
        private const val PREVIOUS_PAGE_MIN_ALPHA = 0.92f
        private const val BACK_PREVIEW_MAX_WIDTH = 720
        private const val BACK_PREVIEW_MAX_HEIGHT = 1280
        private const val BACK_BUTTON_PROGRESS = 0.42f
        private const val BACK_PRESS_ANIMATION_DURATION_MS = 150L
        private const val BACK_COMMIT_ANIMATION_DURATION_MS = 130L
        private const val BACK_COMMIT_ANIMATION_MIN_DURATION_MS = 120L
        private const val BACK_COMMIT_ANIMATION_MAX_DURATION_MS = 300L
        private const val BACK_CANCEL_ANIMATION_DURATION_MS = 220L
    }
}
