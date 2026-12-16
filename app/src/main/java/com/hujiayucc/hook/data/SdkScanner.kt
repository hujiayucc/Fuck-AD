package com.hujiayucc.hook.data

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.core.content.edit
import com.hujiayucc.hook.utils.LanguageUtils
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.schedulers.Schedulers
import java.util.concurrent.atomic.AtomicLong

internal data class SdkScanProgress(
    val processed: Int,
    val total: Int,
    val items: List<Item2>? = null,
    val complete: Boolean = false
)

internal class SdkScanner(private val context: Context) {
    private val pm = context.packageManager
    private val prefixes = SdkHookerConfig.sdkComponentPrefixes
    private val signature = prefixes.entries.joinToString("|") { it.key + ":" + it.value.joinToString(",") }

    @Suppress("DEPRECATION")
    fun scan(): Observable<SdkScanProgress> = Observable.defer {
        val ticket = latestScan.incrementAndGet()
        val prefs = context.getSharedPreferences("sdk_scan_cache", Context.MODE_PRIVATE)
        val cache = SdkScanCache(signature, LanguageUtils.appLanguageSignature())
        val installed = pm.getInstalledPackages(0).asSequence()
            .filter { pkg -> pkg.applicationInfo?.let { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 } == true }
            .associateBy { it.packageName }
        val stamps = installed.mapValues { (_, pkg) -> pkg.stamp() }
        val records = cache.reusable(prefs.getString(SNAPSHOT, null), stamps).toMutableMap()
        val items = records.mapNotNull { (pkg, record) -> item(pkg, record, installed.getValue(pkg)) }.toMutableList()
        val pending = installed.keys - records.keys
        val total = pending.size
        var processed = 0
        var lastProgress = 0L

        val start = Observable.just(SdkScanProgress(0, total, items.toList()))
        val updates = Observable.fromIterable(pending)
            .concatMapEager({ pkg ->
                Observable.fromCallable { pkg to scanPackage(pkg, stamps.getValue(pkg)) }
                    .subscribeOn(Schedulers.io())
            }, Runtime.getRuntime().availableProcessors().coerceIn(2, 4), 16)
            .doOnNext { (pkg, record) ->
                if (record != null) {
                    records[pkg] = record
                    item(pkg, record, installed.getValue(pkg))?.let(items::add)
                }
                processed++
            }
            .filter {
                val now = SystemClock.uptimeMillis()
                if (now - lastProgress < 60L) false else {
                    lastProgress = now
                    true
                }
            }
            .map { SdkScanProgress(processed, total) }

        val finish = Observable.fromCallable {
            // Never write a cancelled scan or send this derived cache through the framework service.
            val serialized = cache.encode(records)
            synchronized(latestScan) {
                if (ticket == latestScan.get() && prefs.getString(SNAPSHOT, null) != serialized) {
                    prefs.edit { putString(SNAPSHOT, serialized) }
                }
            }
            SdkScanProgress(total, total, items.toList(), complete = true)
        }
        Observable.concat(start, updates, finish)
    }

    @Suppress("DEPRECATION")
    private fun scanPackage(packageName: String, stamp: PackageStamp): SdkScanRecord? {
        return try {
            val info = pm.getPackageInfo(packageName, PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES)
            if (info.stamp() != stamp) return null
            val app = info.applicationInfo ?: return null
            val components = buildList {
                info.activities?.forEach { add(it.name) }
                info.services?.forEach { add(it.name) }
            }
            val hits = prefixes.filterValues { entries ->
                entries.any { prefix -> components.any { name -> name.startsWith(prefix) } }
            }.keys.toList()
            val label = if (hits.isEmpty()) "" else LanguageUtils.localizedAppLabel(context, app)
            SdkScanRecord(stamp, label, hits)
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: RuntimeException) {
            // A transient PackageManager failure is not evidence that a package has no SDK.
            null
        }
    }

    private fun item(pkg: String, record: SdkScanRecord, info: PackageInfo): Item2? {
        if (record.sdkIds.isEmpty()) return null
        val icon = runCatching { pm.getApplicationIcon(requireNotNull(info.applicationInfo)) }
            .getOrElse { pm.defaultActivityIcon }
        return Item2(record.name, pkg, SdkHookerConfig.actionText(record.sdkIds), record.sdkIds, icon)
    }

    private fun PackageInfo.stamp() = PackageStamp(longVersionCode, lastUpdateTime)

    private companion object {
        const val SNAPSHOT = "snapshot_v2"
        val latestScan = AtomicLong()
    }
}
