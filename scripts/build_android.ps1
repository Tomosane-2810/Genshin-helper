param(
    [switch]$Release,
    [string]$SdkRoot = ''
)

$ErrorActionPreference = 'Stop'
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$env:PATH = "$env:USERPROFILE\.cargo\bin;$env:PATH"

$jdk = $env:JAVA_HOME
if (-not $jdk -or -not (Test-Path (Join-Path $jdk 'bin\java.exe'))) {
    $jdk = Get-ChildItem 'C:\Program Files\Eclipse Adoptium' -Directory -Filter 'jdk-17*' -ErrorAction SilentlyContinue |
        Select-Object -First 1 -ExpandProperty FullName
}
if (-not $jdk -or -not (Test-Path (Join-Path $jdk 'bin\java.exe'))) {
    throw 'JDK 17 not found. Set JAVA_HOME to your JDK 17 installation.'
}
$env:JAVA_HOME = $jdk

if (-not $SdkRoot) {
    foreach ($candidate in @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, (Join-Path $env:LOCALAPPDATA 'Android\Sdk'))) {
        if ($candidate -and (Test-Path (Join-Path $candidate 'platform-tools\adb.exe'))) {
            $SdkRoot = $candidate
            break
        }
    }
}
if (-not $SdkRoot -or -not (Test-Path (Join-Path $SdkRoot 'platform-tools\adb.exe'))) {
    throw 'Android SDK not found. Set ANDROID_HOME / ANDROID_SDK_ROOT or pass -SdkRoot <path>.'
}
$env:ANDROID_HOME = $SdkRoot
$env:ANDROID_SDK_ROOT = $SdkRoot

$ndkDir = Get-ChildItem (Join-Path $SdkRoot 'ndk') -Directory -ErrorAction SilentlyContinue |
    Sort-Object Name -Descending |
    Select-Object -First 1 -ExpandProperty FullName
if (-not $ndkDir) { throw "Android NDK not found under $SdkRoot\ndk" }
$ndkBin = Join-Path $ndkDir 'toolchains\llvm\prebuilt\windows-x86_64\bin'

$targetDir = $env:CARGO_TARGET_DIR
if (-not $targetDir) {
    $cargoCfg = Join-Path $repoRoot '.cargo\config.toml'
    if (Test-Path $cargoCfg) {
        $m = Select-String -Path $cargoCfg -Pattern '^\s*target-dir\s*=\s*"([^"]+)"' | Select-Object -First 1
        if ($m) { $targetDir = $m.Matches[0].Groups[1].Value }
    }
}
if (-not $targetDir) {
    throw 'CARGO_TARGET_DIR is not set and target-dir was not found in /.cargo/config.toml (keep build cache outside rust/target).'
}
$env:CARGO_TARGET_DIR = $targetDir
$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = Join-Path $ndkBin 'aarch64-linux-android29-clang.cmd'
$env:CC_aarch64_linux_android = Join-Path $ndkBin 'clang.exe'
$env:CFLAGS_aarch64_linux_android = '--target=aarch64-linux-android29'
$env:AR_aarch64_linux_android = Join-Path $ndkBin 'llvm-ar.exe'
$remapFlags = @(
    "--remap-path-prefix=$repoRoot=/gh",
    "--remap-path-prefix=$env:USERPROFILE=/u"
)
if ($targetDir -and -not $targetDir.StartsWith($repoRoot, [System.StringComparison]::OrdinalIgnoreCase)) {
    $remapFlags += "--remap-path-prefix=$targetDir=/t"
}
$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS = ($remapFlags -join ' ')
# Keep unwind enabled so jni_bridge::catch_unwind traps Rust panics instead of aborting the JVM.
$env:CARGO_PROFILE_RELEASE_PANIC = 'unwind'

Write-Host "Building gh-mobile (aarch64-linux-android --release)..." -ForegroundColor Cyan
cargo build --manifest-path "$repoRoot\rust\Cargo.toml" -p gh-mobile --target aarch64-linux-android --release
if ($LASTEXITCODE -ne 0) { throw "cargo build gh-mobile failed ($LASTEXITCODE)" }

$soSrc = Join-Path $targetDir 'aarch64-linux-android\release\libgh_mobile.so'
$jniDir = Join-Path $repoRoot 'mobile\android\app\src\main\jniLibs\arm64-v8a'
New-Item -ItemType Directory -Force -Path $jniDir | Out-Null
Copy-Item -Force -Path $soSrc -Destination (Join-Path $jniDir 'libgh_mobile.so')
$soSizeMb = [math]::Round((Get-Item (Join-Path $jniDir 'libgh_mobile.so')).Length / 1MB, 2)
Write-Host "Copied libgh_mobile.so ($soSizeMb MB) -> $jniDir" -ForegroundColor Green

$pyCmd = Get-Command python -ErrorAction SilentlyContinue
if ($pyCmd) {
    & $pyCmd.Source (Join-Path $repoRoot 'scripts\audit_release.py') --strict-ip --artifact $jniDir
    if ($LASTEXITCODE -ne 0) { throw "audit_release.py failed on $jniDir ($LASTEXITCODE)" }
}

$androidDir = Join-Path $repoRoot 'mobile\android'
"sdk.dir=$($SdkRoot.Replace('\', '/'))" | Set-Content -Path (Join-Path $androidDir 'local.properties') -Encoding ascii

$gradleCmd = Join-Path $androidDir 'gradlew.bat'
if (-not (Test-Path $gradleCmd)) {
    throw "Gradle wrapper not found at $gradleCmd"
}

$task = if ($Release) { 'assembleRelease' } else { 'assembleDebug' }
Write-Host "Running Gradle $task..." -ForegroundColor Cyan
Push-Location $androidDir
try {
    & $gradleCmd $task --no-daemon
    if ($LASTEXITCODE -ne 0) { throw "Gradle $task failed ($LASTEXITCODE)" }
} finally {
    Pop-Location
}

$apkRel = if ($Release) {
    'mobile\android\app\build\outputs\apk\release\app-release-unsigned.apk'
} else {
    'mobile\android\app\build\outputs\apk\debug\app-debug.apk'
}
$apkPath = Join-Path $repoRoot $apkRel
if (Test-Path $apkPath) {
    $apkMb = [math]::Round((Get-Item $apkPath).Length / 1MB, 2)
    Write-Host "APK READY: $apkPath ($apkMb MB)" -ForegroundColor Green
} else {
    throw "Expected APK not found at $apkPath"
}
