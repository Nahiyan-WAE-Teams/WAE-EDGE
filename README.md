# WAE edge

**A local-first Android LLM workstation.** Discover GGUF models, manage local model files, inspect device capability, and prepare an on-device inference workspace.

## Visual design system

WAE edge uses a restrained graphite-and-mint visual identity with coordinated light and dark palettes, a consistent rounded shape scale, outlined surfaces, clear status hierarchy, and Material 3 navigation. The launcher icon and Android 12+ splash screen use the same brand mark. Screens prioritize readable hierarchy, predictable spacing, visible system state, and touch-friendly native controls rather than decorative effects.

## Current implementation

- Kotlin + Jetpack Compose Android application (minSdk 26, targetSdk 35).
- Dark and light themes with locally persisted preference.
- Local device profile: Android version, model/manufacturer, ABI, CPU cores, RAM, app-volume storage, and Vulkan feature advertisement.
- Advisory compatibility estimates: Recommended, Possible, Not recommended, Unknown. These labels never filter model discovery or block a download.
- Import GGUF files through Android's Storage Access Framework. Persisted URI permissions and model metadata restore the library after app restarts.
- Hugging Face Hub search and repository browsing, including GGUF file discovery, file sizes, gated-repository indication, and compatibility estimates.
- HTTPS model downloads into app-private storage, with partial-file retention, byte-range resume, ETag/Last-Modified validation, retries, and optional SHA-256 verification.
- Download recovery metadata is saved locally. After an app restart, reopen the same repository and select the same file to resume the staged transfer.
- Optional Hugging Face access token, encrypted with an AES-GCM key held by Android Keystore. Authorization headers are not forwarded to redirected CDN hosts.
- Generation controls are saved per selected model. They are not connected to an inference engine yet.
- Runtime diagnostics clearly distinguish advertised device features from initialized backends.

## Build and test

Use Android Studio with JDK 17 and Android SDK 35, or run:

```bash
gradle :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

GitHub Actions runs unit tests, Kotlin compilation, Android Lint, and debug APK assembly. Successful runs publish a `wae-edge-debug` artifact for 14 days.

## Hugging Face access

Public repositories can be searched without an account. Gated or private repositories require the user to have the appropriate Hugging Face access and an access token. The token can be entered in Settings and is encrypted locally using Android Keystore. Public search works without a token. The app does not upload the device profile to Hugging Face.

## Download behavior

Downloads are staged in the app's private `files/models` directory. Interrupted transfers keep their partial data and metadata. Resume is attempted only when the server provides a validator suitable for safe range requests. If the server ignores range requests or the remote object changes, the transfer restarts from byte zero rather than joining incompatible file versions.

A completed download is added to the local model library. Current UI supports one active transfer at a time; multi-file queue management and split-shard grouping remain planned.

## Inference status

**Native inference is not integrated yet.** The chat screen does not generate simulated responses. llama.cpp/JNI integration, CPU execution, Vulkan initialization, cancellation, token streaming, and real performance measurements are future milestones. The runtime screen does not claim GPU acceleration until a backend is actually initialized and measured.

## Device compatibility

GGUF file size is an initial memory signal, not a precise runtime requirement. Context length, KV cache, architecture, quantization, runtime overhead, and GPU offload affect actual memory use. Compatibility is therefore advisory and can be overridden by the user.

The presence of a Vulkan feature flag does not prove that a compatible Vulkan driver or llama.cpp backend can initialize successfully.

## Initial hardware target

- Device: OPPO A74 4G
- SoC: Qualcomm Snapdragon 662
- GPU: Adreno 610
- ABI: arm64-v8a

The app profiles the actual device at runtime. These target-device details are not hardcoded into compatibility decisions.

## License

License to be selected before public distribution.
