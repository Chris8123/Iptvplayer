package de.iptvplayer.app

import de.iptvplayer.app.media.isInside
import de.iptvplayer.app.media.safeLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MediaPathGuardTest {
    @Test
    fun blocksTraversalAndSymlinks() {
        val base = Files.createTempDirectory("fv").toFile()
        val root = File(base, "root").apply { mkdirs() }
        val secret = File(base, "secret").apply { mkdirs() }
        File(secret, "a.mp4").writeText("x")
        File(root, "sub").mkdirs()
        Files.createSymbolicLink(File(root, "link").toPath(), secret.toPath())
        Files.createSymbolicLink(File(root, "sub/file.mp4").toPath(), File(secret, "a.mp4").toPath())
        File(base, "root-evil").mkdirs()

        assertTrue(isInside(root, root))
        assertTrue(isInside(root, File(root, "sub")))
        assertFalse(isInside(root, File(root, "../secret")))
        assertFalse(isInside(root, File(root, "sub/../../secret/a.mp4")))
        assertFalse(isInside(root, File(root, "link")))
        assertFalse(isInside(root, File(root, "link/a.mp4")))
        assertFalse(isInside(root, File(root, "sub/file.mp4")))
        assertFalse(isInside(root, File(base, "root-evil")))
        assertFalse(isInside(root, base))
        base.deleteRecursively()
    }

    @Test
    fun labelsLoseSpoofingCharacters() {
        assertEquals("filemp4", safeLabel("file\u202Emp4"))
        assertEquals("ab", safeLabel("a\u0000b\u200B"))
        assertEquals(255, safeLabel("x".repeat(400)).length)
    }
}
