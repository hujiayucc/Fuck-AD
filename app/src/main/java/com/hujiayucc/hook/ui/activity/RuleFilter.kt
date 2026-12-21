package com.hujiayucc.hook.ui.activity

import com.hujiayucc.hook.autoskip.AutoSkipRule
import com.hujiayucc.hook.autoskip.AutoSkipRuleSource

internal enum class RuleFilter {
    ALL, BUILTIN, SUBSCRIPTION, LOCAL, DISABLED;

    fun applyTo(rules: List<AutoSkipRule>, queryText: String): List<AutoSkipRule> {
        val query = queryText.trim()
        if (this == ALL && query.isEmpty()) return rules
        return rules.filter { rule ->
            val include = when (this) {
                ALL -> true
                BUILTIN -> rule.source == AutoSkipRuleSource.BUILTIN
                SUBSCRIPTION -> rule.source == AutoSkipRuleSource.SUBSCRIPTION
                LOCAL -> rule.source == AutoSkipRuleSource.LOCAL
                DISABLED -> !rule.enabled
            }
            include && (query.isEmpty() || rule.matchesSearchQuery(query))
        }
    }

    private fun AutoSkipRule.matchesSearchQuery(query: String): Boolean {
        fun matches(value: String) = value.contains(query, ignoreCase = true)
        return matches(id) || matches(name) || matches(packageName) || matches(activity) ||
            matches(source.name) || matches(sourceId) || match.text.any(::matches) ||
            match.desc.any(::matches) || match.resourceId.any(::matches) || match.className.any(::matches) ||
            match.excludeText.any(::matches) || match.excludeDesc.any(::matches) ||
            match.excludeResourceId.any(::matches) || match.gkdSelectors.any(::matches) ||
            match.excludeGkdSelectors.any(::matches) || match.requiredGkdSelectors.any(::matches) ||
            match.anyGkdSelectors.any(::matches) || match.allowedPackages.orEmpty().any(::matches) ||
            match.excludedPackages.any(::matches)
    }
}
