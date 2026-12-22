# FaceNative

Dedicated native Android FaceTime client (`com.facenative.android`, Android 13+) built on:
- **Rust core (`rust/`)**: `OpenBubbles/rustpush` (`FTClient` + `AVSession`/`AVConference` + `RelayConfig`) compiled for `arm64-v8a` via `cargo-ndk`.
- **Android client (`android/`)**: Kotlin + Jetpack Compose + self-managed `TelecomManager`/`ConnectionService` + hardware `MediaCodec` (H.265/H.264) + `CameraX` + `AudioRecord`/`AudioTrack`. Zero WebView.

> **License**: Depends on `OpenBubbles/rustpush` (SSPL v1). The `scripts/rustpush-*.patch` files modify rustpush and are under the same licence, copied in [scripts/LICENSE-rustpush.txt](scripts/LICENSE-rustpush.txt).

## Quick Setup & Build

Tools the scripts do not install: Git for Windows, Rust with the `aarch64-linux-android` target and `cargo-ndk`, JDK 21, the Android SDK (platform 36) with NDK, and `protoc`. Set `JAVA_HOME`, `ANDROID_HOME`, `ANDROID_NDK_HOME` and `PROTOC` if they are not in the default places. Git's Perl lacks modules OpenSSL needs (`Locale::Maketext::Simple`, `ExtUtils`, `Pod`): the build script expects them in `C:\Users\bolua\.local\git-perl-extra`, so change `PERL5OPT` there on another computer.

Every change inside `third_party/rustpush` must also be in a `scripts/rustpush-*.patch` file, new files included: git does not track that folder.

1. Clone `OpenBubbles/rustpush` (if not already present):
   ```powershell
   git -c url."https://github.com/".insteadOf="git@github.com:" clone --recursive https://github.com/OpenBubbles/rustpush.git third_party\rustpush
   git -C third_party\rustpush checkout b3c96c23e1aae78d1229ebaccb12027624f1eaff
   git -C third_party\rustpush -c url."https://github.com/".insteadOf="git@github.com:" submodule update --init --recursive
   ```
   *Do not run `rustfmt` inside `third_party/rustpush`.*

2. Build the Rust native library (`libfacenative_core.so`):
   ```powershell
   .\scripts\build-rust-android.ps1
   ```
   The script applies [the FaceTime compatibility patch](scripts/rustpush-facetime.patch) once to the local rustpush checkout. It exposes the IDS identity manager and allows FaceTime lookups and renewal without registering iMessage. It then applies, in this order, the [microphone payload](scripts/rustpush-audio.patch), [sign-in](scripts/rustpush-signin.patch) (retries when Apple's sign-in server is busy, logs push activation replies), [push identity](scripts/rustpush-pushid.patch), [media helper](scripts/rustpush-media.patch), [call routing](scripts/rustpush-call-routing.patch) and [rate control](scripts/rustpush-rate.patch) patches. It fills the git-ignored `certs/fairplay` folder with copies of rustpush's own `certs/legacy-fairplay` placeholder pair, as upstream's CI does. It also runs [prepare-evs.ps1](scripts/prepare-evs.ps1) to verify and extract the 3GPP reference decoder. Run this step before invoking Cargo directly.

3. Build tests + debug APK (and install if an Android 13+ device is connected via ADB):
   ```powershell
   .\scripts\install-debug.ps1 -SkipRust
   ```

## Audio checks without a phone

From the project root, with Rust and a C/C++ compiler installed, run:

```powershell
.\scripts\prepare-evs.ps1
cargo test --manifest-path rust/audio/Cargo.toml --target-dir rust/target/audio-host --locked
```

The tests encode a synthetic tone and exercise the native microphone packet path. They compare EVS output against the reference decoder at two bitrates. Device routing and live FaceTime interoperability still require testing on an Android phone.

For this local build the native codec sources are [FDK AAC](https://static.crates.io/crates/fdk-aac-sys/fdk-aac-sys-0.5.0.crate) and [3GPP TS 26.443](https://www.3gpp.org/ftp/Specs/archive/26_series/26.443/26443-j00.zip). Review [the bundled notices](android/app/src/main/assets/licenses/) and codec licensing before distribution.

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for architecture details and iPhone Validation Relay setup.

The private bridge that connects an iPhone relay is described in [bridge/README.md](bridge/README.md).
