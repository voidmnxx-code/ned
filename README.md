# Ned

A tiny, fast code editor for Android. Rust core + a thin Java shell (no Kotlin, no AndroidX, no dependencies).

- `core/` – Rust: text buffer, undo/redo, auto-indent, syntax highlighting, JNI bridge (`libned_core.so`)
- `android/` – Java shell: one Activity, one custom `EditorView` that draws text itself
- `.github/workflows/build.yml` – builds the APK on every push to `main`

## Get the APK
After a successful run, download `ned.apk` from the **Releases → "Ned (latest build)"** page
(or from the run's *Artifacts*). Builds are signed with a fixed debug key, so new builds update the old install.

## Local build
```
cd core && cargo test
# arm64 .so (needs the Android NDK and `rustup target add aarch64-linux-android`)
CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android24-clang \
  cargo build --release --target aarch64-linux-android
cp target/aarch64-linux-android/release/libned_core.so ../android/app/src/main/jniLibs/arm64-v8a/
cd ../android && gradle assembleRelease
```

## Not done yet
Selection/copy/paste, search, RTL cursor movement, tree-sitter, LSP, terminal, Git.

## Linux environment (work in progress)
Ned runs a real Linux userland inside the app with [PRoot](https://github.com/proot-me/proot) (no root needed).
The APK bundles the static `proot` v5.3.0 aarch64 binary (GPL-2.0, downloaded and checksum-verified at build time
from the upstream release; source: https://github.com/proot-me/proot/tree/v5.3.0). Root filesystems (Alpine by default)
are downloaded on demand, so the APK stays small. The app targets API 28 on purpose, which allows it to execute
the files it unpacks; it is distributed from GitHub, not Google Play.

## Fonts

The terminal and editor bundle a subset of JetBrains Mono (SIL OFL 1.1, see `android/app/src/main/assets/fonts/OFL.txt`).
