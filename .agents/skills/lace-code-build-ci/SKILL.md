---
name: lace-code-build-ci
description: Use when building Lace Code, changing Cargo, Gradle, NDK, or GitHub Actions setup, bundling lace-host in the APK, fixing CI failures, signing, versioning, or delivering an APK to the owner's phone.
---

# Lace Code build and CI

Rust is built and tested in Termux. The APK is built only by GitHub Actions. There is no Java, Gradle, Android SDK, or `cargo-ndk` on this phone.

## Known good versions

These built successfully in the CI of Lace Keyboard or Zetilace Gallery in December 2026. Use them as the starting point, not newer guesses.

| Tool | Version |
|---|---|
| Android Gradle Plugin | 9.5.3, with built-in Kotlin. Do not apply `org.jetbrains.kotlin.android`. |
| Gradle | 9.6.0, installed by `setup-gradle`. No wrapper. |
| JDK | 17, Temurin |
| Kotlin Compose plugin | `org.jetbrains.kotlin.plugin.compose` 2.5.0 |
| Compose BOM | 2026.12.00 |
| activity-compose, core-ktx, lifecycle, coroutines | 1.13.1, 1.20.0, 2.11.1, 1.11.0 |
| NDK | 29.0.14206865. Set it explicitly, because the runner defaults to 27. |
| cargo-ndk | 4.1.2, with `CARGO_NDK_PLATFORM: 26` |
| Actions | `checkout@v7`, `setup-java@v6`, `gradle/actions/setup-gradle@v6`, `upload-artifact@v7`, `Swatinem/rust-cache@v2` |

Cargo workspace: resolver 3, edition 2024. Release profile: `lto = true`, `codegen-units = 1`, `strip = true`.

The sibling repos are at `~/projects/Lace-Keyboard` and `~/projects/Zetilace-Gallery`. Copy working CI parts from there.

## Two Rust outputs

| Output | Target | Place in the APK |
|---|---|---|
| `liblace_jni.so` | `aarch64-linux-android`, API 26 | `app/src/main/jniLibs/arm64-v8a/` |
| `lace-host` | Same target, as an executable | `app/src/main/assets/host/`, with its version and SHA-256 |

- Build the host first. The Gradle build must fail if it is missing or if its version differs from the app's.
- The host runs in Termux from Termux's folder. Lace itself never executes it.
- Link the host only to system libraries: `libc`, `libm`, `libdl`, `liblog`. Check with `llvm-readelf -d` in CI. Anything from `$PREFIX/lib` would break on other phones.
- Grammar crates contain C code, so `cargo-ndk` must provide the compiler.

## CI jobs

1. **rust:** `fmt`, `clippy -D warnings`, and tests on Linux, including host with client.
2. **build:** `cargo ndk` for both outputs, `testDebugUnitTest`, `assembleRelease`, then check the APK:
   - `zipalign -c -P 16 4` for 16 KB pages
   - `aapt2 dump badging` for id, SDK levels, and permissions
   - `apksigner verify`
   - host asset exists and its checksum matches
3. Upload the artifact `lace-code-apk`.

Run on pushes to `main` and on pull requests. Pull requests from forks get no secrets and build unsigned.

`versionCode` is `GITHUB_RUN_NUMBER`. `versionName` comes from the tag, or `dev-N`.

## Signing

- Create one key for this app and keep it forever. A different key means the owner must uninstall and lose app data. Do not reuse Lace Keyboard's key without his decision.
- Without `keytool`, make a PKCS12 file with `openssl`.
- Store it outside the repo with a backup, and in the GitHub secrets `LACE_CODE_KEYSTORE_B64` and `LACE_CODE_KEYSTORE_PASSWORD`.
- Creating the key and setting secrets needs the owner's explicit approval.
- `.gitignore`: `target/`, `build/`, `.gradle/`, `app/src/main/jniLibs/`, `app/src/main/assets/host/`, `*.p12`.

## Follow a run

```sh
gh run list --limit 3
gh run watch <id> --exit-status
gh run view <id> --log-failed
```

Read the first error, not the last. Fix every Kotlin error in one go, since each round costs a full run.

## Give the owner an APK

```sh
rm -rf ~/lace-code-apk
gh run download <id> --name lace-code-apk --dir ~/lace-code-apk
termux-open ~/lace-code-apk/*.apk
```

Then tell him in Indonesian what to try, as a short numbered list, and add it to "Waiting for phone test" in `docs/PROGRESS.md`.

## Local builds

A cold release build of the main crates took about 9 minutes on this phone. Use `cargo check` and debug tests while working, and `--release` only for measurements.
