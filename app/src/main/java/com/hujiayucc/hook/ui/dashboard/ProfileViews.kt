package com.hujiayucc.hook.ui.dashboard

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.R.attr as compatAttr
import androidx.core.view.isVisible
import com.google.android.material.R.attr
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.hujiayucc.hook.R
import com.hujiayucc.hook.author.R as AuthorR

internal fun View.color(attribute: Int) = MaterialColors.getColor(this, attribute)

internal fun TextView.updateDot(version: UpdateVersion?) {
    val dot = version?.let {
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(context.getColor(R.color.attention))
            val size = context.dp(8)
            setBounds(0, 0, size, size)
        }
    }
    compoundDrawablePadding = if (dot == null) 0 else context.dp(8)
    setCompoundDrawablesRelative(null, null, dot, null)
}

internal fun LinearLayout.dashboardGroup(block: LinearLayout.() -> Unit) {
    val group = context.dashboardColumn().apply(block)
    if (group.childCount == 0) return
    val card = MaterialCardView(context).apply {
        radius = context.dp(20).toFloat()
        cardElevation = 0f
        strokeWidth = 0
        setCardBackgroundColor(color(attr.colorSurfaceContainer))
        clipToOutline = true
        addView(group, MATCH_PARENT, WRAP_CONTENT)
    }
    addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
        setMargins(context.dp(16), context.dp(8), context.dp(16), context.dp(4))
    })
}

internal fun LinearLayout.profileDivider(inset: Int = 20) {
    addView(View(context).apply { setBackgroundColor(color(attr.colorOutlineVariant)) },
        LinearLayout.LayoutParams(MATCH_PARENT, context.dp(1)).apply {
            marginStart = context.dp(inset)
            marginEnd = context.dp(20)
        })
}

/** The whole row is one focus target, including its secondary text and unread count. */
internal class ProfileRow(
    context: Context,
    @StringRes label: Int,
    @DrawableRes icon: Int = 0,
    detail: String = "",
    unread: Int = 0,
    header: Boolean = false,
    stacked: Boolean = false,
    warning: Boolean = false,
    onClick: (() -> Unit)? = null
) : LinearLayout(context) {
    private val title = TextView(context)
    val subtitle = TextView(context)
    private val arrow = ImageView(context)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(if (header) 88 else 56)
        val vertical = context.dp(if (header) 18 else 12)
        setPaddingRelative(context.dp(18), vertical, context.dp(14), vertical)
        if (icon != 0) {
            val size = context.dp(if (header) 48 else 32)
            addView(ImageView(context).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(context.getColor(if (header) R.color.on_theme else R.color.accent_ink))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(context.getColor(if (header) R.color.theme else R.color.accent_soft))
                }
                val pad = context.dp(if (header) 10 else 5)
                setPadding(pad, pad, pad, pad)
            }, LayoutParams(size, size).apply { marginEnd = context.dp(if (header) 14 else 6) })
        }
        val labels = context.dashboardColumn()
        addView(labels, LayoutParams(0, WRAP_CONTENT, 1f))
        labels.addView(title.apply {
            setText(label)
            textSize = if (header) 20f else 16f
            if (header) setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(if (warning) compatAttr.colorError else attr.colorOnSurface))
        })
        subtitle.textSize = 14f
        subtitle.setTextColor(color(attr.colorOnSurfaceVariant))
        subtitle.setPadding(0, context.dp(4), 0, 0)
        subtitle.isVisible = false
        if (header || stacked || context.resources.configuration.fontScale >= 1.3f ||
            context.resources.configuration.screenWidthDp < 360) {
            labels.addView(subtitle)
        } else {
            subtitle.setPaddingRelative(context.dp(8), 0, 0, 0)
            addView(subtitle, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        if (detail.isNotBlank()) setDetail(detail)
        if (unread > 0) {
            val count = TextView(context).apply {
                text = if (unread > 99) "99+" else unread.toString()
                textSize = 12f
                gravity = Gravity.CENTER
                minWidth = context.dp(22)
                minHeight = context.dp(22)
                setPadding(context.dp(6), 0, context.dp(6), 0)
                setTextColor(context.getColor(R.color.on_attention))
                background = GradientDrawable().apply {
                    cornerRadius = context.dp(20).toFloat()
                    setColor(context.getColor(R.color.attention))
                }
                contentDescription = resources.getQuantityString(R.plurals.dashboard_unread_count, unread, unread)
            }
            addView(count)
        }
        arrow.setImageResource(R.drawable.dashboard_ic_chevron)
        arrow.imageTintList = ColorStateList.valueOf(color(attr.colorOnSurfaceVariant))
        arrow.isVisible = false
        addView(arrow, LayoutParams(context.dp(20), context.dp(20)).apply { marginStart = context.dp(8) })
        if (onClick != null) bind(label, !warning, onClick)
    }

    fun appHeader(name: String, icon: android.graphics.drawable.Drawable?) {
        title.text = name
        title.isAccessibilityHeading = true
        addView(ImageView(context).apply {
            val copy = icon?.constantState?.newDrawable(resources)
            if (copy != null) setImageDrawable(copy) else setImageResource(R.mipmap.ic_default)
        }, 0, LayoutParams(context.dp(48), context.dp(48)).apply { marginEnd = context.dp(14) })
    }

    fun setDetail(value: CharSequence) {
        subtitle.text = value
        subtitle.isVisible = value.isNotBlank()
    }

    fun bind(@StringRes label: Int, showArrow: Boolean = true, action: () -> Unit) {
        title.setText(label)
        arrow.isVisible = showArrow
        isFocusable = true
        isScreenReaderFocusable = true
        val attrs = context.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
        background = attrs.getDrawable(0)
        attrs.recycle()
        setOnClickListener { action() }
    }
}

/** AccountUi decides which actions are available, including legacy and offline sessions. */
internal class ProfileAccount(context: Context) : LinearLayout(context) {
    private val header = ProfileRow(context, AuthorR.string.dashboard_account_status,
        R.drawable.dashboard_ic_profile, header = true)
    var signOut: (() -> Unit)? = null
        private set

    init {
        orientation = VERTICAL
        addView(header)
    }

    fun status(value: CharSequence): TextView {
        header.setDetail(value)
        return header.subtitle
    }

    fun accountAction(@StringRes label: Int, selected: () -> Unit): View {
        if (label == AuthorR.string.dashboard_signout) {
            // Sign-out lives in Settings and must also work when profile requests are unavailable.
            signOut = selected
            return this
        }
        if (header.isClickable) {
            profileDivider()
            return ProfileRow(context, label, onClick = selected).also { addView(it) }
        }
        if (label == AuthorR.string.access_login) {
            status(context.getString(R.string.dashboard_trial_summary))
        } else if (!header.subtitle.isVisible && label == AuthorR.string.dashboard_account_status) {
            status(context.getString(AuthorR.string.dashboard_account_paid))
        }
        header.bind(label, action = selected)
        return header
    }
}
