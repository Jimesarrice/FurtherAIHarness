package dev.aiharness.device

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FileDigestTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `sha256 matches known vector`() {
        val file = temp.newFile("abc.txt").apply { writeText("abc") }
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            FileDigest.sha256(file),
        )
    }

    @Test
    fun `sha256 of empty file`() {
        val file: File = temp.newFile("empty.bin")
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            FileDigest.sha256(file),
        )
    }
}
