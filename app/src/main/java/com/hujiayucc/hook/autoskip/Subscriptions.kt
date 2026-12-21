package com.hujiayucc.hook.autoskip

import com.hujiayucc.hook.author.access.DeviceAccess

import androidx.core.content.edit
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.CancellationSignal
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.hujiayucc.hook.BuildConfig
import com.hujiayucc.hook.ui.dashboard.DashboardApi
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.security.spec.InvalidKeySpecException
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.concurrent.TimeUnit

internal const val OFFICIAL_URL = "https://fkad.hujiayucc.cn/v5/rules/latest"
internal const val MAX_RULE_BYTES = 10 * 1024 * 1024

internal fun InputStream.limitedText(
    limit: Int,
    tooLarge: String = "Document too large",
    cancellation: CancellationSignal? = null
): String {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(16384)
    while (true) {
        cancellation?.throwIfCanceled()
        val count = read(buf)
        if (count < 0) break
        require(out.size() + count <= limit) { tooLarge }
        out.write(buf, 0, count)
    }
    cancellation?.throwIfCanceled()
    return out.toByteArray().decodeToString(throwOnInvalidSequence = true)
}

internal fun sha256(text: String): String = MessageDigest.getInstance("SHA-256")
    .digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

internal object OfficialRules {
    fun verify(response: JSONObject, key: String, floor: Long, lastHash: String?): String {
        val version = response.getLong("version")
        val content = response.getString("content")
        val hash = sha256(content)
        require(version > 0 && version >= floor && (version != floor || hash == lastHash))
        require(hash == response.getString("sha256"))
        val decode = Base64.getDecoder()
        // Only the public key pinned at build time selects the verifier.
        val spec = X509EncodedKeySpec(decode.decode(key))
        val publicKey = try {
            KeyFactory.getInstance("EC").generatePublic(spec)
        } catch (_: InvalidKeySpecException) {
            KeyFactory.getInstance("RSA").generatePublic(spec)
        }
        val algorithm = if (publicKey is RSAPublicKey) {
            require(publicKey.modulus.bitLength() in 2048..4096)
            "SHA256withRSA"
        } else "SHA256withECDSA"
        val verifier = Signature.getInstance(algorithm)
        verifier.initVerify(publicKey)
        verifier.update("$version\n$hash".toByteArray())
        require(verifier.verify(decode.decode(response.getString("signature"))))
        return content
    }

    fun download(context: Context): String {
        require(BuildConfig.RULE_PUBLIC_KEY.isNotEmpty()) { "Missing rule verification key" }
        val data = DashboardApi(context).request("GET","/v5/rules/latest", authenticated = false)
        val prefs = context.featurePrefs()
        return synchronized(this) {
            val text = verify(data, BuildConfig.RULE_PUBLIC_KEY, prefs.getLong("officialVersion",0),
                prefs.getString("officialHash",null))
            check(prefs.edit().putLong("officialVersion", data.getLong("version"))
                .putString("officialHash", data.getString("sha256")).commit())
            text
        }
    }
}

/** History and active rules are private to :autoskip. All writes run under the rule store lock. */
internal class RuleHistory(context: Context, private val id: String) {
    private val directory = File(context.noBackupFilesDir, "history/${sha256(id)}")
    fun versions() = directory.listFiles().orEmpty().mapNotNull { it.name.toLongOrNull() }.sortedDescending()
    private fun file(version: Long) = File(directory, version.toString())
    fun save(previous: List<AutoSkipRule>) {
        if (previous.isEmpty()) return
        val version = maxOf(System.currentTimeMillis(), (versions().firstOrNull() ?: 0L) + 1)
        val json = JSONArray()
        previous.forEach { json.put(it.toJson()) }
        AutoSkipAtomicFile.writeText(file(version), json.toString())
        versions().drop(5).forEach { AutoSkipAtomicFile.delete(file(it)) }
    }
    fun read(version: Long): List<AutoSkipRule> {
        require(version in versions())
        return JSONArray(AutoSkipAtomicFile.readText(file(version))).rules(AutoSkipRuleSource.SUBSCRIPTION,id)
    }
    fun clear() = versions().forEach { AutoSkipAtomicFile.delete(file(it)) }
}

