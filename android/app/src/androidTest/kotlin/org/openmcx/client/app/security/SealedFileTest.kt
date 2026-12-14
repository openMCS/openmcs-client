//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.security

import android.content.pm.ApplicationInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** The profile in the app's files is encrypted with a key of the device's own Keystore. */
@RunWith(AndroidJUnit4::class)
class SealedFileTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(context.cacheDir, "sealed-${UUID.randomUUID()}").also { it.mkdirs() }
    private val text = """{"idms": {"password": "correct horse"}}"""

    @After fun cleanUp() { dir.deleteRecursively() }

    private fun File.holds(s: String) = String(readBytes(), Charsets.ISO_8859_1).contains(s)

    @Test fun writtenEncryptedAndReadBack() {
        val file = File(dir, "bundle.json")
        SealedFile.write(file, text)
        assertFalse(file.holds("correct horse"))
        assertFalse(file.holds("password"))
        assertEquals(text, SealedFile.read(file))
        assertEquals(listOf("bundle.json"), dir.list()!!.toList())
    }

    @Test fun aPlainFileIsEncryptedAtItsFirstReading() {
        val file = File(dir, "bundle.json").also { it.writeText(text) }
        assertEquals(text, SealedFile.read(file))
        assertFalse(file.holds("correct horse"))
        assertEquals(text, SealedFile.read(file))
    }

    @Test fun aChangedOrRenamedFileIsRefused() {
        val file = File(dir, "bundle.json")
        SealedFile.write(file, text)
        val other = File(dir, "client.key").also { file.copyTo(it) }
        assertThrows(IllegalStateException::class.java) { SealedFile.read(other) }
        file.writeBytes(file.readBytes().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() })
        assertThrows(IllegalStateException::class.java) { SealedFile.read(file) }
    }

    @Test fun theAppIsNotBackedUp() {
        assertTrue(context.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP == 0)
    }
}
