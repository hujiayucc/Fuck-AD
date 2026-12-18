package com.hujiayucc.hook.autoskip

import com.hujiayucc.hook.author.access.DeviceAccess

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.core.content.edit
import com.hujiayucc.hook.ui.dashboard.DashboardApi
import com.hujiayucc.hook.ui.dashboard.DashboardClient
import com.hujiayucc.hook.ui.dashboard.DashboardHttpException
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import org.json.JSONObject
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private fun ByteArray.encoded() = Base64.getEncoder().encodeToString(this)
private fun String.decoded() = Base64.getDecoder().decode(this)

internal object ConfigCrypto {
    fun salt() = ByteArray(16).also { SecureRandom().nextBytes(it) }.encoded()

    fun derive(password: CharArray, salt: String): SecretKey {
        val bytes = ByteArray(32)
        try {
            require(password.size in 12..1024)
            val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withSalt(salt.decoded().also { require(it.size == 16) })
                .withMemoryAsKB(65536).withIterations(3).withParallelism(4).build()
            Argon2BytesGenerator().apply { init(params) }.generateBytes(password,bytes)
            return SecretKeySpec(bytes,"AES")
        } finally {
            bytes.fill(0)
            password.fill('\u0000')
        }
    }

    fun seal(key: SecretKey, data: ByteArray, salt: String, purpose: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,key)
        cipher.updateAAD("fkad/1/$purpose/$salt".toByteArray())
        return JSONObject().put("v",1).put("salt",salt).put("iv",cipher.iv.encoded())
            .put("body",cipher.doFinal(data).encoded()).toString()
    }

    fun open(key: SecretKey, encrypted: String, salt: String, purpose: String): ByteArray {
        val json = JSONObject(encrypted)
        require(json.getInt("v") == 1 && json.getString("salt") == salt)
        val iv = json.getString("iv").decoded()
        require(iv.size == 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,iv))
        cipher.updateAAD("fkad/1/$purpose/$salt".toByteArray())
        return cipher.doFinal(json.getString("body").decoded())
    }
}

internal enum class SyncAction { NONE, UPLOAD, RESTORE, CONFLICT, DELETED }

internal fun syncAction(base: Long, remote: Long, hasCloud: Boolean, localChanged: Boolean): SyncAction = when {
    remote < base -> SyncAction.CONFLICT
    !hasCloud -> SyncAction.DELETED
    base != remote && localChanged -> SyncAction.CONFLICT
    base != remote -> SyncAction.RESTORE
    localChanged -> SyncAction.UPLOAD
    else -> SyncAction.NONE
}

