# SpeechDog

Offline speech-to-text, voice keyboard, live subtitles, and Collie IM voice-note companion for Android. Everything runs locally on your phone: SpeechDog has **no internet permission**, no account, no tracking, and never stores recordings.

SpeechDog is a fork of [Offline Voice Input](https://github.com/notune/android_transcribe_app) (`notune/android_transcribe_app`), hardened with `android:isolatedProcess="true"` workers for speech recognition, voice activity detection, and AAC/M4A decoding, plus an authenticated AIDL v1 service for [Collie IM](https://github.com/0cwa/collieim-android).

## Download

- **Collie F-Droid repo:** [`https://repo.collie.im/fdroid/repo`](https://repo.collie.im/)
- **GitHub Releases:** [`0cwa/SpeechDog/releases/latest`](https://github.com/0cwa/SpeechDog/releases/latest) (`speechdog-<version>.apk`)

SpeechDog ships as a single lightweight APK (~21 MB) **without a bundled speech model**. On first launch, the app guides you to download a model in your browser and import the `.gguf` file.

## What it does

- **Voice input in any app**: voice panel for the microphone button of keyboards, apps, and websites
- **Voice keyboard**: dedicated keyboard with a large record button, space, enter, backspace, and quick switch back
- **Standard Android `RecognitionService`**: works with apps that use Android's `SpeechRecognizer`
- **Collie IM voice-note transcription**: authenticated AIDL v1 companion service (`im.collie.speechdog.ipc.v1`) running decoding and inference inside ephemeral isolated processes
- **Live subtitles**: real-time captions for videos, podcasts, and other audio (Android 10+)
- **Audio and video files to text**: share a voice message, interview, or lecture to transcribe it locally
- **Models**: import any `.gguf` model for [transcribe.cpp](https://github.com/handy-computer/transcribe.cpp) (such as [Parakeet Ultra](https://huggingface.co/moondream/parakeet-ultra) covering 25 European languages), switch between models, and benchmark their speed

Requires Android 9 (API 28) or newer and a 64-bit processor (`arm64-v8a` or `x86_64`).

## Which keyboards work with it?

| Keyboard | Notes |
|---|---|
| HeliBoard, FlorisBoard, AnySoftKeyboard, Unexpected Keyboard | Enable SpeechDog's voice keyboard; their microphone key opens it. |
| SwiftKey | Turn off *Multi-modal voice typing* under *Rich input* so its microphone key opens the voice panel. |
| Gboard, Samsung Keyboard | Their microphone key only uses Google/Samsung voice input; switch to SpeechDog's voice keyboard instead. |

## Building

You need JDK 21, Rust (with `aarch64-linux-android` and `x86_64-linux-android` targets), and the Android SDK with NDK `28.0.13004108` and CMake `3.22.1`.

```sh
git clone --recurse-submodules https://github.com/0cwa/SpeechDog.git
cd SpeechDog
./gradlew :app:assembleFdroidDebug
```

`transcribe.cpp` is a submodule built with `third_party/patches/transcribe.cpp.patch` applied (adding `fd:<fd>@<offset>+<length>` model loading so isolated worker processes never need storage access). AAC/M4A decoding uses the pure-Rust Symphonia decoder in `decoder/`.

## Tests

```sh
cargo test --locked --manifest-path decoder/Cargo.toml
./gradlew :app:testFdroidDebugUnitTest :app:lintFdroidDebug
```

## License

Apache License 2.0 — see [LICENSE](LICENSE), [NOTICE](NOTICE), and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
