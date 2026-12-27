package com.wangzan101.mika.swarm

import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.settings.KeystoreKeyCipher
import org.junit.Assert.*
import org.junit.Test
import java.security.KeyStore
import java.util.UUID

class PhoneLinkDeviceTest {
    @Test fun credentialsAndGrantSurviveReopenAsOneEncryptedRecord() {
        val token = UUID.randomUUID().toString()
        val alias = "swarm-test-$token"
        val file = InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir.resolve(alias)
        fun reopen() = PhoneLinkFile(file, KeystoreKeyCipher(alias))
        try {
            val value = PhoneLink("https://example.invalid/", "team", "phone", false, token, "shared note", true)
            reopen().write(value)
            val disk = file.readBytes().decodeToString()
            for (text in listOf(value.server, value.key, value.grant)) assertFalse(disk.contains(text))
            val restored = checkNotNull(reopen().read())
            assertEquals(value.server, restored.server)
            assertEquals(token, restored.key)
            assertEquals(value.grant, restored.grant)
            assertTrue(restored.working)
            reopen().write(null)
            assertNull(reopen().read())
        } finally {
            file.delete()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
        }
    }
}