internal class CloudVault(
    context: Context,
    private val token: String? = DashboardApi(context).token,
    private val api: DashboardClient = DashboardApi(context, token)
) {
    private val app = context.applicationContext
    private val settings = app.featurePrefs()
    private val vault = ConfigVault(app)
    private val keys get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun checkSession() {
        if (!DeviceAccess.paid) throw DashboardHttpException(403, JSONObject())
        check(token != null && token == api.token)
    }
    private fun owner(): String {
        if (token == null) throw DashboardHttpException(401,JSONObject())
        checkSession()
        val profile = api.request("GET","/v5/account")
        if (!profile.getBoolean("paid")) throw DashboardHttpException(403,JSONObject())
        return sha256(profile.getString("email").lowercase())
    }

    private fun wrappingKey(create: Boolean): SecretKey {
        val current = keys.getKey(ALIAS,null)
        if (current != null) return current as SecretKey
        check(create)
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return generator.generateKey()
    }

    private fun mark(status: String) {
        settings.edit { putString("cloudStatus", status) }
    }

    private fun remember(account: String, salt: String, key: SecretKey, version: Long, hash: String) {
        checkSession()
        val wrapped = ConfigCrypto.seal(wrappingKey(true),key.encoded,salt,"key/$account")
        check(settings.edit().putString("cloudOwner",account).putString("cloudSalt",salt)
            .putString("cloudKey",wrapped).putLong("cloudVersion",version).putString("cloudHash",hash)
            .putString("cloudStatus","ok").putLong("cloudTime",System.currentTimeMillis())
            .putBoolean("cloud",true).commit())
    }

    private fun upload(account: String, version: Long, key: SecretKey, salt: String, config: String): Long {
        val text = ConfigCrypto.seal(key,config.toByteArray(),salt,"sync/$account")
        require(text.length <= 4 * 1024 * 1024)
        checkSession()
        return try {
            api.request("PUT","/v5/sync",JSONObject().put("version",version).put("ciphertext",text)).getLong("version")
        } catch (error: DashboardHttpException) {
            if (error.status == 409) mark("conflict")
            throw error
        }
    }

    private fun decrypt(key: SecretKey, data: String, salt: String, account: String): PortableConfig {
        val bytes = ConfigCrypto.open(key,data,salt,"sync/$account")
        require(bytes.size <= MAX_CONFIG_BYTES)
        return PortableConfig(JSONObject(String(bytes,Charsets.UTF_8)))
    }

    class Preview(val local: PortableConfig, val remote: PortableConfig?, val version: Long,
                  val apply: (keepLocal: Boolean) -> Unit)

    fun preview(password: CharArray): Preview = try {
        synchronized(lock) {
            val account = owner()
            val response = api.request("GET","/v5/sync")
            val version = response.getLong("version")
            val text = if (response.isNull("ciphertext")) null else response.getString("ciphertext")
            val salt = text?.let { JSONObject(it).getString("salt") } ?: ConfigCrypto.salt()
            val key = ConfigCrypto.derive(password,salt)
            val remote = text?.let { decrypt(key,it,salt,account) }
            val local = vault.export()
            val hash = sha256(local)
            Preview(PortableConfig(JSONObject(local)),remote,version) { keepLocal ->
                synchronized(lock) {
                    checkSession()
                    check(sha256(vault.export()) == hash)
                    if (keepLocal) {
                        val updated = upload(account,version,key,salt,local)
                        remember(account,salt,key,updated,hash)
                    } else {
                        val fresh = api.request("GET","/v5/sync")
                        check(fresh.getLong("version") == version && fresh.getString("ciphertext") == text)
                        checkSession()
                        vault.restore(requireNotNull(remote),hash)
                        remember(account,salt,key,version,sha256(vault.export()))
                    }
                }
            }
        }
    } finally { password.fill('\u0000') }

    fun automatic() = synchronized(lock) {
        if (!settings.getBoolean("cloud",false)) return@synchronized
        val account = owner()
        if (account != settings.getString("cloudOwner",null)) {
            mark("account")
            return@synchronized
        }
        val response = api.request("GET","/v5/sync")
        val version = response.getLong("version")
        val local = vault.export()
        val hash = sha256(local)
        val action = syncAction(settings.getLong("cloudVersion",-1),version,
            !response.isNull("ciphertext"),hash != settings.getString("cloudHash",null))
        when (action) {
            SyncAction.DELETED -> { disable(); return@synchronized }
            SyncAction.CONFLICT -> { mark("conflict"); return@synchronized }
            SyncAction.NONE -> { mark("ok"); return@synchronized }
            else -> Unit
        }
        val salt = requireNotNull(settings.getString("cloudSalt",null))
        val wrapped = requireNotNull(settings.getString("cloudKey",null))
        val key = SecretKeySpec(ConfigCrypto.open(wrappingKey(false),wrapped,salt,"key/$account"),"AES")
        if (action == SyncAction.UPLOAD) {
            remember(account,salt,key,upload(account,version,key,salt,local),hash)
        } else {
            val config = decrypt(key,response.getString("ciphertext"),salt,account)
            checkSession()
            vault.restore(config,hash)
            remember(account,salt,key,version,sha256(vault.export()))
        }
    }

    fun disable() = synchronized(lock) {
        check(settings.edit().putBoolean("cloud",false).remove("cloudKey").remove("cloudOwner")
            .remove("cloudSalt").remove("cloudVersion").remove("cloudHash").remove("cloudStatus")
            .remove("cloudTime").commit())
        keys.deleteEntry(ALIAS)
    }

    fun deletion(): () -> Unit {
        owner()
        val version = api.request("GET","/v5/sync").getLong("version")
        return {
            synchronized(lock) {
                checkSession()
                api.request("DELETE","/v5/sync?version=$version")
                disable()
            }
        }
    }

    private companion object {
        const val ALIAS = "fkad-config-wrap-v1"
        val lock = Any()
    }
}
