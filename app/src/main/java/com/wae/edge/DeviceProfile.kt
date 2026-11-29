package com.wae.edge

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.content.pm.PackageManager
import java.util.Locale

data class DeviceProfile(
    val manufacturer: String,
    val device: String,
    val model: String,
    val androidVersion: String,
    val sdkInt: Int,
    val soc: String,
    val hardware: String,
    val cpuCores: Int,
    val supportedAbis: List<String>,
    val totalRamBytes: Long,
    val availableRamBytes: Long,
    val availableStorageBytes: Long,
    val vulkanAdvertised: Boolean,
    val vulkanLevel: Int?
) {
    val totalRamGb: Double get() = totalRamBytes / 1_073_741_824.0
    val availableRamGb: Double get() = availableRamBytes / 1_073_741_824.0
    val availableStorageGb: Double get() = availableStorageBytes / 1_073_741_824.0

    companion object {
        fun detect(context: Context): DeviceProfile {
            val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val memory = ActivityManager.MemoryInfo()
            activityManager.getMemoryInfo(memory)
            val stat = StatFs(context.filesDir.absolutePath)
            val pm = context.packageManager
            val hasVulkan = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL)
            } else false
            val vulkanLevel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL)
            ) {
                try {
                    pm.systemAvailableFeatures.firstOrNull {
                        it.name == PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL
                    }?.version
                } catch (_: Exception) { null }
            } else null

            return DeviceProfile(
                manufacturer = Build.MANUFACTURER.orEmpty(),
                device = Build.DEVICE.orEmpty(),
                model = Build.MODEL.orEmpty(),
                androidVersion = Build.VERSION.RELEASE.orEmpty(),
                sdkInt = Build.VERSION.SDK_INT,
                soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else "",
                hardware = Build.HARDWARE.orEmpty(),
                cpuCores = Runtime.getRuntime().availableProcessors(),
                supportedAbis = Build.SUPPORTED_ABIS.toList(),
                totalRamBytes = memory.totalMem,
                availableRamBytes = memory.availMem,
                availableStorageBytes = stat.availableBytes,
                vulkanAdvertised = hasVulkan,
                vulkanLevel = vulkanLevel
            )
        }
    }
}

enum class RecommendationLevel { RECOMMENDED, POSSIBLE, NOT_RECOMMENDED, UNKNOWN }

data class ModelAssessment(
    val level: RecommendationLevel,
    val reason: String,
    val estimatedWorkingSetBytes: Long?
)

object ModelCompatibility {
    /**
     * Heuristic only. GGUF file size is a useful first signal, not a precise RAM
     * requirement. Runtime, context length, KV cache, architecture and GPU offload
     * change the real working set.
     */
    fun assess(modelBytes: Long?, device: DeviceProfile): ModelAssessment {
        if (modelBytes == null || modelBytes <= 0L) {
            return ModelAssessment(
                RecommendationLevel.UNKNOWN,
                "Model size is unavailable. Inspect metadata before estimating compatibility.",
                null
            )
        }

        val estimatedWorkingSet = (modelBytes * 1.25).toLong() + 512L * 1024L * 1024L
        val conservativeBudget = (device.totalRamBytes * 0.45).toLong()
        val tightBudget = (device.totalRamBytes * 0.65).toLong()
        val storageHeadroom = device.availableStorageBytes >= modelBytes * 1.05

        return when {
            !storageHeadroom -> ModelAssessment(
                RecommendationLevel.NOT_RECOMMENDED,
                "Not enough free storage for this model. Free space or choose another destination.",
                estimatedWorkingSet
            )
            estimatedWorkingSet <= conservativeBudget -> ModelAssessment(
                RecommendationLevel.RECOMMENDED,
                "Estimated memory footprint fits the conservative device budget. Actual performance still depends on context and runtime settings.",
                estimatedWorkingSet
            )
            estimatedWorkingSet <= tightBudget -> ModelAssessment(
                RecommendationLevel.POSSIBLE,
                "May run with a short context or reduced offload. Memory pressure and slow generation are possible.",
                estimatedWorkingSet
            )
            else -> ModelAssessment(
                RecommendationLevel.NOT_RECOMMENDED,
                "Estimated working set is above the device's practical memory budget and may cause allocation failure or Android process termination.",
                estimatedWorkingSet
            )
        }
    }
}

fun Long.asGb(): String = String.format(Locale.US, "%.2f GB", this / 1_073_741_824.0)
