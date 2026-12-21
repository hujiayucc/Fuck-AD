package com.hujiayucc.hook.autoskip

import com.hujiayucc.hook.author.access.DeviceAccess

import android.app.PendingIntent
import androidx.core.content.edit
import androidx.core.net.toUri
import com.hujiayucc.hook.BuildConfig
import com.hujiayucc.hook.R
import android.content.*
import android.database.Cursor
import android.net.Uri
import android.os.*
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.hujiayucc.hook.ui.dashboard.SessionProvider
import org.json.JSONObject
import java.util.concurrent.Executors

object FeatureHub {
    val bridge: Uri = "content://${BuildConfig.APPLICATION_ID}.skip".toUri()
    private val pool = Executors.newSingleThreadExecutor()

    internal fun requestNotificationRefresh(context: Context) {
        val app = context.applicationContext
        pool.execute {
            runCatching { app.contentResolver.call(bridge, "refreshNotification", null, null) }
                .onFailure { android.util.Log.w("AutoSkip", "Could not refresh the service notification", it) }
        }
    }

    fun summary(context: Context): JSONObject = JSONObject(
        context.contentResolver.call(bridge, "summary", null, null)?.getString("body") ?: "{}"
    )

    fun guideAccessibility(activity: AppCompatActivity) {
        val component = ComponentName(activity, AutoSkipAccessibilityService::class.java).flattenToString()
        if (com.hujiayucc.hook.utils.PrivilegedPermissionGrantor.isAccessibilityServiceEnabled(activity, component)) return
        MaterialAlertDialogBuilder(activity).setMessage(R.string.watch_guide)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.auto_skip_open_accessibility_settings) { _, _ ->
                if (AutoSkipSettings.isEnabled(activity) && DeviceAccess.allowed) {
                    runCatching { activity.startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                        .onFailure { android.widget.Toast.makeText(activity, R.string.watch_guide, android.widget.Toast.LENGTH_LONG).show() }
                }
            }.show()
    }

    fun showPause(activity: AppCompatActivity) {
        val labels = listOf(activity.getString(R.string.dashboard_resume),activity.getString(R.string.dashboard_pause_5),
            activity.getString(R.string.dashboard_pause_15), activity.getString(R.string.dashboard_pause_60),
            activity.getString(R.string.dashboard_pause_manual))
        MaterialAlertDialogBuilder(activity).setTitle(activity.getString(R.string.dashboard_auto))
            .setItems(labels.toTypedArray()) { _, i ->
                pool.execute {
                    runCatching {
                        activity.contentResolver.call(bridge, "pause", listOf(0,5,15,60,-1)[i].toString(), null)
                    }.onSuccess {
                        activity.runOnUiThread {
                            if (!activity.isFinishing && !activity.isDestroyed) {
                                android.widget.Toast.makeText(activity, labels[i], android.widget.Toast.LENGTH_SHORT).show()
                                activity.recreate()
                            }
                        }
                    }
                }
            }.show()
    }

    internal fun intent(context: Context, page: String) =
        Intent(context, ControlCenterActivity::class.java).putExtra("page", page)
    fun openLogs(context: Context) = context.startActivity(intent(context,"logs"))
    fun openApp(context: Context, packageName: String) =
        context.startActivity(intent(context,"app").putExtra("pkg",packageName))
    fun openPrivacy(context: Context) = context.startActivity(intent(context,"privacy"))
    fun openBackup(context: Context) = context.startActivity(intent(context,"backup"))
    fun openDaemonLogs(context: Context) = context.startActivity(intent(context, "daemonLogs"))
    fun openSubscriptions(context: Context) = context.startActivity(intent(context,"subscriptions"))
}

internal object SkipPolicy {
    @Volatile var invalidate: (() -> Unit)? = null
    @Volatile var revision = 0L
    @Volatile var latestPreview: String = ""
    @Synchronized fun changed() {
        revision++
        invalidate?.invoke()
    }

    fun paused(c: Context) = c.featurePrefs().getLong("pause", 0) > System.currentTimeMillis()
    fun dry(c: Context) = c.featurePrefs().getBoolean("dry", false)
    fun pause(c: Context, minutes: Int) {
        if (minutes == 0 && !DeviceAccess.allowed) return
        val until = when (minutes) {
            -1 -> Long.MAX_VALUE
            0 -> 0L
            else -> System.currentTimeMillis() + minutes * 60000L
        }
        c.featurePrefs().edit { putLong("pause", until) }
        AutoSkipKeepAliveCoordinator.sync(c)
        changed()
        AutoSkipAccessibilityService.refreshConnectedNotification()
        runCatching { TileService.requestListeningState(c, ComponentName(c, SkipTile::class.java)) }
            .onFailure { android.util.Log.w("AutoSkip", "Could not refresh the Quick Settings tile") }
    }

