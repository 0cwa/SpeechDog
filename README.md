<p align="center">
  <img src="fastlane/metadata/android/en-US/images/featureGraphic.png" alt="SpeechDog — A Collie Project: Offline speech-to-text for Android & Collie IM" width="100%">
</p>

<p align="center">
  <a href="https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22im.collie.speechdog%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2F0cwa%2FSpeechDog%22%2C%22author%22%3A%220cwa%22%2C%22name%22%3A%22SpeechDog%22%2C%22additionalSettings%22%3A%22%7B%5C%22includePrereleases%5C%22%3Afalse%2C%5C%22apkFilterRegEx%5C%22%3A%5C%22%5Espeechdog-.%2A%5C%5C%5C%5C.apk%24%5C%22%7D%22%7D"><img src="docs/assets/badge_obtainium.png" alt="Get SpeechDog on Obtainium" height="80"></a>
  <a href="https://repo.collie.im/" title="SpeechDog on the Collie F-Droid repository"><img src="docs/assets/badge_fdroid.svg" alt="Get SpeechDog from the Collie F-Droid repository" height="80"></a>
  <a href="https://liberapay.com/Collie/"><img src="https://raw.githubusercontent.com/aha999/DonateButtons/master/LiberaPay.png" alt="Donate via Liberapay" height="80"></a>
</p>

<p align="center">
  <a href="https://matrix.to/#/#collieim:worldethicaldataforum.org">
    <img height="50" alt="Join the Collie Matrix room" src="docs/assets/collie-matrix-invite.svg">
  </a>
</p>

<p align="center">
  <a href="https://github.com/0cwa/SpeechDog/releases/latest"><img src="https://img.shields.io/github/v/release/0cwa/SpeechDog?style=flat&amp;label=release&amp;color=687E59&amp;labelColor=5A4033" alt="Latest release"></a>
  <a href="https://github.com/0cwa/SpeechDog/releases"><img src="https://img.shields.io/github/downloads/0cwa/SpeechDog/total?style=flat&amp;label=downloads&amp;color=687E59&amp;labelColor=5A4033" alt="Total release downloads"></a>
  <img src="https://img.shields.io/badge/Android-9%2B-2F4F3A?style=flat&amp;labelColor=5A4033" alt="Android 9 or newer">
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-Apache--2.0-687E59?style=flat&amp;labelColor=5A4033" alt="Apache 2.0 license"></a>
  <a href="https://hosted.weblate.org/engage/collie-im/?utm_source=widget"><img src="https://hosted.weblate.org/widget/collie-im/svg-badge.svg" alt="Collie translation status"></a>
</p>

