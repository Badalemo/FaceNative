$ErrorActionPreference = 'Stop'
$root = Join-Path (Split-Path -Parent $PSScriptRoot) 'third_party\evs'
$version = '26443-j00'
$marker = Join-Path $root $version
if (Test-Path -LiteralPath $marker) { return }
$zip = Join-Path $env:TEMP "facenative-$version.zip"
if (-not (Test-Path -LiteralPath $zip)) {
    Invoke-WebRequest -UseBasicParsing -Uri "https://www.3gpp.org/ftp/Specs/archive/26_series/26.443/$version.zip" -OutFile $zip
}
if ((Get-FileHash -LiteralPath $zip -Algorithm SHA256).Hash -ne '0186E1C977927C5C67449B72ABEBA985EED80772102F7EAA48128119D9A17D27') {
    throw "Unexpected EVS archive at $zip"
}
Add-Type -AssemblyName System.IO.Compression.FileSystem
$outer = [IO.Compression.ZipFile]::OpenRead($zip)
try {
    $nested = $outer.GetEntry('26443-i00-ANSI-C_source_code.zip').Open()
    $source = [IO.Compression.ZipArchive]::new($nested, [IO.Compression.ZipArchiveMode]::Read)
    foreach ($entry in $source.Entries) {
        if ($entry.FullName -notmatch '^c-code/((lib_(com|dec)/[\w.-]+\.[ch]|lib_enc/[\w.-]+\.h|readme\.txt))$') { continue }
        $path = Join-Path $root $Matches[1]
        [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($path)) | Out-Null
        [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $path, $true)
    }
    [IO.File]::WriteAllText($marker, $version)
} finally {
    if ($source) { $source.Dispose() }
    if ($nested) { $nested.Dispose() }
    $outer.Dispose()
}
