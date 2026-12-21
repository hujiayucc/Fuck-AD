package com.hujiayucc.hook.ui.activity

import android.content.Context
import android.widget.ArrayAdapter
import android.widget.TextView
import com.hujiayucc.hook.R
import com.hujiayucc.hook.autoskip.AutoSkipRule
import com.hujiayucc.hook.autoskip.AutoSkipTapStrategy
import com.hujiayucc.hook.databinding.DialogAutoSkipRuleEditorBinding
import org.json.JSONArray
import org.json.JSONObject

internal fun Context.setupRuleEditor(editor: DialogAutoSkipRuleEditorBinding, rule: AutoSkipRule?) {
    val regionItems = listOf("any", "top_right", "bottom_right", "top", "bottom")
    val strategyItems = AutoSkipTapStrategy.entries.map { it.name.lowercase() }
    editor.regionInput.setAdapter(ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, regionItems))
    editor.tapStrategyInput.setAdapter(ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, strategyItems))
    val seedId = rule?.id ?: "local.${System.currentTimeMillis()}"
    editor.ruleIdInput.setText(seedId)
    editor.ruleNameInput.setText(rule?.name ?: getString(R.string.auto_skip_default_local_rule_name))
    editor.packageInput.setText(rule?.packageName ?: "*")
    editor.activityInput.setText(rule?.activity ?: "*")
    editor.textInput.setText(rule?.match?.text?.joinToString(", ") ?: "跳过, Skip")
    editor.descInput.setText(rule?.match?.desc?.joinToString(", ") ?: "跳过, Skip")
    editor.resourceIdInput.setText(rule?.match?.resourceId?.joinToString(", ").orEmpty())
    editor.classNameInput.setText(rule?.match?.className?.joinToString(", ").orEmpty())
    editor.excludeTextInput.setText(rule?.match?.excludeText?.joinToString(", ").orEmpty())
    editor.excludeDescInput.setText(rule?.match?.excludeDesc?.joinToString(", ").orEmpty())
    editor.excludeResourceIdInput.setText(rule?.match?.excludeResourceId?.joinToString(", ").orEmpty())
    editor.gkdSelectorInput.setText(rule?.match?.gkdSelectors?.joinToString("\n").orEmpty())
    editor.excludeGkdSelectorInput.setText(rule?.match?.excludeGkdSelectors?.joinToString("\n").orEmpty())
    editor.priorityInput.setText((rule?.priority ?: 50).toString())
    editor.cooldownInput.setText((rule?.cooldownMs ?: 3000L).toString())
    editor.delayInput.setText((rule?.delayMs ?: 200L).toString())
    editor.regionInput.setText(rule?.match?.region?.name ?: if (rule == null) "top_right" else "any", false)
    editor.tapStrategyInput.setText(rule?.action?.tapStrategy?.name?.lowercase() ?: "probe", false)
}

internal fun buildLocalRuleJson(editor: DialogAutoSkipRuleEditorBinding, oldRule: AutoSkipRule?): String {
    val id = editor.ruleIdInput.textValue().ifBlank { oldRule?.id ?: "local.${System.currentTimeMillis()}" }
    // Keep imported conditions and application restrictions that have no visual fields.
    val match = (oldRule?.match?.toJson() ?: JSONObject()).apply {
        put("text", JSONArray(editor.textInput.textList()))
        put("desc", JSONArray(editor.descInput.textList()))
        put("resourceId", JSONArray(editor.resourceIdInput.textList()))
        put("className", JSONArray(editor.classNameInput.textList()))
        put("excludeText", JSONArray(editor.excludeTextInput.textList()))
        put("excludeDesc", JSONArray(editor.excludeDescInput.textList()))
        put("excludeResourceId", JSONArray(editor.excludeResourceIdInput.textList()))
        put("gkdSelectors", JSONArray(editor.gkdSelectorInput.selectorList()))
        put("excludeGkdSelectors", JSONArray(editor.excludeGkdSelectorInput.selectorList()))
        put("visible", oldRule?.match?.visible ?: true)
        val region = editor.regionInput.textValue().ifBlank { "any" }
        if (region == "any") remove("bounds") else put("bounds", JSONObject().put("region", region))
    }
    val action = JSONObject().apply {
        put("tapStrategy", editor.tapStrategyInput.textValue().ifBlank { "probe" })
    }
    return JSONObject().apply {
        put("id", id)
        put("name", editor.ruleNameInput.textValue().ifBlank { id })
        put("enabled", oldRule?.enabled ?: true)
        put("packageName", editor.packageInput.textValue().ifBlank { "*" })
        put("activity", editor.activityInput.textValue().ifBlank { "*" })
        put("priority", editor.priorityInput.textValue().toIntOrNull() ?: oldRule?.priority ?: 50)
        put("cooldownMs", editor.cooldownInput.textValue().toLongOrNull()?.coerceAtLeast(500L) ?: oldRule?.cooldownMs ?: 3000L)
        put("delayMs", editor.delayInput.textValue().toLongOrNull()?.coerceIn(0L, 5000L) ?: oldRule?.delayMs ?: 200L)
        put("match", match)
        put("action", action)
        put("source", "local")
        put("sourceId", "local")
    }.toString()
}

private fun TextView.textValue(): String {
    return text?.toString()?.trim().orEmpty()
}

private fun TextView.textList(): List<String> {
    return textValue()
        .split(',', '\n', '|')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
}

private fun TextView.selectorList(): List<String> {
    return textValue()
        .lines()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
}

internal fun Context.defaultLocalRuleJson(): String {
    return """
        {
          "id": "local.skip.example",
          "name": ${JSONObject.quote(getString(R.string.auto_skip_default_local_rule_name))},
          "enabled": true,
          "packageName": "*",
          "activity": "*",
          "priority": 50,
          "cooldownMs": 3000,
          "delayMs": 200,
          "match": {
            "text": ["跳过", "Skip"],
            "desc": ["跳过", "Skip"],
            "gkdSelectors": ["[text*=\"跳过\"][visibleToUser=true]"],
            "visible": true,
            "bounds": { "region": "top_right" }
          },
          "action": {
            "tapStrategy": "probe"
          },
          "source": "local",
          "sourceId": "local"
        }
    """.trimIndent()
}