    fun allowApp(c: Context, pkg: String): Boolean {
        val p = c.featurePrefs()
        return DeviceAccess.allowed && !paused(c) && !p.getBoolean("protected:$pkg", false) &&
            p.getLong("until:$pkg",0) <= System.currentTimeMillis() &&
            p.getBoolean("active:$pkg",true)
    }

    fun allowRule(c: Context, pkg: String, rule: AutoSkipRule): Boolean {
        val p = c.featurePrefs()
        return p.getBoolean("source:$pkg:${rule.source.name}",true) &&
            rule.id !in p.getStringSet("except:$pkg", emptySet()).orEmpty()
    }
}

abstract class CallProvider : ContentProvider() {
    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
}

/** Only this process reads and commits the skip store. */
class SkipBridge : CallProvider() {
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        check(Binder.getCallingUid() == android.os.Process.myUid())
        val c = requireNotNull(context)
        return Bundle().apply {
            when (method) {
                "syncPolicy" -> putBoolean("published", AutoSkipKeepAliveCoordinator.publishAndWait(c))
                "keepAlive" -> putAll(KeepAliveState.live(c).bundle())
                "refreshNotification" -> AutoSkipAccessibilityService.refreshConnectedNotification()
                "pause" -> SkipPolicy.pause(c, requireNotNull(arg).toInt())
                "forgetCloud" -> CloudVault(c).disable()
                "daily" -> putBoolean("retry", !DeviceAccess.ready || SubscriptionJobs.run(c))
                "summary" -> {
                    val view = AutoSkipRuleRepository(c).viewState()
                    val data = AutoSkipHitLogStore.summary(c)
                        .put("rules",view.rules.size).put("sources",view.sources.size)
                        .put("enabled",AutoSkipSettings.isEnabled(c)).put("paused",SkipPolicy.paused(c))
                        .put("serviceRequested", AutoSkipSettings.serviceRequested(c))
                        .put("dry",SkipPolicy.dry(c))
                    DaemonDiagnostics.read(c).takeIf { it.alert }?.let { data.put("daemon", it.serviceAlert?.let(c::getString) ?: it.summary) }
                    putString("body",data.toString())
                }
                else -> throw IllegalArgumentException("Unknown operation")
            }
        }
    }
}

/** No caller-supplied package, event count, settings, query or readback. Shared UIDs fail closed. */
class ModuleCountProvider : CallProvider() {
    private val throttle = android.util.LruCache<Int, Long>(256)
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != "dismissed" || arg != null || extras != null) return null
        val uid = Binder.getCallingUid()
        val now = SystemClock.elapsedRealtime()
        synchronized(throttle) {
            if (now - (throttle.get(uid) ?: -5000L) < 1500) return null
            throttle.put(uid,now)
        }
        val c = context ?: return null
        runCatching {
            val pkg = c.packageManager.getPackagesForUid(uid)?.singleOrNull() ?: return null
            if (pkg != callingPackage || c.packageName == pkg || !c.featurePrefs().getBoolean("stats",true)) return null
            // Only the main process receives the framework binder. Do not forward the caller's identity.
            val identity = Binder.clearCallingIdentity()
            val allowed = try {
                SessionProvider.inScope(c, pkg)
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
            if (allowed) AutoSkipHitLogStore.module(c, pkg)
        }
        return null
    }
}

class SkipPauseReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!DeviceAccess.allowed || !AutoSkipSettings.isEnabled(context)) return
        SkipPolicy.pause(context, if (SkipPolicy.paused(context)) 0 else 15)
    }
    companion object {
        fun action(c: Context) = PendingIntent.getBroadcast(c, 308, Intent(c, SkipPauseReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }
}

class SkipTile : TileService() {
    override fun onStartListening() { super.onStartListening(); render() }
    override fun onClick() {
        super.onClick()
        if (!DeviceAccess.allowed || !AutoSkipSettings.isEnabled(this)) return render()
        SkipPolicy.pause(this, if (SkipPolicy.paused(this)) 0 else -1)
        render()
    }
    private fun render() {
        val paused = SkipPolicy.paused(this)
        qsTile?.apply {
            val disabled = !AutoSkipSettings.isEnabled(this@SkipTile)
            state = if (!DeviceAccess.allowed || disabled) Tile.STATE_UNAVAILABLE else if (paused) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
            label = if (disabled) getString(R.string.watch_inactive) else if (paused) getString(R.string.skip_extra_resume_auto_skip) else getString(R.string.skip_extra_pause_auto_skip)
            updateTile()
        }
    }
}
