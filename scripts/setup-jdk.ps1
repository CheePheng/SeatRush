# Installs a portable Temurin 25 JDK (Windows x64) into .tools\jdk-25 for this repository.
#
# It asks the Adoptium API which file is the latest Temurin 25 GA build, downloads that zip and
# its published .sha256.txt into a new, empty folder under .tools\, checks the zip with
# Get-FileHash against the published SHA-256, and only then extracts it. Every step is written to
# setup-jdk.log in that folder, the computed and published hashes included.
#
# Run it from the repository root in Windows PowerShell 5.1 or PowerShell 7:
#   powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\setup-jdk.ps1
# Then, in each session that runs Java builds:  . .\scripts\env.ps1
#
# -Replace swaps an existing .tools\jdk-25 for the new build (the old one is kept beside it,
# renamed). Without it, the script stops if a JDK is already installed.

[CmdletBinding()]
param(
    [string]$ApiUrl = 'https://api.adoptium.net/v3/binary/latest/25/ga/windows/x64/jdk/hotspot/normal/eclipse',
    [switch]$Replace
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
# The progress bar makes Invoke-WebRequest many times slower in Windows PowerShell 5.1.
$ProgressPreference = 'SilentlyContinue'
# Windows PowerShell 5.1 may not offer TLS 1.2 by default; GitHub and Adoptium require it.
[Net.ServicePointManager]::SecurityProtocol = [Net.ServicePointManager]::SecurityProtocol -bor [Net.SecurityProtocolType]::Tls12

$root = Split-Path -Parent $PSScriptRoot
$tools = Join-Path $root '.tools'
$jdkHome = Join-Path $tools 'jdk-25'
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$work = Join-Path $tools "jdk-download-$stamp"
$log = Join-Path $work 'setup-jdk.log'
$utf8 = New-Object System.Text.UTF8Encoding($false)

function Write-Log([string]$Message) {
    $line = '{0}  {1}' -f (Get-Date -Format 'yyyy-MM-ddTHH:mm:sszzz'), $Message
    Write-Host $line
    [System.IO.File]::AppendAllText($log, "$line`n", $utf8)
}

# The API answers with a redirect to the release file. Reading the redirect (instead of following
# it) gives the file's name and the address of its published .sha256.txt.
function Resolve-Redirect([string]$Url) {
    $request = [System.Net.HttpWebRequest]::Create($Url)
    $request.Method = 'GET'
    $request.AllowAutoRedirect = $false
    $request.UserAgent = 'seat-rush-setup-jdk'
    try {
        $response = $request.GetResponse()
    } catch [System.Net.WebException] {
        $response = $_.Exception.Response
        if ($null -eq $response) { throw }
    }
    try {
        $status = [int]$response.StatusCode
        $location = $response.Headers['Location']
    } finally {
        $response.Close()
    }
    if ($status -lt 300 -or $status -ge 400 -or [string]::IsNullOrEmpty($location)) {
        throw "Expected a redirect from $Url, got HTTP $status"
    }
    return (New-Object System.Uri((New-Object System.Uri($Url)), $location)).AbsoluteUri
}

if ((Test-Path -LiteralPath $jdkHome) -and -not $Replace) {
    throw "A JDK is already installed at $jdkHome. Run with -Replace to install the latest build in its place."
}
if (Test-Path -LiteralPath $work) {
    throw "$work already exists; the download needs a new, empty folder."
}
New-Item -ItemType Directory -Path $work | Out-Null

Write-Log "Seat Rush JDK setup"
Write-Log "PowerShell $($PSVersionTable.PSVersion) on $([Environment]::OSVersion.VersionString)"
Write-Log "API: $ApiUrl"

$zipUrl = Resolve-Redirect $ApiUrl
$zipName = [System.Uri]::UnescapeDataString(([System.Uri]$zipUrl).Segments[-1])
if ($zipName -notmatch '^OpenJDK25U-jdk_x64_windows_hotspot_[0-9A-Za-z._+-]+\.zip$') {
    throw "Unexpected file name from the API: $zipName"
}
$zipPath = Join-Path $work $zipName
$shaUrl = "$zipUrl.sha256.txt"
$shaPath = "$zipPath.sha256.txt"
Write-Log "Redirects to: $zipUrl"
Write-Log "Published checksum file: $shaUrl"

Invoke-WebRequest -Uri $shaUrl -OutFile $shaPath -UseBasicParsing -UserAgent 'seat-rush-setup-jdk'
$shaText = [System.IO.File]::ReadAllText($shaPath).Trim()
$shaFields = $shaText -split '\s+'
if ($shaFields.Count -lt 2 -or $shaFields[0] -notmatch '^[0-9A-Fa-f]{64}$') {
    throw "Cannot read a SHA-256 from $shaUrl ($shaText)"
}
$published = $shaFields[0].ToLowerInvariant()
$publishedFor = $shaFields[1].TrimStart('*')
if ($publishedFor -ne $zipName) {
    throw "The checksum file names $publishedFor, not $zipName"
}
Write-Log "Published SHA-256: $published  ($publishedFor)"

Write-Log "Downloading $zipName"
$started = Get-Date
Invoke-WebRequest -Uri $zipUrl -OutFile $zipPath -UseBasicParsing -UserAgent 'seat-rush-setup-jdk'
$size = (Get-Item -LiteralPath $zipPath).Length
Write-Log ("Downloaded {0} bytes in {1:N1} s" -f $size, ((Get-Date) - $started).TotalSeconds)

$computed = (Get-FileHash -LiteralPath $zipPath -Algorithm SHA256).Hash.ToLowerInvariant()
Write-Log "Computed SHA-256 (Get-FileHash): $computed"
if ($computed -ne $published) {
    Write-Log "MISMATCH: the download does not match the published SHA-256. Nothing was extracted."
    Remove-Item -LiteralPath $zipPath -Force
    throw "SHA-256 mismatch for $zipName"
}
Write-Log "SHA-256 match: computed equals published"

$extractDir = Join-Path $work 'extracted'
New-Item -ItemType Directory -Path $extractDir | Out-Null
Add-Type -AssemblyName System.IO.Compression.FileSystem
[System.IO.Compression.ZipFile]::ExtractToDirectory($zipPath, $extractDir)
$top = @(Get-ChildItem -LiteralPath $extractDir)
if ($top.Count -ne 1 -or -not $top[0].PSIsContainer) {
    throw "Expected one folder at the top of $zipName, found $($top.Count) entries"
}
$release = $top[0].Name
if (-not (Test-Path -LiteralPath (Join-Path $top[0].FullName 'bin\java.exe'))) {
    throw "$zipName has no bin\java.exe under $release"
}
Write-Log "Extracted $release"

if (Test-Path -LiteralPath $jdkHome) {
    $previous = "$jdkHome.replaced-$stamp"
    Move-Item -LiteralPath $jdkHome -Destination $previous
    Write-Log "Moved the previous JDK to $previous"
}
Move-Item -LiteralPath $top[0].FullName -Destination $jdkHome
Remove-Item -LiteralPath $extractDir -Force
Remove-Item -LiteralPath $zipPath -Force
Write-Log "Installed $release at $jdkHome (the zip was deleted after extraction)"

$releaseFile = Join-Path $jdkHome 'release'
foreach ($line in [System.IO.File]::ReadAllLines($releaseFile)) {
    if ($line -match '^(IMPLEMENTOR|IMPLEMENTOR_VERSION|JAVA_RUNTIME_VERSION|JAVA_VERSION)=') {
        Write-Log "release: $line"
    }
}

# java -version writes to stderr; in Windows PowerShell 5.1 a redirected native stderr line is an
# error record, which would stop the script under ErrorActionPreference Stop.
$ErrorActionPreference = 'Continue'
$versionLines = & (Join-Path $jdkHome 'bin\java.exe') -version 2>&1 | ForEach-Object { $_.ToString() }
$exitCode = $LASTEXITCODE
$ErrorActionPreference = 'Stop'
foreach ($line in $versionLines) { Write-Log "java -version: $line" }
if ($exitCode -ne 0) { throw "java -version exited with $exitCode" }

Write-Log "Done. Log: $log"
