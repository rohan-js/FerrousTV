<#
.SYNOPSIS
    Generates a persistent local Android release keystore and uploads the signing
    secrets to GitHub Actions for rohan-js/FerrousTV.

.DESCRIPTION
    Checks that `keytool` and `gh` (GitHub CLI) are available, generates a local
    gitignored `ferroustv-release.jks` if it does not already exist using an
    interactive password prompt, base64-encodes the keystore, and uploads:
      - ANDROID_KEYSTORE_BASE64
      - ANDROID_KEYSTORE_PASSWORD
      - ANDROID_KEY_ALIAS
      - ANDROID_KEY_PASSWORD
    to the target GitHub repository via `gh secret set`.

    Secrets are never printed to the console and are never committed to Git.
    Once configured, future CI APKs are signed with the same key so they can be
    installed cleanly in place with `adb install -r` without uninstalling.

.EXAMPLE
    .\scripts\setup-signing.ps1

.EXAMPLE
    .\scripts\setup-signing.ps1 -Repo "rohan-js/FerrousTV" -KeyAlias "ferroustv"
#>
[CmdletBinding()]
param(
    [string]$Repo = "rohan-js/FerrousTV",
    [string]$KeystorePath = "",
    [string]$KeyAlias = "ferroustv",
    [string]$DName = "CN=FerrousTV, O=FerrousTV, C=US",
    [int]$ValidityDays = 10000
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

function ConvertFrom-SecureStringToPlainText {
    param([Parameter(Mandatory = $true)][System.Security.SecureString]$SecureString)
    $bstr = [System.Runtime.InteropServices.Marshal]::SecureStringToBSTR($SecureString)
    try {
        return [System.Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr)
    }
    finally {
        if ($bstr -ne [IntPtr]::Zero) {
            [System.Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
        }
    }
}

function Set-GitHubSecret {
    param(
        [Parameter(Mandatory = $true)][string]$Name,
        [Parameter(Mandatory = $true)][string]$Value,
        [Parameter(Mandatory = $true)][string]$Repository
    )
    # Write raw UTF-8 (no BOM, no trailing CRLF) directly to gh stdin so
    # PowerShell pipeline newline conversion never corrupts secrets or hits disk.
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = "gh"
    $psi.Arguments = "secret set `"$Name`" --repo `"$Repository`""
    $psi.UseShellExecute = $false
    $psi.RedirectStandardInput = $true
    $psi.RedirectStandardError = $true
    $psi.CreateNoWindow = $true
    $proc = [System.Diagnostics.Process]::Start($psi)
    try {
        $writer = New-Object System.IO.StreamWriter($proc.StandardInput.BaseStream, $utf8NoBom)
        try {
            $writer.Write($Value)
            $writer.Flush()
        }
        finally {
            $writer.Close()
        }
        $stderr = $proc.StandardError.ReadToEnd()
        $proc.WaitForExit()
        if ($proc.ExitCode -ne 0) {
            throw "Failed to upload GitHub secret '$Name' to '$Repository': $stderr"
        }
    }
    finally {
        $proc.Dispose()
    }
    Write-Host "  [OK] Uploaded secret $Name" -ForegroundColor Green
}

function Read-ValidatedPassword {
    param(
        [Parameter(Mandatory = $true)][string]$Prompt,
        [switch]$Confirm,
        [switch]$AllowEmpty
    )
    while ($true) {
        $secure = Read-Host -Prompt $Prompt -AsSecureString
        $plain = ConvertFrom-SecureStringToPlainText -SecureString $secure
        if ($AllowEmpty -and [string]::IsNullOrEmpty($plain)) {
            return ""
        }
        if ($plain.Length -lt 6) {
            Write-Host "Password must be at least 6 characters (keytool requirement)." -ForegroundColor Yellow
            continue
        }
        if ($plain.Length -lt 12) {
            Write-Warning "Password is shorter than 12 characters. Consider using a stronger password for a release keystore."
        }
        if ($Confirm) {
            $secureConfirm = Read-Host -Prompt "Confirm password" -AsSecureString
            $plainConfirm = ConvertFrom-SecureStringToPlainText -SecureString $secureConfirm
            if ($plain -cne $plainConfirm) {
                Write-Host "Passwords did not match. Please try again." -ForegroundColor Yellow
                continue
            }
        }
        return $plain
    }
}

# Resolve default keystore path at repository root
$repoRoot = Split-Path -Parent $PSScriptRoot
if ([string]::IsNullOrWhiteSpace($KeystorePath)) {
    $KeystorePath = Join-Path $repoRoot "ferroustv-release.jks"
}
elseif (-not [System.IO.Path]::IsPathRooted($KeystorePath)) {
    $KeystorePath = Join-Path (Get-Location).Path $KeystorePath
}

Write-Host "=== FerrousTV Persistent Release Signing Setup ===" -ForegroundColor Cyan
Write-Host "Repository : $Repo"
Write-Host "Keystore   : $KeystorePath"
Write-Host "Key alias  : $KeyAlias"
Write-Host ""

# 1. Check required tools
$keytoolCmd = Get-Command keytool -ErrorAction SilentlyContinue
if (-not $keytoolCmd) {
    throw "Required tool 'keytool' was not found on PATH. Install a JDK (e.g. Temurin 17) and re-run this script."
}

$ghCmd = Get-Command gh -ErrorAction SilentlyContinue
if (-not $ghCmd) {
    throw "Required tool 'gh' (GitHub CLI) was not found on PATH. Install it from https://cli.github.com/ and run 'gh auth login'."
}

gh auth status | Out-Null
if ($LASTEXITCODE -ne 0) {
    throw "GitHub CLI is not authenticated. Run 'gh auth login' and re-run this script."
}

# 2. Safety check: ensure the keystore path is gitignored (when inside the repository)
$gitCmd = Get-Command git -ErrorAction SilentlyContinue
if ($gitCmd) {
    $resolvedRepoRoot = [System.IO.Path]::GetFullPath($repoRoot).TrimEnd('\', '/')
    $resolvedKeystorePath = [System.IO.Path]::GetFullPath($KeystorePath)
    $repoPrefix = "$resolvedRepoRoot$([System.IO.Path]::DirectorySeparatorChar)"
    $isInsideRepo = $resolvedKeystorePath.StartsWith($repoPrefix, [System.StringComparison]::OrdinalIgnoreCase)

    if ($isInsideRepo) {
        Push-Location $repoRoot
        try {
            $null = & $gitCmd.Source check-ignore -q -- "$resolvedKeystorePath" 2>$null
            if ($LASTEXITCODE -ne 0) {
                throw "Safety check failed: '$KeystorePath' is NOT ignored by git. Add '*.jks' to .gitignore before proceeding."
            }
        }
        finally {
            Pop-Location
        }
    }
    else {
        Write-Host "  [INFO] Keystore path is outside the repository; skipping git check-ignore." -ForegroundColor Gray
    }
}

$storePassword = $null
$keyPassword = $null
$keystoreBase64 = $null

try {
    # 3. Generate keystore if it does not exist
    if (Test-Path -LiteralPath $KeystorePath -PathType Leaf) {
        Write-Host "Existing keystore found at '$KeystorePath'. Reusing it without regenerating." -ForegroundColor Yellow
        $storePassword = Read-ValidatedPassword -Prompt "Enter existing keystore password"
        $customKeyPassword = Read-ValidatedPassword -Prompt "Enter existing key password (press Enter if same as keystore password)" -AllowEmpty
        $keyPassword = if ([string]::IsNullOrEmpty($customKeyPassword)) { $storePassword } else { $customKeyPassword }

        # Verify the password and alias before uploading secrets
        $env:FERROUSTV_STOREPASS = $storePassword
        & $keytoolCmd.Source -list -keystore $KeystorePath -alias $KeyAlias -storepass:env FERROUSTV_STOREPASS | Out-Null
        if ($LASTEXITCODE -ne 0) {
            throw "Could not verify alias '$KeyAlias' in '$KeystorePath' with the provided password."
        }
    }
    else {
        Write-Host "No keystore found. Creating a new RSA 2048-bit release keystore..." -ForegroundColor Cyan
        $storePassword = Read-ValidatedPassword -Prompt "Enter new keystore password (min 6 chars)" -Confirm
        $customKeyPassword = Read-ValidatedPassword -Prompt "Enter new key password (press Enter to reuse keystore password)" -AllowEmpty
        $keyPassword = if ([string]::IsNullOrEmpty($customKeyPassword)) { $storePassword } else { $customKeyPassword }

        $parentDir = Split-Path -Parent $KeystorePath
        if (-not [string]::IsNullOrWhiteSpace($parentDir) -and -not (Test-Path -LiteralPath $parentDir)) {
            New-Item -ItemType Directory -Path $parentDir -Force | Out-Null
        }

        $env:FERROUSTV_STOREPASS = $storePassword
        $env:FERROUSTV_KEYPASS = $keyPassword
        & $keytoolCmd.Source -genkeypair `
            -keystore $KeystorePath `
            -keyalg RSA `
            -keysize 2048 `
            -validity $ValidityDays `
            -alias $KeyAlias `
            -dname $DName `
            -storepass:env FERROUSTV_STOREPASS `
            -keypass:env FERROUSTV_KEYPASS

        if ($LASTEXITCODE -ne 0) {
            throw "keytool failed to generate the release keystore."
        }
        Write-Host "  [OK] Generated local gitignored keystore at $KeystorePath" -ForegroundColor Green
    }

    # 4. Base64-encode the keystore (single line, no wrapping)
    $keystoreBytes = [System.IO.File]::ReadAllBytes($KeystorePath)
    $keystoreBase64 = [System.Convert]::ToBase64String($keystoreBytes)

    # 5. Upload secrets to GitHub Actions (values passed via stdin, never printed)
    Write-Host ""
    Write-Host "Uploading signing secrets to '$Repo'..." -ForegroundColor Cyan
    Set-GitHubSecret -Name "ANDROID_KEYSTORE_BASE64" -Value $keystoreBase64 -Repository $Repo
    Set-GitHubSecret -Name "ANDROID_KEYSTORE_PASSWORD" -Value $storePassword -Repository $Repo
    Set-GitHubSecret -Name "ANDROID_KEY_ALIAS" -Value $KeyAlias -Repository $Repo
    Set-GitHubSecret -Name "ANDROID_KEY_PASSWORD" -Value $keyPassword -Repository $Repo

    Write-Host ""
    Write-Host "Success! All 4 signing secrets are configured for $Repo." -ForegroundColor Green
    Write-Host "Future CI APKs will install cleanly in place with 'adb install -r' without uninstalling."
    Write-Host "IMPORTANT: Back up '$KeystorePath' and its password securely offline. Do NOT commit it to git." -ForegroundColor Yellow
}
finally {
    Remove-Item Env:FERROUSTV_STOREPASS -ErrorAction SilentlyContinue
    Remove-Item Env:FERROUSTV_KEYPASS -ErrorAction SilentlyContinue
    $storePassword = $null
    $keyPassword = $null
    $keystoreBase64 = $null
}
