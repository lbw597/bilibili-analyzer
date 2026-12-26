$ErrorActionPreference = 'Stop'
$repository = 'lbw597/bilibili-analyzer'
$configurationPath = Join-Path $PSScriptRoot '.env.release'
if (-not (Test-Path -LiteralPath $configurationPath -PathType Leaf)) {
    throw 'Missing android/.env.release. Configure the local signed release build first.'
}

$configured = @{}
foreach ($line in Get-Content -LiteralPath $configurationPath -Encoding UTF8) {
    if ($line -match '^\s*(#.*)?$') { continue }
    $separator = $line.IndexOf('=')
    if ($separator -le 0) { throw 'Invalid .env.release entry; use literal NAME=value lines.' }
    $name = $line.Substring(0, $separator)
    $value = $line.Substring($separator + 1)
    if ($name -notin @('ANDROID_RELEASE_STORE_FILE', 'ANDROID_RELEASE_STORE_PASSWORD', 'ANDROID_RELEASE_KEY_ALIAS', 'ANDROID_RELEASE_KEY_PASSWORD')) {
        throw 'Unexpected release signing variable in android/.env.release.'
    }
    if ($configured.ContainsKey($name)) { throw 'Duplicate release signing variable in android/.env.release.' }
    $configured[$name] = $value
}
foreach ($name in @('ANDROID_RELEASE_STORE_FILE', 'ANDROID_RELEASE_STORE_PASSWORD', 'ANDROID_RELEASE_KEY_ALIAS', 'ANDROID_RELEASE_KEY_PASSWORD')) {
    if ([string]::IsNullOrWhiteSpace([string]$configured[$name])) { throw "Missing required release signing variable: $name" }
}

$storePath = [string]$configured['ANDROID_RELEASE_STORE_FILE']
if (-not [IO.Path]::IsPathRooted($storePath)) { $storePath = Join-Path $PSScriptRoot $storePath }
$storePath = [IO.Path]::GetFullPath($storePath)
if (-not (Test-Path -LiteralPath $storePath -PathType Leaf)) { throw 'Configured release keystore file does not exist.' }
$ghCommand = Get-Command gh -CommandType Application -ErrorAction SilentlyContinue
if ($null -eq $ghCommand) { throw 'GitHub CLI (gh) is required to configure Actions secrets.' }

$secrets = [ordered]@{
    ANDROID_RELEASE_KEYSTORE_BASE64 = [Convert]::ToBase64String([IO.File]::ReadAllBytes($storePath))
    ANDROID_RELEASE_STORE_PASSWORD = [string]$configured['ANDROID_RELEASE_STORE_PASSWORD']
    ANDROID_RELEASE_KEY_ALIAS = [string]$configured['ANDROID_RELEASE_KEY_ALIAS']
    ANDROID_RELEASE_KEY_PASSWORD = [string]$configured['ANDROID_RELEASE_KEY_PASSWORD']
}
foreach ($name in $secrets.Keys) {
    $startInfo = [Diagnostics.ProcessStartInfo]::new()
    $startInfo.FileName = $ghCommand.Source
    $startInfo.Arguments = "secret set $name --repo $repository"
    $startInfo.UseShellExecute = $false
    $startInfo.RedirectStandardInput = $true
    $startInfo.RedirectStandardOutput = $true
    $startInfo.RedirectStandardError = $true
    $process = [Diagnostics.Process]::new()
    $process.StartInfo = $startInfo
    if (-not $process.Start()) { throw "Could not start GitHub CLI while setting $name." }
    $process.StandardInput.Write([string]$secrets[$name])
    $process.StandardInput.Close()
    $standardOutput = $process.StandardOutput.ReadToEnd()
    $standardError = $process.StandardError.ReadToEnd()
    $process.WaitForExit()
    if ($process.ExitCode -ne 0) {
        $reason = $standardError.Trim()
        if ([string]::IsNullOrWhiteSpace($reason)) { $reason = "gh exited with code $($process.ExitCode)." }
        throw "Could not set GitHub Actions secret $name. $reason"
    }
    Write-Output "Configured GitHub Actions secret: $name"
    $process.Dispose()
}
Write-Output 'Verify the configured secret names with: gh secret list --repo lbw597/bilibili-analyzer'
