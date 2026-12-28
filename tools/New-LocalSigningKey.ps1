# Optional local distribution signature. No passwords are passed on the command line.
# Run once from the project root with JDK 17's keytool in PATH.
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$file = Join-Path $root 'signing.properties'
$dir = Join-Path $root '.signing'
$key = Join-Path $dir 'Fujilink.p12'
if ((Test-Path $file) -or (Test-Path $key)) { throw 'Local signing key or settings already exist.' }
New-Item -Force -ItemType Directory -Path $dir | Out-Null
$random = [Security.Cryptography.RandomNumberGenerator]::Create()
$bytes = New-Object byte[] 36
try { $random.GetBytes($bytes) } finally { $random.Dispose() }
$env:FUJILINK_STORE_SECRET = [Convert]::ToBase64String($bytes)
try {
    & keytool -genkeypair -keystore $key -storetype PKCS12 -alias fujilink `
        -storepass:env FUJILINK_STORE_SECRET -keypass:env FUJILINK_STORE_SECRET `
        -keyalg RSA -keysize 3072 -validity 10000 -dname 'CN=Fujilink Local Distribution'
    if ($LASTEXITCODE) { throw 'keytool failed' }
    @"
storeFile=.signing/Fujilink.p12
storePassword=$env:FUJILINK_STORE_SECRET
keyAlias=fujilink
keyPassword=$env:FUJILINK_STORE_SECRET
"@ | Set-Content -Path $file -Encoding Ascii
} finally {
    Remove-Item Env:FUJILINK_STORE_SECRET
}
