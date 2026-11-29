package com.wae.edge

import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.File

class ResumableModelDownloaderValidationTest {
    @Test(expected = IllegalArgumentException::class)
    fun rejectsInsecureDownloadUrlsBeforeCreatingStagingFiles() {
        runBlocking {
            val staging = File("build/test-download-insecure")
            staging.deleteRecursively()

            ResumableModelDownloader(staging).download(
                url = "http://example.invalid/model.gguf",
                fileName = "model.gguf"
            )
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsPathTraversalInDownloadFilename() {
        runBlocking {
            val staging = File("build/test-download-traversal")
            staging.deleteRecursively()

            ResumableModelDownloader(staging).download(
                url = "https://example.invalid/model.gguf",
                fileName = "../model.gguf"
            )
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonPositiveExpectedModelSizeBeforeNetworkAccess() {
        runBlocking {
            ResumableModelDownloader(File("build/test-download-size")).download(
                url = "https://example.invalid/model.gguf",
                fileName = "model.gguf",
                expectedSizeBytes = 0L
            )
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsFilenameWithWhitespace() {
        runBlocking {
            val staging = File("build/test-download-whitespace")
            staging.deleteRecursively()

            ResumableModelDownloader(staging).download(
                url = "https://example.invalid/model file.gguf",
                fileName = "model file.gguf"
            )
        }
    }
}