**SpeechDog** is a **[Collie](https://github.com/0cwa/collieim-android) project** — an offline speech-to-text app, voice keyboard, live subtitles overlay, and hardened voice-note transcription companion for Android and Collie IM.

Everything runs locally on your device: SpeechDog has **no internet permission**, no account, no telemetry, and never stores recordings.

SpeechDog is a fork of [Offline Voice Input](https://github.com/notune/android_transcribe_app) (`notune/android_transcribe_app`), hardened with `android:isolatedProcess="true"` workers for speech recognition, voice activity detection, and pure-Rust AAC/M4A decoding, plus an authenticated AIDL v1 companion service for [Collie IM](https://github.com/0cwa/collieim-android).

<p align="center">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/01_home.png" alt="SpeechDog Home" width="220">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/02_models.png" alt="SpeechDog Models" width="220">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/03_settings.png" alt="SpeechDog Settings" width="220">
</p>

## Download & Verification

- **Collie F-Droid repository:** [repo.collie.im](https://repo.collie.im/) (recommended — automatic signed updates alongside Collie IM and Collieglot)
- **Obtainium:** Click the Obtainium badge above to track GitHub Releases automatically
- **GitHub Releases:** [`0cwa/SpeechDog/releases/latest`](https://github.com/0cwa/SpeechDog/releases/latest) (`speechdog-<version>.apk` + `SHA256SUMS`)

SpeechDog ships as a single lightweight APK (~21 MB) **without a bundled speech model**. On first launch, the app guides you to download a `.gguf` model in your browser and import it locally.

- **Package ID:** `im.collie.speechdog`
- **APK signing certificate (SHA-256):** `391eb53010c70306c918f54d98df3a239680ab6b564ef7d2ada450334ef74962`
- **Requirements:** Android 9 (API 28) or newer, 64-bit processor (`arm64-v8a` or `x86_64`)
- **App languages:** English, German, Spanish, Catalan, French, Italian, Portuguese and Russian.

## Features

- **Voice input in any app:** voice panel triggered by the microphone button of keyboards, apps, and websites.
- **Voice keyboard:** dedicated keyboard with a large record button, space, enter, backspace, and switch back (inserts pending text first; double-tap to switch without it). Slide along the space bar to move the cursor, and from backspace to the left to delete words.
- **Standard Android `RecognitionService`:** works with any app that calls Android's `SpeechRecognizer`.
- **Collie IM voice-note transcription:** authenticated AIDL v1 companion service (`im.collie.speechdog.ipc.v1`) running AAC/M4A decoding and neural inference inside ephemeral `isolatedProcess` workers.
- **Live subtitles:** real-time on-device captions for videos, podcasts, and other playing audio (Android 10+).
- **Audio & video files to text:** share a voice message, interview, or lecture into SpeechDog to transcribe it offline.
- **Bring your own model:** import any `.gguf` model for [transcribe.cpp](https://github.com/handy-computer/transcribe.cpp) (such as [Parakeet Ultra](https://huggingface.co/moondream/parakeet-ultra) covering 25 European languages), switch models anytime, and benchmark their speed.

## Which keyboards work with it?

| Keyboard | Notes |
|---|---|
| HeliBoard, FlorisBoard, AnySoftKeyboard, Unexpected Keyboard | Enable SpeechDog's voice keyboard; their microphone key opens it. |
| SwiftKey | Turn off *Multi-modal voice typing* under *Rich input* so its microphone key opens the voice panel. |
| Gboard, Samsung Keyboard | Their microphone key only uses Google/Samsung voice input; switch to SpeechDog's voice keyboard instead. |

## Security & Process Isolation

SpeechDog separates untrusted audio parsing and neural model inference from the main app process:

- **Zero network access:** the `INTERNET` permission is never requested.
- **Isolated workers (`android:isolatedProcess="true"`):** `transcribe.cpp`, Silero VAD, and our pure-Rust Symphonia AAC/M4A decoder run inside Android isolated processes with no storage or app-data access. Models are passed strictly as read-only file descriptors (`fd:<fd>@<offset>+<length>`).
- **Verified Collie IPC:** `im.collie.speechdog.ipc.v1` pins Collie IM's signing certificate before accepting transcription requests.

## Building from Source

You need JDK 21, Rust (with `aarch64-linux-android` and `x86_64-linux-android` targets), and the Android SDK with NDK `28.0.13004108` and CMake `3.22.1`.

```sh
git clone --recurse-submodules https://github.com/0cwa/SpeechDog.git
cd SpeechDog
./gradlew :app:assembleFdroidDebug
```

`transcribe.cpp` is a submodule built with `third_party/patches/transcribe.cpp.patch` applied. AAC/M4A decoding uses the pure-Rust Symphonia decoder in `decoder/`.

### Running Tests

```sh
cargo test --locked --manifest-path decoder/Cargo.toml
./gradlew :app:testFdroidDebugUnitTest :app:lintFdroidDebug
python3 -m unittest discover -s tooling/ci -p "test_*.py"
```

## Contributing & Community

Contributions, bug reports, and ideas are very welcome!

- **Chat with us:** Join the [Collie Matrix room](https://matrix.to/#/#collieim:worldethicaldataforum.org) to talk about SpeechDog, Collie IM, and companion apps.
- **Report bugs or suggest features:** Open an [issue](https://github.com/0cwa/SpeechDog/issues) or submit a [pull request](https://github.com/0cwa/SpeechDog/pulls).
- **Report security issues privately:** Use [GitHub Security Advisories](https://github.com/0cwa/SpeechDog/security/advisories/new).
- **Translations:** Help translate the Collie ecosystem on [Collie IM on Hosted Weblate](https://hosted.weblate.org/engage/collie-im/) (and pull requests updating `app/src/main/res/values-*/strings.xml` for SpeechDog are always welcome).
- **Support development:** [Throw the dog a bone on Liberapay](https://liberapay.com/Collie/) — it helps keep the Collie ecosystem independent and growing.

<p align="left">
  <a href="https://github.com/0cwa/SpeechDog/commits/main/"><img src="https://img.shields.io/github/last-commit/0cwa/SpeechDog?style=flat&amp;labelColor=5A4033&amp;label=last%20commit" alt="Last commit on main"></a>
  <a href="https://github.com/0cwa/SpeechDog/issues"><img src="https://img.shields.io/github/issues/0cwa/SpeechDog?style=flat&amp;labelColor=5A4033&amp;label=issues" alt="Open GitHub issues"></a>
  <a href="https://github.com/0cwa/SpeechDog/pulls"><img src="https://img.shields.io/github/issues-pr/0cwa/SpeechDog?style=flat&amp;labelColor=5A4033&amp;label=PRs" alt="Open pull requests"></a>
  <a href="https://github.com/0cwa/SpeechDog/security/advisories/new"><img src="https://img.shields.io/badge/security-report%20privately-687E59?style=flat&amp;labelColor=5A4033" alt="Report vulnerabilities privately"></a>
</p>

### Related Collie Repositories

- [Collie IM](https://github.com/0cwa/collieim-android) — Hardened Signal/Molly fork for Android
- [Collie Desktop](https://github.com/0cwa/Collie-Desktop) — Desktop messenger client for Windows, macOS, and Linux
- [Collieglot](https://github.com/0cwa/Collieglot) — On-device offline translation companion for Android
- [Collie Pack](https://github.com/0cwa/collie-pack) — Self-hosted UnifiedPush and Mollysocket bundle
- [Collie Release Engineering](https://github.com/0cwa/collie-release-engineering) — Public source reconstruction and F-Droid release engineering

## License

Apache License 2.0 — see [LICENSE](LICENSE), [NOTICE](NOTICE), and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
