# Prepare native components for a source-only checkout. The Android build
# itself does not contact GitHub or replace user-supplied JNI libraries.
param([string]$JniPath)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$abi = Join-Path $root 'app/src/main/jniLibs/arm64-v8a'
$dest = Join-Path $abi 'libeasytier_android_jni.so'
$expected = '7f7c3da9ff4f2d43c4494cc4b2a63f4fce7d5bac1db5daf242293addad053a42'
$url = 'https://raw.githubusercontent.com/originalFactor/EasyTierCompose/7b63a6066f578a91480378928909cbfff06bd0e4/app/src/main/jniLibs/arm64-v8a/libeasytier_android_jni.so'
New-Item -ItemType Directory -Force -Path $abi | Out-Null
if (Test-Path -LiteralPath $dest) {
    if ((Get-FileHash -LiteralPath $dest).Hash -ne $expected) {
        throw 'Existing JNI library differs. Left it unchanged. For a custom build use mesh/build.ps1 directly.'
    }
} else {
    $tmp = Join-Path $abi ([Guid]::NewGuid().ToString() + '.part')
    try {
        if ($JniPath) {
            Copy-Item -LiteralPath $JniPath -Destination $tmp
        } else {
            Invoke-WebRequest -Uri $url -OutFile $tmp
        }
        if ((Get-FileHash -LiteralPath $tmp).Hash -ne $expected) {
            throw 'Unexpected EasyTier Android JNI digest'
        }
        [IO.File]::Move($tmp, $dest)
    } finally {
        if (Test-Path -LiteralPath $tmp) { Remove-Item -LiteralPath $tmp }
    }
}
& (Join-Path $PSScriptRoot 'build.ps1')
