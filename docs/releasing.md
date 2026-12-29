# Releasing

1. Raise `app.versionName` and `app.versionCode` in `gradle.properties`.
2. Describe the changes in `fastlane/metadata/android/<language>/changelogs/<versionCode>.txt` (at most 500 characters).
3. For more than that, write `docs/release-notes/<versionName>.md`. It becomes the text of the GitHub release; without it, the English changelog is used.
4. Land those changes on `main`, then push a matching version tag (`v<versionName>` or `speechdog-v<versionName>`) pointing to a commit on `main`.

The workflow `.github/workflows/build.yml` tests the app, verifies that the tagged commit is an ancestor of `origin/main`, builds and signs `:app:assembleFdroidRelease`, verifies the APK signer certificate and permissions, verifies that the remote tag resolves to `GITHUB_SHA` both before and immediately after creating the draft release, records the verified commit SHA in the release notes, and publishes a **draft** GitHub release with:

- `speechdog-<version>.apk`, the signed F-Droid edition APK,
- `SHA256SUMS`.

To test a signed build before tagging, run `workflow_dispatch` manually on `refs/heads/main` with `create_draft_release` set to `false`. The workflow rejects `workflow_dispatch` on any non-`main` ref or when `refs/tags/v<versionName>` already exists remotely, uploads the signed files as the `signed` workflow artifact (retained for 7 days), and publishes no release. Passing `create_draft_release: true` on `main` creates a draft release for `v<versionName>` only if that tag does not exist remotely.

Signing requires the protected `release` GitHub Environment (used by the `release` job; configure it in GitHub Settings to allow only `main` and release tags, with required reviewers) holding these GitHub Actions secrets: `KEYSTORE_BASE64` (the keystore, `base64 -w0`), `STORE_PASS`, `KEY_ALIAS`, `KEY_PASS`, and `RELEASE_CERTIFICATE_SHA256` (mandatory 64-hex SHA-256 certificate digest; builds fail closed if missing or mismatched).

Before any **signed release** artifact (`signed` workflow artifact or draft release asset) is uploaded or published, the workflow verifies that `apksigner verify --print-certs` exits `0` with exactly one signer certificate matching `RELEASE_CERTIFICATE_SHA256` and that the APK has no `INTERNET` permission (the `test` job uploads the debug-signed `debug-apk` artifact separately).

## Google Play

The speech model is an install-time asset pack, because the app itself may have at most 500 MB on Google Play.

Play Console asks for some explanations:

- **Privacy policy**: `PRIVACY.md`. **Data safety**: no data is collected or shared.
- **Foreground services**
  - *Microphone*: the user dictates with the voice keyboard and may hide the keyboard while speaking.
  - *Media projection*: live subtitles for the sound that the phone plays, started by the user.
  - *Media processing* and, before Android 15, *data sync*: turns an audio file that the user picked into text, which can take many minutes.

Titles, short descriptions, changelogs and images are in `fastlane/metadata/android`. The long descriptions for Google Play are in `docs/google-play`, because the edition there always includes the model. `tools/make_store_images.py` makes the images again.

## Names that must stay

Android remembers the keyboard that is turned on, the default for voice input and the icon on the home screen by class names. `RustInputMethodService`, `VoiceRecognitionService`, `RecognizeActivity` and `MainActivity` in the package `dev.notune.transcribe` come from the versions before 1.0 and must not be renamed. `Upgrade.kt` takes over the models and settings of those versions.

## F-Droid

The recipe builds the flavor `fdroid` with `submodules: true` and `gradle: [fdroid]`. The store texts are read from this repository.
