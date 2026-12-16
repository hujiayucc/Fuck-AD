package com.hujiayucc.hook.ui.adapter

import android.annotation.SuppressLint
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Toast
import com.hujiayucc.hook.R
import com.hujiayucc.hook.data.Item
import com.hujiayucc.hook.databinding.AppRuleBinding

class AppListAdapter(private val appList: List<Item>) : BaseAdapter() {
    private class ViewHolder(val binding: AppRuleBinding)
    private val scope = ScopeAdapterUtils(::refreshSorted)
    private var displayList: List<Item> = appList

    init {
        sortByScope()
        scope.refresh()
    }

    fun refreshScopeState() = scope.refresh()

    fun close() = scope.close()

    override fun getCount(): Int = displayList.size
    override fun getItem(position: Int): Item = displayList[position]
    override fun getItemId(position: Int): Long = position.toLong()

    private fun sortByScope() {
        displayList = scope.sortByScope(
            items = appList,
            packageNameOf = { it.packageName },
            appNameOf = { it.appName }
        )
    }

    private fun refreshSorted() {
        sortByScope()
        notifyDataSetChanged()
    }

    @SuppressLint("SetTextI18n")
    override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
        val holder = if (convertView != null) {
            convertView.tag as ViewHolder
        } else {
            val view = LayoutInflater.from(parent?.context).inflate(R.layout.app_rule, parent, false)
            val binding = AppRuleBinding.bind(view)
            ViewHolder(binding).also { binding.root.tag = it }
        }
        val binding = holder.binding
        val context = parent?.context ?: binding.root.context

        val rule = getItem(position)
        val version = if (rule.versions.isNotEmpty()) rule.versions.contentToString() else "通用"
        binding.apply {
            appIcon.setImageDrawable(rule.appIcon)
            appName.text = rule.appName
            appPackage.text = rule.packageName
            action.text = "${rule.action} $version"
            infoButton.visibility = View.GONE
            sdkSwitchContainer.visibility = View.GONE
            scope.bindScopeSwitch(context, switchButton, rule.packageName)
            root.setOnClickListener {
                val launchIntent = context.packageManager.getLaunchIntentForPackage(rule.packageName)
                if (launchIntent == null) {
                    Toast.makeText(context, "Open ${rule.appName} failed.", Toast.LENGTH_SHORT).show()
                } else {
                    context.startActivity(launchIntent)
                }
            }
        }

        return binding.root
    }
}
