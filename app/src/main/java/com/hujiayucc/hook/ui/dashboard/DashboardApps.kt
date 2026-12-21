package com.hujiayucc.hook.ui.dashboard

import android.content.Context
import android.content.pm.PackageInfo
import android.graphics.drawable.Drawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.R.attr
import androidx.core.view.isVisible
import com.hujiayucc.hook.R
import com.hujiayucc.hook.data.AppList
import com.hujiayucc.hook.data.Item
import com.hujiayucc.hook.databinding.AppRuleBinding
import com.hujiayucc.hook.ui.adapter.ScopeAdapterUtils
import java.text.Collator

internal data class DashboardApp(
    val packageName: String,
    val label: String,
    val installedVersion: String?,
    val versionCode: Long?,
    val rule: Item?,
    val icon: Drawable? = rule?.appIcon
) {
    val installed get() = versionCode != null
    val adapted get() = rule != null
    val verified get() = adapted && (rule!!.versions.isEmpty() || installedVersion in rule.versions)

    companion object {
        fun load(context: Context): List<DashboardApp> {
            val manager = context.packageManager
            val known = AppList(context).appList
            val installed = manager.getInstalledPackages(0).associateBy(PackageInfo::packageName)
            val knownPackages = known.mapTo(HashSet()) { it.packageName }
            val supported = known.map { rule ->
                val app = installed[rule.packageName]
                DashboardApp(rule.packageName, rule.appName, app?.versionName, app?.longVersionCode, rule)
            }
            val other = installed.values.filter {
                it.packageName !in knownPackages &&
                    it.packageName != context.packageName &&
                    manager.getLaunchIntentForPackage(it.packageName) != null
            }.map { app ->
                val info = app.applicationInfo
                val label = info?.loadLabel(manager)?.toString().orEmpty().ifBlank { app.packageName }
                // Resolve on the same background thread as the label, never in a recycled row.
                val icon = try {
                    info?.loadIcon(manager)
                } catch (_: RuntimeException) {
                    // The package or its resources may disappear during a refresh.
                    null
                }
                DashboardApp(app.packageName, label, app.versionName, app.longVersionCode, null, icon)
            }
            val collator = Collator.getInstance()
            return (supported + other).sortedWith { first, second -> collator.compare(first.label, second.label) }
        }
    }
}

internal class DashboardApps(
    private val openApp: (DashboardApp) -> Unit,
    private val showDetails: (DashboardApp) -> Unit,
    private val showEmpty: (Boolean) -> Unit
) : BaseAdapter(), AutoCloseable {
    enum class Filter(val label: Int) {
        ALL(R.string.dashboard_all),
        INSTALLED(R.string.dashboard_installed),
        SUPPORTED(R.string.dashboard_adapted),
        UNVERIFIED(R.string.dashboard_unverified),
        UNSUPPORTED(R.string.dashboard_unsupported)
    }

    private val scope = ScopeAdapterUtils(::rebuild)
    private var apps = emptyList<DashboardApp>()
    private var display = emptyList<DashboardApp>()
    private var query = ""
    var filter = Filter.ALL
        private set

    fun update(list: List<DashboardApp>) {
        apps = list
        rebuild()
    }

    fun search(value: CharSequence?) {
        query = value?.trim()?.toString().orEmpty()
        rebuild()
    }

    fun filter(option: Filter) {
        filter = option
        rebuild()
    }

    fun refreshScope() = scope.refresh()

    override fun close() = scope.close()
    override fun getCount() = display.size
    override fun getItem(position: Int) = display[position]
    override fun getItemId(position: Int): Long = position.toLong()

    private fun rebuild() {
        val result = apps.filter { app ->
            val matchesFilter = when (filter) {
                Filter.ALL -> true
                Filter.INSTALLED -> app.installed
                Filter.SUPPORTED -> app.adapted
                Filter.UNVERIFIED -> app.adapted && app.installed && !app.verified
                Filter.UNSUPPORTED -> !app.adapted
            }
            matchesFilter && (app.packageName.contains(query, true) || app.label.contains(query, true))
        }
        display = scope.sortByScope(result, DashboardApp::packageName, DashboardApp::label)
        notifyDataSetChanged()
        showEmpty(display.isEmpty())
    }

    private class Row(val binding: AppRuleBinding) {
        private val context = binding.root.context
        val statusBadge = context.caption("").apply { id = R.id.dashboard_app_status }

        init {
            binding.root.tag = this
            binding.appIcon.layoutParams.apply {
                width = context.dp(48)
                height = context.dp(48)
            }
            binding.appName.textSize = 16f
            binding.appName.setTextColor(statusBadge.color(attr.colorOnSurface))
            binding.infoButton.removeAllViews()
            binding.infoButton.addView(android.widget.ImageView(context).apply {
                setImageResource(R.drawable.dashboard_ic_info)
                imageTintList = android.content.res.ColorStateList.valueOf(statusBadge.color(attr.colorOnSurfaceVariant))
            }, android.widget.FrameLayout.LayoutParams(context.dp(24), context.dp(24), android.view.Gravity.CENTER))
            binding.appPackage.setTextColor(statusBadge.color(attr.colorOnSurfaceVariant))
            binding.action.setTextColor(statusBadge.color(attr.colorOnSurfaceVariant))
            val info = binding.appInfoContainer
            info.addView(statusBadge, info.indexOfChild(binding.action), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = context.dp(6) })
        }
    }

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val row = convertView?.tag as? Row ?: Row(AppRuleBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        ))
        val binding = row.binding
        val app = getItem(position)
        val context = parent.context
        if (app.icon != null) binding.appIcon.setImageDrawable(app.icon)
        else binding.appIcon.setImageResource(R.mipmap.ic_default)
        binding.appName.text = app.label
        binding.appPackage.text = app.packageName
        val status = when {
            !app.installed -> R.string.dashboard_missing
            !app.adapted -> R.string.dashboard_unsupported
            !app.verified -> R.string.dashboard_unverified
            else -> R.string.dashboard_adapted
        }
        row.statusBadge.badge(context.getString(status), when (status) {
            R.string.dashboard_adapted -> context.getColor(R.color.dashboard_success)
            R.string.dashboard_unverified -> context.getColor(R.color.dashboard_warning)
            else -> row.statusBadge.color(attr.colorOnSurfaceVariant)
        })
        val versions = app.rule?.versions
        val expected = when {
            versions == null -> "—"
            versions.isEmpty() -> context.getString(R.string.dashboard_common_version)
            else -> versions.joinToString()
        }
        binding.action.text = buildString {
            if (app.installed) {
                append(context.getString(R.string.dashboard_app_version, app.installedVersion ?: "—", expected))
            } else {
                append(context.getString(R.string.dashboard_tested_version, expected))
            }
            if (!app.rule?.action.isNullOrBlank()) {
                append('\n')
                append(app.rule.action)
            }
        }
        binding.infoButton.isVisible = true
        binding.infoButton.contentDescription = context.getString(R.string.dashboard_app_details)
        binding.infoButton.setOnClickListener { showDetails(app) }
        binding.sdkSwitchContainer.isVisible = false
        binding.switchButton.isVisible = app.adapted
        if (app.adapted) scope.bindScopeSwitch(context, binding.switchButton, app.packageName)
        else binding.switchButton.apply {
            setOnClickListener(null)
            isChecked = false
        }
        binding.root.setOnClickListener { if (app.installed) openApp(app) else showDetails(app) }
        binding.root.setOnLongClickListener { showDetails(app); true }
        return binding.root
    }
}
