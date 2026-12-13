# Build Claude Father without Gradle.
# Needs the Android SDK (build-tools, one platform), a JDK 17 and Python 3.
# Sources are copied to an ASCII-only temp directory first because the SDK
# batch wrappers mishandle non-ASCII paths. The signing key is read in place:
# no copy of the key or its password is ever made.
param(
    [string]$Sdk = $(if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { Join-Path $env:LOCALAPPDATA 'Android\Sdk' }),
    [string]$BuildTools = '35.0.1',
    [string]$Platform = 'android-35',
    [int]$VersionCode = 1,
    [string]$VersionName = '1.0.0',
    # Where claudefather.jks and claudefather.pass live. Keep it outside the repo.
    [string]$SigningDir = (Join-Path $PSScriptRoot 'signing'),
    # Create the signing key. Only for the very first build: a new key means the
    # app on the phone has to be uninstalled before the next install.
    [switch]$InitSigningKey
)
$ErrorActionPreference = 'Stop'

function Invoke-Step {
    param([string]$Name, [scriptblock]$Body)
    & $Body
    if ($LASTEXITCODE -ne 0) { throw "$Name failed with exit code $LASTEXITCODE" }
}

$root = $PSScriptRoot
$secretDir = $SigningDir
$keystore = Join-Path $secretDir 'claudefather.jks'
$passFile = Join-Path $secretDir 'claudefather.pass'
$dist = Join-Path $root 'dist'
$work = Join-Path $env:TEMP ('claude-father-' + [Guid]::NewGuid().ToString('N'))

$bt = Join-Path $Sdk "build-tools\$BuildTools"
$androidJar = Join-Path $Sdk "platforms\$Platform\android.jar"
foreach ($p in @($bt, $androidJar)) {
    if (-not (Test-Path $p)) { throw "Missing SDK component: $p" }
}

# Signing key: created once, reused so later builds install as updates.
$hasKey = Test-Path -LiteralPath $keystore -PathType Leaf
$hasPass = Test-Path -LiteralPath $passFile -PathType Leaf
if ($hasKey -xor $hasPass) {
    throw "Signing materials are incomplete in $secretDir. Restore the original pair; do not regenerate."
}
if (-not $hasKey) {
    if (-not $InitSigningKey) {
        throw "No signing key in $secretDir. Restore it, or pass -InitSigningKey to create a new one."
    }
    New-Item -ItemType Directory -Force $secretDir | Out-Null
    $bytes = [byte[]]::new(24)
    [System.Security.Cryptography.RandomNumberGenerator]::Fill($bytes)
    [System.IO.File]::WriteAllText($passFile, [Convert]::ToBase64String($bytes))
    Invoke-Step 'keytool' {
        keytool -genkeypair -keystore $keystore -storetype PKCS12 -alias claudefather `
            -keyalg RSA -keysize 2048 -validity 10950 -dname 'CN=claudefather' `
            -storepass:file $passFile -keypass:file $passFile
    }
}

New-Item -ItemType Directory -Force $work, "$work\gen", "$work\classes", "$work\dex" | Out-Null
try {
    Copy-Item (Join-Path $root 'AndroidManifest.xml') $work
    Copy-Item -Recurse (Join-Path $root 'res') $work
    Copy-Item -Recurse (Join-Path $root 'src') $work

    Invoke-Step 'aapt2 compile' { & "$bt\aapt2.exe" compile --dir "$work\res" -o "$work\res.zip" }
    Invoke-Step 'aapt2 link' {
        & "$bt\aapt2.exe" link -o "$work\unsigned.apk" -I $androidJar `
            --manifest "$work\AndroidManifest.xml" --java "$work\gen" `
            --min-sdk-version 26 --target-sdk-version 34 `
            --version-code $VersionCode --version-name $VersionName "$work\res.zip"
    }

    $sources = Get-ChildItem -Recurse -Filter *.java "$work\src", "$work\gen" | ForEach-Object FullName
    Invoke-Step 'javac' {
        javac -encoding UTF-8 -source 11 -target 11 -Xlint:-options -classpath $androidJar -d "$work\classes" $sources
    }

    $classes = Get-ChildItem -Recurse -Filter *.class "$work\classes" | ForEach-Object FullName
    Invoke-Step 'd8' { & "$bt\d8.bat" --release --min-api 26 --lib $androidJar --output "$work\dex" $classes }
    $dexFiles = @(Get-ChildItem -LiteralPath "$work\dex" -Filter 'classes*.dex')
    if ($dexFiles.Count -ne 1 -or $dexFiles[0].Name -ne 'classes.dex') {
        throw 'Expected exactly one classes.dex; this script does not package multidex output.'
    }

    # Append classes.dex without rewriting the entries aapt2 already laid out.
    Invoke-Step 'add dex' {
        python -I -c "import sys,zipfile; z=zipfile.ZipFile(sys.argv[1],'a',zipfile.ZIP_DEFLATED); z.write(sys.argv[2],'classes.dex'); z.close()" "$work\unsigned.apk" "$work\dex\classes.dex"
    }
    Invoke-Step 'zipalign' { & "$bt\zipalign.exe" -P 16 -f 4 "$work\unsigned.apk" "$work\aligned.apk" }

    # apksigner.jar is called through java directly: unlike apksigner.bat it
    # copes with the non-ASCII path of the key, so the key is used in place.
    # PKCS12: the key shares the store password, so only --ks-pass is given.
    $signer = Join-Path $bt 'lib\apksigner.jar'
    Invoke-Step 'apksigner sign' {
        & java -jar $signer sign --ks $keystore --ks-key-alias claudefather `
            --ks-pass "file:$passFile" `
            --out "$work\signed.apk" "$work\aligned.apk"
    }
    Invoke-Step 'apksigner verify' { & java -jar $signer verify --min-sdk-version 26 "$work\signed.apk" }

    New-Item -ItemType Directory -Force $dist | Out-Null
    $out = Join-Path $dist "claude-father-$VersionName.apk"
    Copy-Item -Force "$work\signed.apk" $out
} finally {
    Remove-Item -Recurse -Force -LiteralPath $work -ErrorAction SilentlyContinue
    if (Test-Path -LiteralPath $work) { Write-Warning "Could not remove temp build directory: $work" }
}
$hash = (Get-FileHash -Algorithm SHA256 $out).Hash.ToLower()
"built $out"
"size  $((Get-Item $out).Length) bytes"
"sha256 $hash"
