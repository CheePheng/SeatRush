# Points this PowerShell session at the portable JDK and keeps Maven's files inside .tools\.
# Dot-source it from the repository root, once per session, before any Java build:
#   . .\scripts\env.ps1
# If the window refuses to run scripts (Restricted is the default policy on Windows clients),
# allow them for that window only, then dot-source again:
#   Set-ExecutionPolicy -Scope Process -ExecutionPolicy Bypass
#
# Sets, for this session only:
#   JAVA_HOME        .tools\jdk-25, installed by scripts\setup-jdk.ps1
#   PATH             JAVA_HOME\bin first
#   MAVEN_USER_HOME  .tools\m2, where the Maven Wrapper keeps the Maven it downloads
#   MAVEN_ARGS       -Dmaven.repo.local=.tools\m2\repository, so Maven's dependency downloads stay
#                    in .tools\ as well instead of going to %USERPROFILE%\.m2
# The Maven settings (every download from Maven Central) need nothing from this script:
# .mvn\maven.config passes .mvn\settings.xml to every Maven run of the repository.

& {
    param([string]$ScriptDir)

    $root = Split-Path -Parent $ScriptDir
    $jdk = Join-Path $root '.tools\jdk-25'
    $bin = Join-Path $jdk 'bin'
    if (-not (Test-Path -LiteralPath (Join-Path $bin 'java.exe'))) {
        Write-Error "No JDK at $jdk. Run .\scripts\setup-jdk.ps1 first."
        return
    }

    $env:JAVA_HOME = $jdk
    $rest = @($env:PATH -split ';' | Where-Object { $_ -and ($_.TrimEnd('\') -ne $bin) })
    $env:PATH = (@($bin) + $rest) -join ';'

    $m2 = Join-Path $root '.tools\m2'
    $env:MAVEN_USER_HOME = $m2
    # Quoted, because mvn.cmd splits MAVEN_ARGS at spaces and the clone's path may contain some.
    $env:MAVEN_ARGS = "`"-Dmaven.repo.local=$(Join-Path $m2 'repository')`""

    $version = ''
    foreach ($line in [System.IO.File]::ReadAllLines((Join-Path $jdk 'release'))) {
        if ($line -match '^IMPLEMENTOR_VERSION="(.+)"$') { $version = $Matches[1] }
    }
    Write-Host "JAVA_HOME=$jdk ($version)"
    Write-Host "MAVEN_USER_HOME=$m2"
} $PSScriptRoot