internal fun conflicts(rules: List<AutoSkipRule>, limit: Int = Int.MAX_VALUE): List<String> {
    val ids = HashSet<String>()
    val matchers = HashMap<Triple<String,String,AutoSkipMatch>, String>()
    return buildList {
        for (rule in rules) {
            if (size >= limit) break
            if (!ids.add(rule.id)) add("ID · ${rule.id.take(160)}")
            if (size >= limit) break
            val first = matchers.putIfAbsent(Triple(rule.packageName,rule.activity,rule.match),rule.id)
            if (first != null && first != rule.id) add("${rule.packageName.take(128)} · ${first.take(160)} / ${rule.id.take(160)}")
        }
    }
}

class DailySkipWorker(context: Context, params: WorkerParameters) : Worker(context,params) {
    override fun doWork(): Result = try {
        val reply = applicationContext.contentResolver.call(FeatureHub.bridge, "daily", null, null)
        if (reply == null || reply.getBoolean("retry")) Result.retry() else Result.success()
    } catch (_: Exception) { Result.retry() }

    companion object {
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<DailySkipWorker>(24, TimeUnit.HOURS)
                .setInitialDelay(1,TimeUnit.HOURS)
                .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 30,TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork("fkad.maintenance",
                ExistingPeriodicWorkPolicy.KEEP,request)
        }
    }
}

internal object SubscriptionJobs {
    fun run(context: Context): Boolean {
        val prefs = context.featurePrefs()
        val repo = AutoSkipRuleRepository(context)
        AutoSkipHitLogStore.purge(context)
        if (!DeviceAccess.allowed) return false
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return true
        val network = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        val wifi = network?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        var retry = false
        for (source in repo.sources()) {
            if (!DeviceAccess.allowed) return false
            if (!source.enabled || !prefs.getBoolean("auto:${source.id}",false)) continue
            if (prefs.getBoolean("ok:${source.id}",false) &&
                System.currentTimeMillis() - prefs.getLong("checked:${source.id}",0L) in 0 until TimeUnit.HOURS.toMillis(23)) continue
            if (network == null || (!wifi && prefs.getBoolean("wifi:${source.id}",true))) {
                retry = true
                continue
            }
            val result = runCatching {
                val preview = repo.prepare(source.id)
                if (!prefs.getBoolean("auto:${source.id}",false)) return@runCatching null
                if (prefs.getBoolean("wifi:${source.id}",true) &&
                    connectivity.getNetworkCapabilities(connectivity.activeNetwork)
                        ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) return@runCatching null
                if (!DeviceAccess.allowed) return false
                preview.applyUpdate()
            }.getOrNull()
            if (!DeviceAccess.allowed) return false
            if (!prefs.getBoolean("auto:${source.id}",false)) continue
            val success = result?.success == true
            prefs.edit {
                putLong("checked:${source.id}", System.currentTimeMillis())
                putBoolean("ok:${source.id}", success)
            }
            if (!success) retry = true
        }
        if (DeviceAccess.paid && prefs.getBoolean("cloud",false)) {
            val error = if (network == null) java.io.IOException() else
                runCatching { CloudVault(context).automatic() }.exceptionOrNull()
            if (error != null) {
                if (prefs.getString("cloudStatus","") != "conflict") {
                    prefs.edit { putString("cloudStatus", "error") }
                }
                val transient = when (error) {
                    is com.hujiayucc.hook.ui.dashboard.DashboardHttpException -> error.status >= 500 || error.status == 429
                    is java.io.IOException -> true
                    else -> false
                }
                if (transient) retry = true
            }
        }
        return retry
    }
}
