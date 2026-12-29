# Build from the project root with PowerShell 7 and Go (tested with Go 1.27.5).
$ErrorActionPreference = 'Stop'
Push-Location (Split-Path -Parent $PSScriptRoot)
try {
    $upstream = '.tools/etsrc/EasyTier-2.7.2/easytier-go'
    if (-not (Test-Path -LiteralPath "$upstream/go.mod")) {
        $archive = 'mesh/upstream/easysrc.zip'
        if (-not (Test-Path -LiteralPath $archive)) {
            New-Item -ItemType Directory -Force -Path '.tools' | Out-Null
            $archive = '.tools/easysrc.zip'
            if (-not (Test-Path -LiteralPath $archive)) {
                Invoke-WebRequest 'https://codeload.github.com/EasyTier/EasyTier/zip/refs/tags/v2.7.2' -OutFile $archive
            }
        }
        if ((Get-FileHash $archive).Hash -ne '776951962E23085EBBA0B55414A79A308C869D21B0139FDC03213D8E9A56FC4F') {
            throw 'Unexpected EasyTier 2.7.2 archive digest'
        }
        [IO.Compression.ZipFile]::ExtractToDirectory((Resolve-Path $archive).Path, (Join-Path $PWD '.tools/etsrc'))
    }
    if ((Get-FileHash "$upstream/internal/artifact/easytier_core.wasm").Hash -ne '23184C6E2619E1848E5D682D055911F4625EAE77CC35020FCC83DF1A4DD792BA') {
        throw 'Unexpected embedded core digest. Verify your replacement before updating this check.'
    }
    Set-Location mesh
    $env:CGO_ENABLED='0'
    go mod download
    if ($LASTEXITCODE -ne 0) {throw 'Missing Go modules'}
    go mod verify
    if ($LASTEXITCODE -ne 0) {throw 'Go module verification failed'}
    go test -count=1 -timeout=180s .
    if ($LASTEXITCODE -ne 0) {throw 'Bridge tests failed'}
    go build -trimpath -ldflags="-s -w" -o ../.tools/isles-et.exe .
    if ($LASTEXITCODE -ne 0) {throw 'Host build failed'}
    go build -trimpath -ldflags="-s -w" -o ../.tools/et-fixture.exe ./cmd/fixture
    if ($LASTEXITCODE -ne 0) {throw 'Fixture build failed'}
    $env:GOOS = 'android'
    $env:GOARCH = 'arm64'
    go build -buildmode=pie -trimpath -ldflags="-s -w" -o ../app/src/main/jniLibs/arm64-v8a/libisles_et.so .
    if ($LASTEXITCODE -ne 0) {throw 'Android build failed'}
} finally {
    Pop-Location
}
