param([ValidateSet('all','apk','exe')][string]$Target = 'all')
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$dist = Join-Path $root 'dist'

function Invoke-Tool {
    $tool = $args[0]
    $arguments = $args[1..($args.Count - 1)]
    & $tool @arguments
    if ($LASTEXITCODE -ne 0) { throw "$tool 失败，退出码 $LASTEXITCODE" }
}

function Build-Apk {
    $signDir = Join-Path $root '.signing'
    foreach ($file in 'release.pk8','release.x509.pem') {
        if (!(Test-Path "$signDir\$file" -PathType Leaf)) { throw "缺少签名文件 $signDir\$file" }
    }
    $image = 'uu-android:local'
    Invoke-Tool docker build --load --platform linux/amd64 -t $image "$root\app\scripts"
    $stage = New-Item -ItemType Directory -Path (Join-Path $dist ([guid]::NewGuid().ToString()))
    try {
        $mount = "$($stage.FullName):/out"
        Invoke-Tool docker run --rm --platform linux/amd64 -v $mount -v "${root}\app:/src:ro" `
            -v uu-android-cache:/cache -v uu-android-native:/work/.native-build $image build
        Invoke-Tool docker run --rm --network none --platform linux/amd64 -v $mount -v "${signDir}:/signing:ro" $image sign
        Move-Item (Join-Path $stage.FullName 'release.apk') "$dist\uuRustDesk-release.apk" -Force
    } finally {
        Remove-Item -LiteralPath $stage.FullName -Recurse -Force
    }
}

function Build-Exe {
    Set-Location "$root\rustdesk"
    $tools = Join-Path (Split-Path $root -Qualifier) '\uu-build'
    if (Test-Path "$tools\venv\Scripts\python3.exe") {
        $env:Path = "$tools\venv\Scripts;$tools\sdk\flutter\bin;$env:Path"
        if (!$env:VCPKG_ROOT) { $env:VCPKG_ROOT = "$tools\vcpkg" }
        $env:LIBCLANG_PATH = "$env:ProgramFiles\LLVM\bin"
        $env:RUSTUP_TOOLCHAIN = '1.75.0'
    }
    $missing = @()
    foreach ($cmd in 'flutter','cargo','python3','pip3','cmake') {
        if (!(Get-Command $cmd -ErrorAction SilentlyContinue) -or (Get-Command $cmd).Source -like '*\WindowsApps\python3.exe') { $missing += $cmd }
    }
    foreach ($file in 'libs/hbb_common/Cargo.toml','src/bridge_generated.rs','src/bridge_generated.io.rs','flutter/lib/generated_bridge.dart','flutter/lib/generated_bridge.freezed.dart') {
        if (!(Test-Path $file -PathType Leaf)) { $missing += $file }
    }
    if (!$env:VCPKG_ROOT -or !(Test-Path "$env:VCPKG_ROOT\vcpkg.exe")) { $missing += 'VCPKG_ROOT' }
    $vswhere = "${env:ProgramFiles(x86)}\Microsoft Visual Studio\Installer\vswhere.exe"
    if (!(Get-Command cl.exe -ErrorAction SilentlyContinue) -and !((Test-Path $vswhere) -and (& $vswhere -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath))) { $missing += 'MSVC x64' }
    if ($missing.Count) { throw "缺少桌面构建依赖：$($missing -join ', ')。见 BUILD.md" }
    $version = (Select-String -Path Cargo.toml -Pattern '^version\s*=\s*"([^"]+)"' | Select-Object -First 1).Matches[0].Groups[1].Value
    $packed = "rustdesk-$version-install.exe"
    if (Test-Path $packed) { throw "请先移走旧产物 $packed" }
    $env:VCPKG_DEFAULT_HOST_TRIPLET = 'x64-windows-static'
    $env:VCPKG_INSTALLED_ROOT = "$env:VCPKG_ROOT\installed"
    Invoke-Tool "$env:VCPKG_ROOT\vcpkg.exe" install --triplet x64-windows-static "--x-install-root=$env:VCPKG_INSTALLED_ROOT"
    Set-Location flutter
    Invoke-Tool flutter pub get
    Set-Location ..
    Invoke-Tool python3 build.py --portable --flutter --hwcodec --vram
    if (!(Get-Item $packed).Length) { throw '便携包为空' }
    Move-Item $packed "$dist\uuRustDesk-x64.exe" -Force
}

[void][IO.Directory]::CreateDirectory($dist)
$failed = $false
foreach ($item in 'apk','exe') {
    if ($Target -ne 'all' -and $Target -ne $item) { continue }
    Push-Location $root
    try {
        if ($item -eq 'apk') { Build-Apk } else { Build-Exe }
        Write-Host "$item 构建成功：$dist" -ForegroundColor Green
    } catch {
        Write-Host "$item 构建失败：$_" -ForegroundColor Red
        $failed = $true
    } finally { Pop-Location }
}
if ($failed) { exit 1 }
