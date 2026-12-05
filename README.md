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
