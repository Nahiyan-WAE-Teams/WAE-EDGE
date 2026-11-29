# WAE edge

**A local-first Android LLM workstation.** Run quantized language models on-device, with an initial target of the OPPO A74 4G (Snapdragon 662 / Adreno 610).

## Project status

This repository is being initialized. The first milestone is a native Kotlin + Jetpack Compose application shell. Native inference is a separate milestone and will not be marked as working until a real model is loaded and benchmarked on-device.

### Planned milestones

1. Native Android UI with premium dark/light themes.
2. GGUF model import and local model library.
3. llama.cpp Android JNI integration.
4. Vulkan backend investigation and validation on Adreno 610.
5. CPU fallback, runtime diagnostics, and measured benchmarks.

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
