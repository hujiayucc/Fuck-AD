package com.hujiayucc.hook.ui.dashboard

import android.content.Context
import android.graphics.Bitmap
import androidx.core.graphics.drawable.toBitmap
import com.hujiayucc.hook.utils.LanguageUtils
import org.json.JSONObject

internal const val RANK_LIMIT = 5

internal data class RankingApp(val label: String, val icon: Bitmap?)

/** Used serially by the summary IO task. Keep only the two current top-five lists. */
internal class RankingApps {
    private var cached = emptyMap<String, RankingApp>()

    fun load(context: Context, data: JSONObject): Map<String, RankingApp> {
        val names = linkedSetOf<String>()
        if (data.optBoolean("statsEnabled", true)) {
            for (key in listOf("ranking", "moduleRanking")) {
                val entries = data.optJSONArray(key) ?: continue
                for (i in 0 until minOf(RANK_LIMIT, entries.length())) {
                    val name = entries.optJSONObject(i)?.optString("packageName").orEmpty()
                    if (name.isNotBlank()) names.add(name)
                }
            }
        }
        if (names == cached.keys) return cached
        val pm = context.packageManager
        val size = context.dp(32)
        cached = names.associateWith { pkg ->
            cached[pkg] ?: try {
                @Suppress("DEPRECATION")
                val info = pm.getApplicationInfo(pkg, 0)
                val label = runCatching { LanguageUtils.localizedAppLabel(context, info) }
                    .getOrNull().orEmpty().ifBlank { pkg }
                val icon = runCatching { info.loadIcon(pm).toBitmap(size, size) }.getOrNull()
                RankingApp(label, icon)
            } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
                RankingApp(pkg, null)
            } catch (_: RuntimeException) {
                RankingApp(pkg, null)
            }
        }
        return cached
    }
}
