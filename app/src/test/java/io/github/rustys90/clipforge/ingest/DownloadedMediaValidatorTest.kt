package io.github.rustys90.clipforge.ingest

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadedMediaValidatorTest {
    private fun tempFile(bytes: ByteArray): File {
        val file = File.createTempFile("media-validator-", ".bin")
        file.writeBytes(bytes)
        file.deleteOnExit()
        return file
    }

    @Test fun rejectsEmptyAndTinyFiles() {
        assertFalse(DownloadedMediaValidator.isValid(tempFile(byteArrayOf())))
        assertFalse(DownloadedMediaValidator.isValid(tempFile(ByteArray(128))))
    }

    @Test fun acceptsMp4FtypSignature() {
        val bytes = ByteArray(2048)
        "ftyp".toByteArray(Charsets.US_ASCII).copyInto(bytes, 4)
        assertTrue(DownloadedMediaValidator.isValid(tempFile(bytes)))
    }

    @Test fun acceptsWebmMatroskaSignature() {
        val bytes = ByteArray(2048)
        byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()).copyInto(bytes)
        assertTrue(DownloadedMediaValidator.isValid(tempFile(bytes)))
    }

    @Test fun acceptsTransportStreamSyncBytes() {
        val bytes = ByteArray(2048)
        bytes[0] = 0x47
        bytes[188] = 0x47
        bytes[376] = 0x47
        assertTrue(DownloadedMediaValidator.isValid(tempFile(bytes)))
    }

    @Test fun rejectsHtmlAndRandomData() {
        assertFalse(DownloadedMediaValidator.isValid(tempFile("<html>".toByteArray().copyOf(2048))))
        assertFalse(DownloadedMediaValidator.isValid(tempFile(ByteArray(2048) { 0x21 })))
    }
}
