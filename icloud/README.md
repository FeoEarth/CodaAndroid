# iCloud Drive module

Coda Android ships one universal APK. Its assets contain a signed manifest and a pinned RSA public key. Opening settings reads only local files. On Android 9 and later, enabling iCloud for the first time asks permission to download one gzip file from the pinned GitHub release. No version discovery or remote code updates run in the background. The shared folder backend remains available on Android 8.

The Drive API, session and SRP code are adapted from [rclone v1.76.1](https://github.com/rclone/rclone/tree/90b51bb9bccc1df9ab0edb9524b30345315ab00b/backend/iclouddrive/api), under the [MIT license](LICENSE). The bridge uses only Go's standard library and JNI. The build omits the CLI, mount services, Photos, configuration files and other storage backends. Both the app and module release carry the Go and rclone notices.

## Build a release

Use Linux x86-64, Go 1.26.12, Android NDK 27.2.12479018, GNU gzip, OpenSSL 3, Python 3 and GitHub CLI. Set ANDROID_HOME or ANDROID_NDK_HOME. The module owner must provide the existing independent RSA-3072 key via a private file outside any checkout, with permissions 0600. Never use the Android developer keystore. Back up the private key in the maintainer's secret store. A key change requires a new APK with the reviewed public key.

From the repository root, choose a new empty directory outside the checkout. The following commands run locally without a CI dependency.

```sh
(cd icloud && go test ./... && go vet ./...)
out="$(mktemp -d)"
export CODA_ICLOUD_SIGNING_KEY="$HOME/.config/coda-android/module-signing/icloud-v1.pem"
python3 icloud/release.py build "$out"
python3 icloud/release.py verify "$out"
CODA_ICLOUD_RELEASE_DIR="$out" ./gradlew :app:testDebugUnitTest --tests 'org.feoearth.coda.ICloud*'
python3 icloud/release.py publish "$out"
```

Build emits four stripped, 16 KiB aligned API 28 shared objects in compressed form, manifest.json, manifest.sig, signing.pem, SHA256SUMS and NOTICE.txt. Verify the signed pins under `app/src/main/assets/icloud` before committing. The signature covers the exact JSON bytes with SHA256withRSA, including hashes and sizes before and after decompression. The Android host validates the ELF, both exported JNI functions and the interface version before enabling credential entry.

Publishing needs write access to the release repository and its uploads endpoint. The script uploads an explicit file allowlist to a draft in `FeoEarth/CodaAndroid`, verifies the downloaded draft and publishes it. It targets that repository's main branch. The already published v1.0.0 manifest retains its original signed repository identifier; do not edit or re-sign the existing pin for a repository rename. Do not overwrite published assets. If a transfer fails, rerun the command with the same verified files. It resumes a matching draft and stops on unexpected files or digest mismatches. It only verifies an existing published version. Never place a private key on the release host.

For each new artifact bump VERSION in release.py and ICloudRelease.kt together. Keep three numeric version components. Changes to the JNI exchange contract also require bumping the interface version in native code, the manifest and the Android loader. Previous applications stay pinned to their original release. The device preserves the highest installed version across module removal. Downloaded images are verified again before loading, with replacements and removals deferred while a library is mapped.

Apple controls client eligibility, web access and region availability. Use only a trusted private directory. The app encrypts the Apple session with an Android Keystore key and uses no relay. Authentication data and cloud file contents must stay out of logs.
