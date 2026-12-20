#!/usr/bin/env bash
set -euo pipefail

fail() {
    printf '错误：%s\n' "$*" >&2
    exit 1
}

project_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)"
build_dir="$project_dir/.native-build"
source_dir="$build_dir/rustdesk"
overlay_dir="$project_dir/native/overlay"
jni_patch="$project_dir/native/rustdesk-jni.patch"
account_ticket_patch="$project_dir/native/rustdesk-account-ticket.patch"
tablet_patch="$project_dir/native/rustdesk-tablet-protocol.patch"
mapping_protocol="$project_dir/native/rustdesk-key-mapping-protocol.patch"
mapping_android="$project_dir/native/rustdesk-key-mapping-android.patch"
picture_android="$project_dir/native/rustdesk-picture-android.patch"
relay_android="$project_dir/native/rustdesk-relay-android.patch"

rustdesk_commit=95cca3f661f635b3cc85c04935fe8d96d8f432ef
hbb_common_path=libs/hbb_common
vcpkg_commit=9e593bb18ea69cc5095e012465dcd675a822ed0d
rust_version=1.75.0
cargo_ndk_version=3.1.2
ndk_revision=28.2.13676358
android_api=21
android_abi=arm64-v8a
rust_target=aarch64-linux-android

[[ "$(uname -s)/$(uname -m)" == Linux/x86_64 ]] || fail '请使用与上游 Android 构建任务相同的 Linux x86_64 环境。'
for tool in git tar flock rustup cc c++ make clang cmake ninja nasm perl pkg-config python3; do
    command -v "$tool" >/dev/null || fail "缺少命令 $tool。"
done
[[ -f "$overlay_dir/src/uu_android.rs" ]] || fail "缺少 $overlay_dir/src/uu_android.rs。"
[[ -s "$jni_patch" ]] || fail "缺少 JNI 补丁 $jni_patch，或补丁为空。"

rustdesk_source="${RUSTDESK_SOURCE:-$project_dir/../rustdesk}"
if [[ -z "${RUSTDESK_SOURCE:-}" && ! -d "$rustdesk_source" ]]; then
    rustdesk_source="$project_dir/../../rustdesk"
fi
upstream_dir="$(cd -- "$rustdesk_source" && pwd -P)" || fail '请用 RUSTDESK_SOURCE 指定本地 RustDesk 源码目录。'
git -C "$upstream_dir" cat-file -e "$rustdesk_commit^{commit}" 2>/dev/null \
    || fail "本地 RustDesk 缺少提交 $rustdesk_commit。"
hbb_common_commit="$(git -C "$upstream_dir" rev-parse --verify "$rustdesk_commit:$hbb_common_path")" \
    || fail "无法读取 $hbb_common_path 的子模块提交。"
hbb_common_dir="$upstream_dir/$hbb_common_path"
[[ -e "$hbb_common_dir/.git" ]] && git -C "$hbb_common_dir" cat-file -e "$hbb_common_commit^{commit}" 2>/dev/null \
    || fail "本地子模块 $hbb_common_path 缺少提交 $hbb_common_commit，请先准备该子模块。"

# r28c 的 SDK side-by-side 目录使用数字修订号。
ndk_dir="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [[ -z "$ndk_dir" ]]; then
    sdk_dir="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
    [[ -n "$sdk_dir" ]] || fail '请设置 ANDROID_NDK_HOME 或 ANDROID_SDK_ROOT。'
    ndk_dir="$sdk_dir/ndk/$ndk_revision"
