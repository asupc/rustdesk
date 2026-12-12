# Repository Guidelines

## Project Structure & Module Organization

- `app/` contains the standalone Android client. Java UI and session code lives in `app/app/src/main/java/com/uurustdesk/`; resources and keyboard plans live under `res/` and `assets/` beside it.
- `app/native/` contains Rust JNI overlays and protocol/platform patches; `app/scripts/` contains the native build script.
- `server/src/` implements rendezvous (`hbbs`), relay (`hbbr`), and CLI utilities. Integration tests live in `server/tests/`; shared code belongs in `server/libs/hbb_common/`.
- `server/ui/` contains a separate UI project. Deployment files live in `server/docker/`, `server/kubernetes/`, and `server/systemd/`.
- Read `server/AGENTS.md` before editing server files.

## Build, Test, and Development Commands

Run commands from the indicated component directory:

- In `app/`, run `./gradlew assembleDebug` (Windows: `.\gradlew.bat assembleDebug`) to package the debug APK. Use Android Studio to run it on a device.
- For a functional native client, first run `RUSTDESK_SOURCE=/path/to/rustdesk ANDROID_NDK_HOME=/path/to/ndk ./scripts/build-rustdesk-core.sh` from `app/` on Linux x86_64. Follow `app/README.md`: JDK 17, SDK 36, NDK r28c, and the pinned upstream source are required.
- In `server/`, run `cargo build --release` to build server binaries, and `cargo test` to run Rust tests. Populate `libs/hbb_common` before building; it is empty in this snapshot.
- Run `cargo run --bin hbbs` and `cargo run --bin hbbr` in separate terminals for local server development.

## Coding Style & Naming Conventions

Match surrounding code: four-space indentation, Java `PascalCase` classes and `camelCase` methods, Rust `snake_case` functions/modules and `PascalCase` types. Use descriptive Android resource names such as `uu_toolbar_keyboard.xml`. Follow rustfmt conventions while keeping formatting changes scoped. Server instructions prohibit unrelated formatting and restrict `unwrap()`/`expect()` in production code.

## Testing Guidelines

Rust uses built-in `#[test]` tests; name tests after observable behavior. Run `cargo test --test protobuf_recursion` for the protocol recursion regression. No coverage threshold or Android automated test suite is configured here. For Android changes, build the APK and record device checks for connection, input, orientation, and affected controls.

## Commit & Pull Request Guidelines

Git metadata is absent, so historical commit conventions cannot be verified. Use concise imperative subjects, optionally scoped, such as `app: Fix keyboard focus`. PRs should explain behavior changes, link relevant issues, list validation and environment details, and include screenshots for UI changes. Keep credentials, private server keys, and generated build artifacts out of commits.