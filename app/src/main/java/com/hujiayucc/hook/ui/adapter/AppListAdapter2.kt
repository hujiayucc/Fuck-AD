package com.hujiayucc.hook.ui.adapter

import com.hujiayucc.hook.author.R as AuthorR
import com.hujiayucc.hook.author.access.AccessUi

import android.annotation.SuppressLint
import android.content.Intent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Filter
import android.widget.Filterable
import android.widget.CheckBox
import android.widget.LinearLayout
import com.hujiayucc.hook.R
import com.hujiayucc.hook.data.Data.prefsBridge
import com.hujiayucc.hook.data.Item2
import com.hujiayucc.hook.data.SdkHookerConfig
import com.hujiayucc.hook.databinding.AppRuleBinding
import com.hujiayucc.hook.ui.activity.AppInfoActivity
import com.hujiayucc.hook.ui.activity.BaseActivity

class AppListAdapter2(private var appList: List<Item2>) : BaseAdapter(), Filterable {
    private val scope = ScopeAdapterUtils(::refreshSorted)
    private val expandedPackages = mutableSetOf<String>()
    @Volatile private var displayList: List<Item2> = appList
    private var filteredList: List<Item2> = appList
    private var currentFilterQuery: String = ""

    init {
        sortByScope()
        applyFilter(currentFilterQuery)
    }

    fun updateData(newList: List<Item2>) {
        appList = newList.toList()
        refreshSorted()
    }

    fun refreshScopeState() = scope.refresh()

    fun close() = scope.close()

    override fun getCount(): Int = filteredList.size
    override fun getItem(position: Int): Item2 = filteredList[position]
    override fun getItemId(position: Int): Long = position.toLong()

    private fun sortByScope() {
        displayList = scope.sortByScope(
            items = appList,
            packageNameOf = { it.packageName },
            appNameOf = { it.appName }
        )
    }

    private fun applyFilter(query: String) {
        filteredList = filtered(displayList, query)
    }

    private fun filtered(items: List<Item2>, query: String): List<Item2> {
        val pattern = query.trim()
        if (pattern.isEmpty()) return items
        return items.filter { item ->
            item.appName.contains(pattern, ignoreCase = true) || item.packageName.contains(pattern, ignoreCase = true)
        }
    }

    private fun refreshSorted() {
        sortByScope()
        applyFilter(currentFilterQuery)
        notifyDataSetChanged()
    }

    @SuppressLint("SetTextI18n")
    override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
        val binding = convertView?.let {
            AppRuleBinding.bind(it)
        } ?: run {
            val view = LayoutInflater.from(parent?.context)
                .inflate(R.layout.app_rule, parent, false)
            AppRuleBinding.bind(view)
        }
        val context = parent?.context ?: binding.root.context

        val rule = getItem(position)
        binding.apply {
            appIcon.setImageDrawable(rule.appIcon)
            appName.text = rule.appName
            appPackage.text = rule.packageName
            action.text = rule.action
            scope.bindScopeSwitch(context, switchButton, rule.packageName)
            bindSdkSwitches(context, sdkSwitchContainer, rule)
            infoButton.setOnClickListener {
                openAppInfo(context, rule)
            }
            root.setOnClickListener {
                toggleExpanded(rule.packageName)
                bindSdkSwitches(context, sdkSwitchContainer, rule)
            }
        }

        return binding.root
    }

    private fun openAppInfo(context: android.content.Context, rule: Item2) {
        (context as? BaseActivity<*>)?.preparePreviousPagePreview(AppInfoActivity::class.java)
        val intent = Intent(context, AppInfoActivity::class.java)
        intent.putExtra("packageName", rule.packageName)
        intent.putExtra("appName", rule.appName)
        context.startActivity(intent)
    }

    private fun bindSdkSwitches(context: android.content.Context, container: LinearLayout, rule: Item2) {
        container.removeAllViews()
        container.visibility = if (expandedPackages.contains(rule.packageName)) View.VISIBLE else View.GONE
        if (container.visibility != View.VISIBLE) return

        rule.sdkIds.forEach { sdkId ->
            val sdkName = SdkHookerConfig.sdkNames[sdkId] ?: sdkId
            val checkBox = CheckBox(context).apply {
                text = if (com.hujiayucc.hook.author.access.DeviceAccess.allowed) sdkName else context.getString(AuthorR.string.access_locked_format, sdkName)
                isChecked = SdkHookerConfig.isEnabled(context.prefsBridge, rule.packageName, sdkId)
                setOnClickListener { view ->
                    val enabled = (view as CheckBox).isChecked
                    if (AccessUi.require(context)) {
                        SdkHookerConfig.setEnabled(context.prefsBridge, rule.packageName, sdkId, enabled)
                    } else {
                        isChecked = SdkHookerConfig.isEnabled(context.prefsBridge, rule.packageName, sdkId)
                    }
                }
            }
            container.addView(
                checkBox,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
    }

    private fun toggleExpanded(packageName: String) {
        if (!expandedPackages.add(packageName)) {
            expandedPackages.remove(packageName)
        }
    }

    private data class SearchResult(val base: List<Item2>, val matches: List<Item2>)

    private val searchFilter = object : Filter() {
        override fun performFiltering(constraint: CharSequence?): FilterResults {
            val base = displayList
            val matches = filtered(base, constraint?.toString().orEmpty())
            return FilterResults().apply {
                values = SearchResult(base, matches)
                count = matches.size
            }
        }

        override fun publishResults(constraint: CharSequence?, results: FilterResults?) {
            currentFilterQuery = constraint?.toString().orEmpty()
            val result = results?.values as? SearchResult
            if (result != null && result.base === displayList) {
                filteredList = result.matches
            } else {
                applyFilter(currentFilterQuery)
            }
            notifyDataSetChanged()
        }
    }

    override fun getFilter(): Filter = searchFilter
}