fi
ndk_dir="$(cd -- "$ndk_dir" && pwd -P)" || fail '找不到 Android NDK r28c 目录。'
[[ -r "$ndk_dir/source.properties" ]] || fail "缺少 $ndk_dir/source.properties。"
ndk_version="$(sed -nE 's/^Pkg\.Revision[[:space:]]*=[[:space:]]*([^[:space:]]+).*/\1/p' "$ndk_dir/source.properties")"
[[ "$ndk_version" == "$ndk_revision" ]] || fail "需要 Android NDK r28c（$ndk_revision），当前版本为 ${ndk_version:-未知}。"
export ANDROID_NDK_HOME="$ndk_dir" ANDROID_NDK_ROOT="$ndk_dir"
ndk_toolchain="$ndk_dir/toolchains/llvm/prebuilt/linux-x86_64"
ndk_sysroot="$ndk_toolchain/sysroot"
ndk_strip="$ndk_toolchain/bin/llvm-strip"
ndk_libcxx="$ndk_sysroot/usr/lib/$rust_target/libc++_shared.so"
[[ -x "$ndk_strip" ]] || fail '找不到可执行的 NDK llvm-strip。'
[[ -s "$ndk_libcxx" ]] || fail "找不到 NDK 中的 $android_abi libc++_shared.so。"

if [[ -n "${VCPKG_ROOT:-}" ]]; then
    VCPKG_ROOT="$(cd -- "$VCPKG_ROOT" && pwd -P)" || fail '找不到 VCPKG_ROOT 目录。'
fi

[[ ! -L "$build_dir" ]] || fail "$build_dir 必须是项目中的实际目录。"
mkdir -p -- "$build_dir"
exec 9>"$build_dir/build.lock"
flock -n 9 || fail '已有另一个 RustDesk 核心构建在运行。'

printf '导出 RustDesk %s 和子模块 %s\n' "$rustdesk_commit" "$hbb_common_commit"
rm -rf -- "$source_dir"
mkdir -p -- "$source_dir/$hbb_common_path"
git -C "$upstream_dir" archive "$rustdesk_commit" | tar -xf - -C "$source_dir"
# 主仓归档只包含 gitlink 的目录，子模块通过其固定提交单独导出。
git -C "$hbb_common_dir" archive "$hbb_common_commit" | tar -xf - -C "$source_dir/$hbb_common_path"
cp -a -- "$overlay_dir/." "$source_dir/"
cd -- "$source_dir"
GIT_CEILING_DIRECTORIES="$build_dir" git apply --verbose "$tablet_patch" "$jni_patch"
GIT_CEILING_DIRECTORIES="$build_dir" git apply --verbose "$account_ticket_patch"
GIT_CEILING_DIRECTORIES="$build_dir" git apply --verbose "$mapping_protocol" "$mapping_android"
GIT_CEILING_DIRECTORIES="$build_dir" git apply --verbose "$picture_android" "$relay_android"
# 源码每次重新导出，刷新 Cargo.toml 的时间戳以便 build.rs 重建 src/version.rs。
touch -- Cargo.toml

# 本地 vcpkg 使用上游 manifest、覆盖端口和 arm64-android triplet。
if [[ -z "${VCPKG_ROOT:-}" ]]; then
    VCPKG_ROOT="$build_dir/vcpkg"
    if [[ ! -e "$VCPKG_ROOT" ]]; then
        git clone --no-checkout https://github.com/microsoft/vcpkg.git "$VCPKG_ROOT"
        git -C "$VCPKG_ROOT" checkout --detach "$vcpkg_commit"
    fi
fi
[[ "$(git -C "$VCPKG_ROOT" rev-parse --verify HEAD 2>/dev/null)" == "$vcpkg_commit" ]] \
    || fail "请将 $VCPKG_ROOT 准备为 vcpkg 提交 $vcpkg_commit。"
export VCPKG_ROOT VCPKG_INSTALLED_ROOT="$VCPKG_ROOT/installed"
if [[ ! -x "$VCPKG_ROOT/vcpkg" ]]; then
    (cd -- "$VCPKG_ROOT" && bash ./bootstrap-vcpkg.sh -disableMetrics)
fi

