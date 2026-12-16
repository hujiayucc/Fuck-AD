package com.hujiayucc.hook.data

import org.json.JSONArray
import org.json.JSONObject

internal data class PackageStamp(val versionCode: Long, val lastUpdateTime: Long)
internal data class SdkScanRecord(val stamp: PackageStamp, val name: String, val sdkIds: List<String>)

/** Empty hits are successful scans too. A failed lookup has no record and must be retried. */
internal class SdkScanCache(private val signature: String, private val language: String) {
    fun reusable(raw: String?, installed: Map<String, PackageStamp>): Map<String, SdkScanRecord> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val root = JSONObject(raw)
            if (root.getString("signature") != signature || root.getString("language") != language) {
                return emptyMap()
            }
            val packages = root.getJSONObject("packages")
            buildMap {
                for ((name, current) in installed) {
                    val row = packages.optJSONObject(name) ?: continue
                    val stamp = PackageStamp(row.getLong("version"), row.getLong("updated"))
                    if (stamp != current) continue
                    val hits = row.getJSONArray("ids")
                    put(name, SdkScanRecord(stamp, row.getString("name"), List(hits.length()) { hits.getString(it) }))
                }
            }
        }.getOrDefault(emptyMap())
    }

    fun encode(records: Map<String, SdkScanRecord>): String {
        val packages = JSONObject()
        records.forEach { (name, record) ->
            packages.put(name, JSONObject()
                .put("version", record.stamp.versionCode)
                .put("updated", record.stamp.lastUpdateTime)
                .put("name", record.name)
                .put("ids", JSONArray(record.sdkIds)))
        }
        return JSONObject()
            .put("signature", signature)
            .put("language", language)
            .put("packages", packages)
            .toString()
    }
}
