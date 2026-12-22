param(
    [switch]$DebugBuild
)

$ErrorActionPreference = "Stop"
$RepoRoot = Split-Path -Parent $PSScriptRoot
$RustDir = Join-Path $RepoRoot "rust"
$OutJniLibs = Join-Path $RepoRoot "android\app\src\main\jniLibs"

# rustpush otherwise requires an unrelated iMessage registration for IDS lookups.
$rustpush = Join-Path $RepoRoot "third_party\rustpush"
& (Join-Path $PSScriptRoot "prepare-evs.ps1")
if (-not (Test-Path "$rustpush\.git")) {
    throw "Missing rustpush checkout. Follow README.md before building."
}

# rustpush embeds these ignored files at compile time. Same placeholder copies
# as upstream's CI (.github/workflows/build.yml); existing files are kept.
$fairplay = Join-Path $rustpush "certs\fairplay"
New-Item -ItemType Directory -Force -Path $fairplay | Out-Null
foreach ($suffix in (193..201) + 208) {
    foreach ($ext in 'crt', 'pem') {
        $target = Join-Path $fairplay "4056631661436364584235346952$suffix.$ext"
        if (-not (Test-Path -LiteralPath $target)) {
            Copy-Item -LiteralPath "$rustpush\certs\legacy-fairplay\fairplay.$ext" -Destination $target
        }
    }
}

try {
    $ErrorActionPreference = "Continue"
    foreach ($file in 'rustpush-facetime.patch', 'rustpush-audio.patch', 'rustpush-signin.patch', 'rustpush-pushid.patch', 'rustpush-media.patch', 'rustpush-call-routing.patch', 'rustpush-rate.patch', 'rustpush-share-sound.patch') {
        $patch = Join-Path $PSScriptRoot $file
        & git -C $rustpush apply --reverse --check $patch 2>$null
        if ($LASTEXITCODE -ne 0) {
            & git -C $rustpush apply $patch
            if ($LASTEXITCODE -ne 0) {
                throw "$file failed. Check rustpush revision and local changes."
            }
        }
    }
} finally {
    $ErrorActionPreference = "Stop"
}

# Resolve JDK 21
if (-not $env:JAVA_HOME -or -not (Test-Path "$env:JAVA_HOME\bin\java.exe")) {
    $candidates = @(
        "C:\Users\bolua\.jdks\temurin-21",
        "C:\Program Files\Eclipse Adoptium\jdk-21*"
    )
    foreach ($c in $candidates) {
        $match = Get-Item $c -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($match) { $env:JAVA_HOME = $match.FullName; break }
    }
}

# Resolve Android SDK + NDK
if (-not $env:ANDROID_HOME) {
    $env:ANDROID_HOME = Join-Path $env:LOCALAPPDATA "Android\Sdk"
}
if (-not $env:ANDROID_NDK_HOME) {
    $ndkRoot = Join-Path $env:ANDROID_HOME "ndk"
    $latestNdk = Get-ChildItem $ndkRoot -Directory -ErrorAction SilentlyContinue | Sort-Object Name -Descending | Select-Object -First 1
    if ($latestNdk) {
        $env:ANDROID_NDK_HOME = $latestNdk.FullName
    } else {
        throw "Android NDK not found under $ndkRoot. Install ndk;27.2.12479018 first."
    }
}

# Resolve protoc
if (-not $env:PROTOC) {
    $portableProtoc = "C:\Users\bolua\.local\protoc\bin\protoc.exe"
    if (Test-Path $portableProtoc) {
        $env:PROTOC = $portableProtoc
    }
}

# Use Git MSYS Perl (Unix forward-slash paths required by OpenSSL 3.5 linux-aarch64)
# with pure-Perl overlay for Locale::Maketext::Simple + NDK make.exe
$gitUsrBin = "C:\Program Files\Git\usr\bin"
$ndkPrebuiltBin = Join-Path $env:ANDROID_NDK_HOME "prebuilt\windows-x86_64\bin"
if (Test-Path "$gitUsrBin\perl.exe") {
    # Use bare `perl` + PERL5OPT (immune to MSYS colon-splitting) + parallel MAKEFLAGS
    # with bare LLVM tools so OpenSSL 3.5 compiles cleanly under Git sh.exe.
    $ndkLlvmBin = Join-Path $env:ANDROID_NDK_HOME "toolchains\llvm\prebuilt\windows-x86_64\bin"
    $env:PERL = "perl"
    Remove-Item Env:PERL5LIB -ErrorAction SilentlyContinue
    $env:PERL5OPT = "-I/c/Users/bolua/.local/git-perl-extra"
    $env:MSYS2_ENV_CONV_EXCL = "PERL5OPT;PERL5LIB"
    $env:MAKEFLAGS = "-j$env:NUMBER_OF_PROCESSORS CC=clang AR=llvm-ar RANLIB=llvm-ranlib"
    $env:Path = "$gitUsrBin;$ndkPrebuiltBin;$ndkLlvmBin;$env:Path"
} else {
    throw "Git MSYS Perl not found at $gitUsrBin\perl.exe"
}

$env:CPATH = "$(Join-Path $RustDir 'audio\ndk')" + $(if ($env:CPATH) { ";$env:CPATH" })
Write-Host "JAVA_HOME=$env:JAVA_HOME"
Write-Host "ANDROID_HOME=$env:ANDROID_HOME"
Write-Host "ANDROID_NDK_HOME=$env:ANDROID_NDK_HOME"
Write-Host "PROTOC=$env:PROTOC"

New-Item -ItemType Directory -Force -Path $OutJniLibs | Out-Null

Push-Location $RustDir
try {
    $ErrorActionPreference = "Continue"
    if ($DebugBuild) {
        & cargo ndk -t arm64-v8a -o $OutJniLibs build
    } else {
        & cargo ndk -t arm64-v8a -o $OutJniLibs build --release
    }
    if ($LASTEXITCODE -ne 0) {
        throw "cargo-ndk build failed with exit code $LASTEXITCODE"
    }
} finally {
    Pop-Location
}

$soPath = Join-Path $OutJniLibs "arm64-v8a\libfacenative_core.so"
if (-not (Test-Path $soPath)) {
    throw "Expected output missing: $soPath"
}
$sizeMB = [Math]::Round((Get-Item $soPath).Length / 1MB, 2)
Write-Host "Built $soPath ($sizeMB MB)"
