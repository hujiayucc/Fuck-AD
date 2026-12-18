package com.hujiayucc.hook.access

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hujiayucc.hook.author.DeviceKey
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyFactory
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** Exercise AndroidKeyStore only in the isolated QA application, without an account or network. */
@RunWith(AndroidJUnit4::class)
class DeviceKeyInstrumentedTest {
    @Test fun nonExportableKeySignsAndSurvivesReopening() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName == "com.hujiayucc.hook.verification")
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "fkad_author_device_v4"
        assumeTrue(!store.containsAlias(alias))
        assertNull(DeviceKey.currentThumbprint())
        try {
            val encoded = Base64.getDecoder().decode(DeviceKey.publicKey())
            val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(encoded))
            assertArrayEquals(encoded, store.getCertificate(alias).publicKey.encoded)
            assertNull(store.getKey(alias, null).encoded)
            assertEquals(digest(encoded), DeviceKey.currentThumbprint())
            val body = "{}".toByteArray()
            val path = "/v5/authorization/login"
            val headers = DeviceKey.headers("POST", path, body, null, "local", 123L)
            val message = listOf("FKAD-DEVICE-4", "POST", path, digest(body), "", "local", "123",
                headers.getValue("X-Device-Id")).joinToString("\n")
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(key)
            verifier.update(message.toByteArray())
            assertTrue(verifier.verify(Base64.getUrlDecoder().decode(headers.getValue("X-Device-Proof"))))
            assertArrayEquals(encoded, Base64.getDecoder().decode(DeviceKey.publicKey()))
        } finally {
            store.deleteEntry(alias)
        }
        assertNull(DeviceKey.currentThumbprint())
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
}
