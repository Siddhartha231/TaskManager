[CmdletBinding()]
param([Parameter(Mandatory = $true)][string]$Launcher)
$ErrorActionPreference = 'Stop'
$launcherPath = (Resolve-Path -LiteralPath $Launcher).Path
$lib = Join-Path (Split-Path -Parent $launcherPath) 'app'
if (-not (Get-ChildItem -Path (Join-Path $lib 'sqlite-jdbc-*.jar') -ErrorAction SilentlyContinue)) { throw "SQLite dependency missing from $lib" }
if (-not $env:JAVA_HOME) { throw 'Set JAVA_HOME to a JDK 21 installation.' }
$java = Join-Path $env:JAVA_HOME 'bin\java.exe'
if (-not (Test-Path -LiteralPath $java)) { throw "Java not found: $java" }
$fixture = Join-Path $PSScriptRoot 'SmokeDatabase.java'
$tempDir = (Resolve-Path -LiteralPath ([IO.Path]::GetTempPath())).ProviderPath
$testRoot = Join-Path $tempDir ('daymark-smoke-' + [guid]::NewGuid().ToString('N'))
$originalEnvironment = @{}
foreach ($name in @('LOCALAPPDATA', 'APPDATA', 'USERPROFILE', 'JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS')) {
    $originalEnvironment[$name] = [Environment]::GetEnvironmentVariable($name)
}
$passed = $false
New-Item -ItemType Directory -Path $testRoot | Out-Null
function Invoke-Fixture([string]$Action, [string]$Path) {
    & $java --class-path "$lib\*" $fixture $Action $Path 2>&1 | Write-Host
    if ($LASTEXITCODE -ne 0) { throw "Fixture operation failed: $Action" }
}
function Invoke-Launch([string]$WorkDir, [string]$DataDir, [string]$ExpectedDatabase) {
    $profileDir = Split-Path -Parent $DataDir
    $env:LOCALAPPDATA = $DataDir
    $env:APPDATA = Join-Path $profileDir 'roaming-data'
    $env:USERPROFILE = Join-Path $profileDir 'home'
    $env:JAVA_TOOL_OPTIONS = '"-Duser.home=' + $env:USERPROFILE + '"'
    $env:JDK_JAVA_OPTIONS = $null
    $env:_JAVA_OPTIONS = $null
    $launchId = 'startup-' + [guid]::NewGuid().ToString('N')
    $marker = Join-Path $testRoot "$launchId.ok"
    $stdout = Join-Path $testRoot "$launchId.out.log"
    $stderr = Join-Path $testRoot "$launchId.err.log"
    $argument = '--startup-check="' + $marker + '"'
    $process = Start-Process -FilePath $launcherPath -WorkingDirectory $WorkDir -ArgumentList $argument -WindowStyle Hidden `
        -RedirectStandardOutput $stdout -RedirectStandardError $stderr -PassThru
    try {
        if (-not $process.WaitForExit(45000)) { throw 'Daymark did not finish its startup check within 45 seconds.' }
        if ($process.ExitCode -ne 0) { throw "Daymark exited with code $($process.ExitCode)." }
        if (-not (Test-Path -LiteralPath $marker -PathType Leaf)) { throw 'Daymark did not confirm startup and shutdown.' }
        $openedDatabase = Get-Content -Raw -Encoding utf8 -LiteralPath $marker
        if ([string]::IsNullOrWhiteSpace($openedDatabase) -or [IO.Path]::GetFullPath($openedDatabase) -ne $ExpectedDatabase) {
            throw "Daymark opened '$openedDatabase' instead of '$ExpectedDatabase' from '$WorkDir'."
        }
        if (-not (Test-Path -LiteralPath $ExpectedDatabase -PathType Leaf)) { throw "Expected database is missing: $ExpectedDatabase" }
        Write-Host "Opened $ExpectedDatabase from $WorkDir."
    } catch {
        Get-Content -LiteralPath $stdout, $stderr -ErrorAction SilentlyContinue | Write-Host
        throw
    } finally {
        $process.Refresh()
        if (-not $process.HasExited) { Stop-Process -Id $process.Id -Force; $process.WaitForExit() }
    }
}
function Assert-DatabaseFiles([string]$ProfileDir, [string[]]$ExpectedDatabases) {
    $files = @(Get-ChildItem -LiteralPath $ProfileDir -Filter 'daymark.db' -Recurse -Force -File | ForEach-Object FullName)
    if (Compare-Object -ReferenceObject $ExpectedDatabases -DifferenceObject $files) {
        throw "Unexpected database files in '$ProfileDir': $($files -join ', ')"
    }
}
try {
    $freshProfile = Join-Path $testRoot 'fresh-profile'
    $freshFirstWork = Join-Path $freshProfile 'first-work'
    $freshSecondWork = Join-Path $freshProfile 'second-work'
    $freshData = Join-Path $freshProfile 'local-data'
    $legacyProfile = Join-Path $testRoot 'legacy-profile'
    $legacyFirstWork = Join-Path $legacyProfile 'first-work'
    $legacySecondWork = Join-Path $legacyProfile 'second-work'
    $legacyData = Join-Path $legacyProfile 'local-data'
    New-Item -ItemType Directory -Path $freshFirstWork, $freshSecondWork, $legacyFirstWork, $legacySecondWork -Force | Out-Null
    $freshDb = Join-Path $freshData 'Daymark\daymark.db'
    Write-Host 'Opening the packaged app with a fresh profile.'
    Invoke-Launch $freshFirstWork $freshData $freshDb
    Assert-DatabaseFiles $freshProfile @($freshDb)
    Invoke-Fixture 'insert' $freshDb
    Invoke-Launch $freshSecondWork $freshData $freshDb
    Invoke-Fixture 'check-restart' $freshDb
    Assert-DatabaseFiles $freshProfile @($freshDb)
    Write-Host 'Fresh restart retained both tasks and created no working-directory database.'
    $legacyDb = Join-Path $legacyFirstWork 'daymark.db'
    $migratedDb = Join-Path $legacyData 'Daymark\daymark.db'
    Write-Host 'Opening the packaged app with a legacy database fixture.'
    Invoke-Fixture 'legacy' $legacyDb
    $legacyHash = (Get-FileHash -LiteralPath $legacyDb -Algorithm SHA256).Hash
    Invoke-Launch $legacyFirstWork $legacyData $migratedDb
    if ((Get-FileHash -LiteralPath $legacyDb -Algorithm SHA256).Hash -ne $legacyHash) { throw 'Legacy database changed during migration.' }
    Invoke-Fixture 'check-legacy' $migratedDb
    Assert-DatabaseFiles $legacyProfile @($legacyDb, $migratedDb)
    Invoke-Fixture 'insert' $migratedDb
    # Return to the first directory too, where the legacy file is still present.
    foreach ($workDir in @($legacySecondWork, $legacyFirstWork)) {
        Invoke-Launch $workDir $legacyData $migratedDb
        Invoke-Fixture 'check-legacy-restart' $migratedDb
        if ((Get-FileHash -LiteralPath $legacyDb -Algorithm SHA256).Hash -ne $legacyHash) { throw 'Legacy database changed during restart.' }
        Assert-DatabaseFiles $legacyProfile @($legacyDb, $migratedDb)
    }
    Write-Host 'Legacy restarts retained the migrated and added tasks, preserved the original, and created no second database.'
    $passed = $true
    Write-Host 'Packaged launcher, fresh profile, legacy migration, and restart smoke checks passed.'
} finally {
    foreach ($name in $originalEnvironment.Keys) {
        [Environment]::SetEnvironmentVariable($name, $originalEnvironment[$name], 'Process')
    }
    $resolvedRoot = Resolve-Path -LiteralPath $testRoot -ErrorAction SilentlyContinue
    if ($passed -and $resolvedRoot -and (Split-Path -Parent $resolvedRoot.ProviderPath) -eq $tempDir.TrimEnd('\')) {
        try {
            Remove-Item -LiteralPath $resolvedRoot.ProviderPath -Recurse -Force -ErrorAction Stop
        } catch {
            Write-Warning "Could not clean up the smoke-test fixtures at $testRoot."
        }
    } elseif (-not $passed) {
        Write-Host "Smoke-test fixtures are available at $testRoot."
    }
}