printf '准备 Rust %s 和构建工具。\n' "$rust_version"
# 固定版本的目标库和格式化组件齐全时直接复用，避免联网检查中断已有缓存的构建。
rust_target_libdir="$(rustup run "$rust_version" rustc --print target-libdir --target "$rust_target" 2>/dev/null || true)"
if [[ -n "$rust_target_libdir" && -d "$rust_target_libdir" ]] \
        && rustup run "$rust_version" rustfmt --version >/dev/null 2>&1; then
    printf '复用已安装的 Rust %s 和 %s 目标库。\n' "$rust_version" "$rust_target"
else
    rustup toolchain install "$rust_version" --profile minimal --component rustfmt --target "$rust_target"
fi
export RUSTUP_TOOLCHAIN="$rust_version"
cargo_bin="$(rustup which cargo)"
tools_dir="$build_dir/tools"
export PATH="$tools_dir/bin:$(dirname -- "$cargo_bin"):$PATH"
"$cargo_bin" install --root "$tools_dir" --locked --version "=$cargo_ndk_version" cargo-ndk
export CARGO_TARGET_DIR="$build_dir/target"

printf '安装 Android %s 的 vcpkg 依赖。\n' "$android_abi"
"$VCPKG_ROOT/vcpkg" install --triplet arm64-android --x-install-root="$VCPKG_INSTALLED_ROOT"

printf '构建 Android %s 原生库。\n' "$android_abi"
# 让跨平台生成的 Rust 绑定使用 Android 头文件。
export BINDGEN_EXTRA_CLANG_ARGS="${BINDGEN_EXTRA_CLANG_ARGS:+$BINDGEN_EXTRA_CLANG_ARGS }--sysroot=\"$ndk_sysroot\" --target=${rust_target}${android_api}"
"$cargo_bin" ndk --platform "$android_api" --target "$rust_target" \
    build --locked --release --features hwcodec --lib

rust_lib="$CARGO_TARGET_DIR/$rust_target/release/liblibrustdesk.so"
[[ -s "$rust_lib" ]] || fail "找不到 Cargo 构建产物 $rust_lib。"
android_metadata="$build_dir/android-cargo-metadata.json"
"$cargo_bin" metadata --locked --format-version 1 --filter-platform "$rust_target" > "$android_metadata"
rustls_aar="$(python3 - "$android_metadata" <<'PYCODE'
import json
import pathlib
import sys

with open(sys.argv[1], encoding="utf-8") as source:
    packages = json.load(source)["packages"]
package = next(p for p in packages if p["name"] == "rustls-platform-verifier-android")
version = package["version"]
maven = pathlib.Path(package["manifest_path"]).parent / "maven"
print(maven / "rustls" / "rustls-platform-verifier" / version / f"rustls-platform-verifier-{version}.aar")
PYCODE
)"
[[ -s "$rustls_aar" ]] || fail "找不到 Android rustls 证书校验组件 $rustls_aar。"

output_dir="$project_dir/app/src/main/jniLibs/$android_abi"
dependency_dir="$project_dir/app/native-libs"
staging_dir="$(mktemp -d "$build_dir/jni.XXXXXXXX")"
trap 'rm -rf -- "$staging_dir"' EXIT
# 沿用上游 Android 的库文件名，供 System.loadLibrary("rustdesk") 加载。
install -m 0644 -- "$rust_lib" "$staging_dir/librustdesk.so"
install -m 0644 -- "$ndk_libcxx" "$staging_dir/libc++_shared.so"
# 从暂存副本移除调试信息和非运行时符号，减小发布包体积。
"$ndk_strip" --strip-all "$staging_dir/libc++_shared.so"
install -m 0644 -- "$rustls_aar" "$staging_dir/rustls-platform-verifier.aar"
mkdir -p -- "$output_dir" "$dependency_dir"
mv -fT -- "$staging_dir/rustls-platform-verifier.aar" "$dependency_dir/rustls-platform-verifier.aar"
mv -fT -- "$staging_dir/libc++_shared.so" "$output_dir/libc++_shared.so"
mv -fT -- "$staging_dir/librustdesk.so" "$output_dir/librustdesk.so"
printf '原生库已输出到 %s\n' "$output_dir"
