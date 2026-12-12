#!/usr/bin/env bash
set -euo pipefail

if [[ $1 == sign ]]; then
    zipalign -f 4 /out/unsigned.apk aligned.apk
    apksigner sign --key /signing/release.pk8 --cert /signing/release.x509.pem \
        --out signed.apk aligned.apk
    apksigner verify --verbose signed.apk
    for lib in librustdesk.so libc++_shared.so; do
        unzip -p signed.apk "lib/arm64-v8a/$lib" > "$lib"
        test -s "$lib"
    done
    cp signed.apk /out/release.apk
    exit 0
fi

mkdir app scripts
cp -r /src/{gradle,gradlew,*.gradle.kts,native} .
cp -r /src/app/{build.gradle.kts,src} app/
cp /src/scripts/build-rustdesk-core.sh scripts/
sed -i 's/\r$//' gradlew scripts/*.sh native/*.patch
export CARGO_BUILD_JOBS=3 VCPKG_MAX_CONCURRENCY=3
export RUSTDESK_SOURCE=/cache/upstream
mkdir -p /cache/cargo/{registry,git}
ln -s /cache/cargo/registry "$CARGO_HOME/registry"
ln -s /cache/cargo/git "$CARGO_HOME/git"
fetch_commit() {
    local dir=$1 repo=$2 commit=$3
    [[ $commit =~ ^[0-9a-f]{40}$ ]]
    git init -q "$dir"
    git -C "$dir" cat-file -e "$commit^{commit}" 2>/dev/null || \
        git -C "$dir" fetch --depth=1 "https://github.com/$repo.git" "$commit"
}
commit=$(sed -n 's/^rustdesk_commit=//p' scripts/build-rustdesk-core.sh)
fetch_commit "$RUSTDESK_SOURCE" rustdesk/rustdesk "$commit"
hbb=$(git -C "$RUSTDESK_SOURCE" rev-parse "$commit:libs/hbb_common")
fetch_commit "$RUSTDESK_SOURCE/libs/hbb_common" rustdesk/hbb_common "$hbb"
bash scripts/build-rustdesk-core.sh
test -s app/native-libs/rustls-platform-verifier.aar
bash gradlew --no-daemon assembleRelease
cp app/build/outputs/apk/release/app-release-unsigned.apk /out/unsigned.apk
