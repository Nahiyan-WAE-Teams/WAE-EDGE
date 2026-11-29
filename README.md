# WAE edge

**A local-first Android LLM workstation.** Run quantized language models on-device, with an initial target of the OPPO A74 4G (Snapdragon 662 / Adreno 610).

## Project status

This repository is being initialized. The first milestone is a native Kotlin + Jetpack Compose application shell. Native inference is a separate milestone and will not be marked as working until a real model is loaded and benchmarked on-device.

### Planned milestones

1. Native Android UI with premium dark/light themes.
2. Local device profiling and hardware-aware model recommendation labels.
3. GGUF model import and local model library.
4. llama.cpp Android JNI integration.
5. Vulkan backend investigation and validation on supported devices.
6. CPU fallback, runtime diagnostics, and measured benchmarks.

## Build

Open the project in Android Studio with JDK 17 and Android SDK 35, then run:

```bash
gradle :app:assembleDebug
```

GitHub Actions builds the debug APK on pushes and pull requests.

## Hardware target

- Device: OPPO A74 4G
- SoC: Qualcomm Snapdragon 662
- GPU: Adreno 610
- ABI: arm64-v8a

**GPU note:** the presence of an Adreno GPU does not guarantee that the installed Android driver and chosen llama.cpp revision support Vulkan inference. Vulkan device enumeration, backend initialization, and actual GPU offload must be tested on the target phone. CPU inference remains the fallback.

## License

License to be selected before public distribution.

## Device profiling and recommendations

At application startup, WAE edge reads the local Android device profile before rendering compatibility labels. The profile includes device identity, Android/API version, supported ABIs, processor core count, total and available RAM, free app-volume storage, and Vulkan feature advertisement. This information is read locally and is not sent to Hugging Face.

Model discovery is intended to remain unrestricted. Recommendation labels are advisory:
- **Recommended:** estimated model working set fits a conservative RAM budget.
- **Possible:** may require a shorter context or reduced offload.
- **Not recommended:** estimated working set exceeds the practical RAM budget.
- **Unknown:** model size metadata is unavailable.

Current compatibility estimates use GGUF file size as an initial signal. They are not a substitute for parsing GGUF metadata, accounting for context/KV cache, or measuring real llama.cpp memory use and token throughput. Vulkan advertisement is not proof that the Vulkan backend can initialize or accelerate inference.
