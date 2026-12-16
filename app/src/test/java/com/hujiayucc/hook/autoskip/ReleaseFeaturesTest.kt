package com.hujiayucc.hook.autoskip

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class ReleaseFeaturesTest {
    private fun reject(work: () -> Unit) {
        assertTrue("Invalid data was accepted",runCatching(work).isFailure)
    }

    private fun config(): JSONObject = JSONObject()
        .put("schema",1).put("mode","whitelist")
        .put("autoSkipEnabledPackages",JSONArray().put("com.example.one"))
        .put("autoSkipBlockedPackages",JSONArray())
        .put(AutoSkipSettings.MANUALLY_EXCLUDED,JSONArray())
        .put("disabled",JSONArray().put("disabled")).put("local",JSONArray())
        .put("features",JSONObject().put("cooldown:com.example.one",1000))
        .put("sdk",JSONObject()).put("feeds",JSONArray())

    @Test fun portableConfigurationRejectsUnknownFlagsAndPrivilegeEscalation() {
        assertEquals(1,PortableConfig(config()).disabled.size)
        reject { PortableConfig(config().put("features",JSONObject().put("autoSkipUseRootInput",true))) }
        reject { PortableConfig(config().put("features",JSONObject().put("cloud",true))) }
        reject { PortableConfig(config().put("features",JSONObject().put("cooldown:abc",-1))) }
        reject { PortableConfig(config().put("schema",2)) }
        reject { PortableConfig(config().put("mode","all")) }
        reject { PortableConfig(config().put("local",JSONArray().put(JSONObject().put("id","empty")))) }
    }

    @Test fun sensitiveFeedLocationsStayOnDevice() {
        assertTrue(publicFeed(OFFICIAL_URL))
        assertTrue(publicFeed("https://raw.githubusercontent.com/demo/app/main/rules.json"))
        listOf("http://example.org/","https://user:pwd@example.org/rules.json",
            "https://example.org/rules.json?token=abc","https://example.org/private/token123/rules.json",
            "https://example.org/#abc","https://example.org:8080/").forEach { url ->
            assertFalse(publicFeed(url))
            reject { PortableConfig(config().put("feeds",JSONArray().put(JSONObject().put("url",url).put("enabled",true)))) }
        }
    }

    @Test fun restoreKeepsGkdExclusionsWhenAnotherDeviceHasDifferentSourceIds() {
        val source = AutoSkipRuleSourceConfig("source.existing",OFFICIAL_URL,true,1,"")
        val json = config().put("feeds",JSONArray().put(JSONObject().put("id","source.original")
            .put("url",OFFICIAL_URL).put("enabled",true)))
            .put("features",JSONObject().put("except:example.pkg",JSONArray().put("source.original.example.pkg.2")))
            .put("disabled",JSONArray().put("source.original.example.pkg.1").put("local.id"))
        val config = PortableConfig(json)
        assertEquals("source.original",config.mapSources(emptyList()).feeds.single().id)
        val mapped = config.mapSources(listOf(source))
        assertEquals(setOf("source.existing.example.pkg.1","local.id"),mapped.disabled)
        assertEquals("source.existing.example.pkg.2",mapped.features.getJSONArray("except:example.pkg").getString(0))
        assertEquals("source.existing",mapped.feeds.single().id)
    }

    @Test fun signedRulesRequireTrustedKeyExactVersionAndContent() {
        val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val pub = Base64.getEncoder().encodeToString(keys.public.encoded)
        val content = """[{"name":"测试"}]"""
        val hash = sha256(content)
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(keys.private)
            update("25\n$hash".toByteArray())
            Base64.getEncoder().encodeToString(sign())
        }
        val data = JSONObject().put("version",25L).put("content",content).put("sha256",hash).put("signature",signature)
        assertEquals(content,OfficialRules.verify(data,pub,24,null))
        assertEquals(content,OfficialRules.verify(data,pub,25,hash))
        reject { OfficialRules.verify(data,pub,26,null) }
        reject { OfficialRules.verify(data,pub,25,"different") }
        reject { OfficialRules.verify(data,"",0,null) }
        reject { OfficialRules.verify(data.put("version",26),pub,0,null) }
        reject { OfficialRules.verify(data.put("version",25).put("content","[]"),pub,0,null) }
    }

    @Test fun authenticatedEncryptionBindsAccountSaltAndData() {
        val salt = ConfigCrypto.salt()
        val password = "test-only-passphrase".toCharArray()
        val key = ConfigCrypto.derive(password,salt)
        assertTrue(password.all { it == '\u0000' })
        assertEquals(32,key.encoded.size)
        val data = config().toString().toByteArray()
        val text = ConfigCrypto.seal(key,data,salt,"sync/a")
        assertFalse(text.contains("com.example.one"))
        assertNotEquals(text,ConfigCrypto.seal(key,data,salt,"sync/a"))
        val otherDevice = ConfigCrypto.derive("test-only-passphrase".toCharArray(),salt)
        assertArrayEquals(data,ConfigCrypto.open(otherDevice,text,salt,"sync/a"))
        reject { ConfigCrypto.open(key,text,salt,"sync/b") }
        reject { ConfigCrypto.open(key,text,ConfigCrypto.salt(),"sync/a") }
        val corrupted = JSONObject(text)
        val bytes = Base64.getDecoder().decode(corrupted.getString("body"))
        bytes[0] = (bytes[0].toInt() xor 1).toByte()
        corrupted.put("body",Base64.getEncoder().encodeToString(bytes))
        reject { ConfigCrypto.open(key,corrupted.toString(),salt,"sync/a") }
    }

    @Test fun noAutomaticOverwriteOnConflictRollbackOrDeletion() {
        assertEquals(SyncAction.CONFLICT,syncAction(3,4,true,true))
        assertEquals(SyncAction.CONFLICT,syncAction(3,2,true,false))
        assertEquals(SyncAction.DELETED,syncAction(3,4,false,true))
        assertEquals(SyncAction.RESTORE,syncAction(3,4,true,false))
        assertEquals(SyncAction.UPLOAD,syncAction(3,3,true,true))
        assertEquals(SyncAction.NONE,syncAction(3,3,true,false))
    }

    @Test fun onlyDisappearanceCountsAsConfirmed() {
        assertEquals("confirmed",verificationKind("ok; verified: target disappeared"))
        assertEquals("changed",verificationKind("ok; verified: window changed"))
        assertEquals("failed",verificationKind("ok; verified: target still visible"))
        assertEquals("unverified",verificationKind("ok"))
        assertEquals("failed",verificationKind("failed"))
    }

    @Test fun duplicateSubscriptionIdsAreRejectedAndOverlapIsReported() {
        val rule = AutoSkipRule("a","demo",true,"sample.pkg","*",0,3000,0,
            AutoSkipMatch(text=listOf("Skip")),AutoSkipAction(),AutoSkipRuleSource.SUBSCRIPTION,"sample")
        val json = JSONArray().put(rule.toJson()).put(rule.toJson()).toString()
        assertTrue(AutoSkipRuleParser.parseRules(json,AutoSkipRuleSource.SUBSCRIPTION,"sample").isEmpty())
        assertEquals(2,conflicts(listOf(rule,rule,rule.copy(id="b"))).size)
        assertTrue(conflicts(listOf(rule,rule.copy(id="c",packageName="other.pkg"))).isEmpty())
    }
}
