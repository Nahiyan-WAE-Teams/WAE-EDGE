package com.wae.edge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCompatibilityTest {
    private val sixGbDevice = DeviceProfile(
        manufacturer = "Test",
        device = "test",
        model = "Test device",
        androidVersion = "15",
        sdkInt = 35,
        soc = "Test SoC",
        hardware = "test",
        cpuCores = 8,
        supportedAbis = listOf("arm64-v8a"),
        totalRamBytes = 6L * 1024L * 1024L * 1024L,
        availableRamBytes = 4L * 1024L * 1024L * 1024L,
        availableStorageBytes = 20L * 1024L * 1024L * 1024L,
        vulkanAdvertised = true,
        vulkanLevel = 1
    )

    @Test
    fun smallModelIsRecommended() {
        val result = ModelCompatibility.assess(1L * 1024L * 1024L * 1024L, sixGbDevice)
        assertEquals(RecommendationLevel.RECOMMENDED, result.level)
        assertTrue(result.estimatedWorkingSetBytes!! > 0L)
    }

    @Test
    fun mediumModelIsPossible() {
        val result = ModelCompatibility.assess(2L * 1024L * 1024L * 1024L, sixGbDevice)
        assertEquals(RecommendationLevel.POSSIBLE, result.level)
    }

    @Test
    fun oversizedModelIsNotRecommendedButStillAssessed() {
        val result = ModelCompatibility.assess(4L * 1024L * 1024L * 1024L, sixGbDevice)
        assertEquals(RecommendationLevel.NOT_RECOMMENDED, result.level)
    }

    @Test
    fun missingSizeIsUnknown() {
        val result = ModelCompatibility.assess(null, sixGbDevice)
        assertEquals(RecommendationLevel.UNKNOWN, result.level)
        assertNull(result.estimatedWorkingSetBytes)
    }

    @Test
    fun extremelyLargeModelSizeDoesNotOverflowIntoRecommended() {
        val result = ModelCompatibility.assess(Long.MAX_VALUE, sixGbDevice)
        assertEquals(RecommendationLevel.NOT_RECOMMENDED, result.level)
        assertEquals(Long.MAX_VALUE, result.estimatedWorkingSetBytes)
    }
}

class HuggingFaceRepositoryTest {
    @Test
    fun downloadUrlEncodesPathSegmentsWithoutEncodingSeparators() {
        val url = HuggingFaceRepository().downloadUrl(
            "Qwen/Qwen2.5",
            "quantized files/model q4_k_m.gguf"
        )
        assertEquals(
            "https://huggingface.co/Qwen/Qwen2.5/resolve/main/quantized%20files/model%20q4_k_m.gguf",
            url
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMalformedRepositoryId() {
        HuggingFaceRepository().downloadUrl("../private", "model.gguf")
    }
}
