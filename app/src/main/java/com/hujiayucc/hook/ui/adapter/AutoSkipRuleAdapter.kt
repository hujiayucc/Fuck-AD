package com.hujiayucc.hook.ui.adapter

import com.hujiayucc.hook.author.access.AccessUi

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.R.attr
import com.hujiayucc.hook.R
import com.hujiayucc.hook.ui.dashboard.badge
import com.hujiayucc.hook.ui.dashboard.color
import com.hujiayucc.hook.autoskip.AutoSkipRule
import com.hujiayucc.hook.autoskip.AutoSkipRuleSource
import com.hujiayucc.hook.autoskip.AutoSkipTapStrategy
import com.hujiayucc.hook.databinding.ItemAutoSkipRuleBinding

class AutoSkipRuleAdapter(
    rules: List<AutoSkipRule>,
    private val onRuleEnabledChanged: (AutoSkipRule, Boolean) -> Unit,
    private val onRuleClicked: (AutoSkipRule) -> Unit
) : ListAdapter<AutoSkipRule, AutoSkipRuleAdapter.RuleViewHolder>(DiffCallback) {
    init {
        submitList(rules)
    }

    fun updateData(newRules: List<AutoSkipRule>, committed: Runnable? = null) {
        submitList(newRules, committed)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RuleViewHolder {
        val binding = ItemAutoSkipRuleBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return RuleViewHolder(binding)
    }

    override fun onBindViewHolder(holder: RuleViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class RuleViewHolder(private val binding: ItemAutoSkipRuleBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(rule: AutoSkipRule) {
            val context = binding.root.context
            binding.ruleName.text = rule.name
            binding.ruleSummary.text = buildSummary(rule, context)
            binding.rulePackage.text = if (rule.packageName == "*") {
                rule.match.allowedPackages?.takeIf { it.isNotEmpty() }?.joinToString(limit = 3)
                    ?: context.getString(R.string.rule_any_package)
            } else rule.packageName
            binding.ruleName.setTextColor(binding.root.color(if (rule.enabled) attr.colorOnSurface else attr.colorOnSurfaceVariant))
            binding.ruleName.setTypeface(null, if (rule.enabled) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            val (label, ink) = when (rule.source) {
                AutoSkipRuleSource.BUILTIN -> R.string.auto_skip_filter_builtin to binding.root.color(attr.colorOnSurfaceVariant)
                AutoSkipRuleSource.SUBSCRIPTION -> R.string.auto_skip_filter_subscription to context.getColor(R.color.accent_ink)
                AutoSkipRuleSource.LOCAL -> R.string.auto_skip_filter_local to context.getColor(R.color.dashboard_success)
            }
            val fill = if (rule.source == AutoSkipRuleSource.SUBSCRIPTION) context.getColor(R.color.accent_soft) else null
            binding.ruleSource.badge(context.getString(label), ink, fill)
            binding.ruleDetails.text = context.getString(R.string.rule_metadata, rule.priority, rule.cooldownMs)
            binding.ruleSwitch.contentDescription = rule.name
            binding.ruleSwitch.setOnCheckedChangeListener(null)
            binding.ruleSwitch.isChecked = rule.enabled
            AccessUi.mark(binding.ruleSwitch)
            binding.ruleSwitch.setOnCheckedChangeListener { _, isChecked ->
                val currentRule = bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }?.let { getItem(it) } ?: rule
                if (AccessUi.require(context)) onRuleEnabledChanged(currentRule, isChecked)
                else binding.ruleSwitch.isChecked = currentRule.enabled
            }
            binding.root.setOnClickListener {
                val currentRule = bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }?.let { getItem(it) } ?: rule
                onRuleClicked(currentRule)
            }
        }
    }

    private fun buildSummary(rule: AutoSkipRule, context: android.content.Context): String {
        val match = rule.match
        fun describe(label: Int, entries: List<String>) = entries.takeIf { it.isNotEmpty() }?.let {
            context.getString(R.string.rule_target, context.getString(label), it.joinToString(limit = 3))
        }
        val selectors = match.gkdSelectors.size + match.requiredGkdSelectors.size +
            match.anyGkdSelectors.size + match.excludeGkdSelectors.size
        val matcher = listOfNotNull(
            describe(R.string.auto_skip_summary_text, match.text),
            describe(R.string.auto_skip_summary_desc, match.desc),
            describe(R.string.auto_skip_summary_id, match.resourceId),
            describe(R.string.auto_skip_summary_class, match.className),
            if (selectors > 0) context.getString(R.string.rule_selectors, selectors) else null,
            rule.activity.takeUnless { it.isBlank() || it == "*" },
            context.getString(R.string.rule_tap, rule.action.tapStrategy.displayName(context))
        )
        return matcher.joinToString(" · ")
    }

    private fun AutoSkipTapStrategy.displayName(context: android.content.Context): String {
        return when (this) {
            AutoSkipTapStrategy.CENTER -> context.getString(R.string.auto_skip_tap_strategy_center)
            AutoSkipTapStrategy.TOP_RIGHT -> context.getString(R.string.auto_skip_tap_strategy_top_right)
            AutoSkipTapStrategy.BOTTOM_RIGHT -> context.getString(R.string.auto_skip_tap_strategy_bottom_right)
            AutoSkipTapStrategy.CUSTOM_RATIO -> context.getString(R.string.auto_skip_tap_strategy_custom_ratio)
            AutoSkipTapStrategy.PROBE -> context.getString(R.string.auto_skip_tap_strategy_probe)
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<AutoSkipRule>() {
        override fun areItemsTheSame(oldItem: AutoSkipRule, newItem: AutoSkipRule): Boolean {
            return oldItem.id == newItem.id
        }

        override fun areContentsTheSame(oldItem: AutoSkipRule, newItem: AutoSkipRule): Boolean {
            return oldItem == newItem
        }
    }
}