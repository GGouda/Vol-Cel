param(
  [string]$SdkRoot = "$env:TEMP\android-min-sdk"
)
$ErrorActionPreference = "Continue"
$proj = $PSScriptRoot
$build = "$proj\build"

# Locate or fetch minimal official Android build-tools + android-35 android.jar
$aapt2 = (Get-ChildItem "$SdkRoot\bt" -Filter "aapt2.exe" -Recurse -ErrorAction SilentlyContinue | Select-Object -First 1).FullName
$androidJar = (Get-ChildItem "$SdkRoot\pl" -Filter "android.jar" -Recurse -ErrorAction SilentlyContinue | Select-Object -First 1).FullName

if (-not $aapt2 -or -not $androidJar) {
  New-Item -ItemType Directory -Force -Path "$SdkRoot\bt","$SdkRoot\pl" | Out-Null
  $base = "https://dl.google.com/android/repository/"
  Add-Type -AssemblyName System.IO.Compression
  Add-Type -AssemblyName System.IO.Compression.FileSystem

  if (-not $aapt2) {
    Write-Host "Fetching Android build-tools 35.0.1..."
    curl.exe -sSL "${base}build-tools_r35.0.1_windows.zip" -o "$SdkRoot\bt.zip"
    if ($LASTEXITCODE -ne 0) { Write-Error "Failed to download build-tools"; exit 1 }
    [System.IO.Compression.ZipFile]::ExtractToDirectory("$SdkRoot\bt.zip", "$SdkRoot\bt")
    Remove-Item "$SdkRoot\bt.zip" -Force
    $aapt2 = (Get-ChildItem "$SdkRoot\bt" -Filter "aapt2.exe" -Recurse | Select-Object -First 1).FullName
  }
  if (-not $androidJar) {
    Write-Host "Fetching Android 35 android.jar..."
    curl.exe -sSL "${base}platform-35_r02.zip" -o "$SdkRoot\pl.zip"
    if ($LASTEXITCODE -ne 0) { Write-Error "Failed to download android-35"; exit 1 }
    $z = [System.IO.Compression.ZipFile]::OpenRead("$SdkRoot\pl.zip")
    $entry = $z.Entries | Where-Object { $_.Name -eq "android.jar" } | Select-Object -First 1
    [System.IO.Compression.ZipFileExtensions]::ExtractToFile($entry, "$SdkRoot\pl\android.jar", $true)
    $z.Dispose()
    Remove-Item "$SdkRoot\pl.zip" -Force
    $androidJar = "$SdkRoot\pl\android.jar"
  }
}

$bt = Split-Path $aapt2 -Parent
Remove-Item $build -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path "$build\gen","$build\classes","$build\dex" | Out-Null

& "$bt\aapt2.exe" compile --dir "$proj\res" -o "$build\res.zip"
if ($LASTEXITCODE -ne 0) { Write-Error "aapt2 compile failed"; exit 1 }

& "$bt\aapt2.exe" link -I $androidJar --manifest "$proj\AndroidManifest.xml" -o "$build\unaligned.apk" "$build\res.zip" --java "$build\gen"
if ($LASTEXITCODE -ne 0) { Write-Error "aapt2 link failed"; exit 1 }

$javaFiles = @(Get-ChildItem "$build\gen","$proj\src" -Filter "*.java" -Recurse | Select-Object -ExpandProperty FullName)
& javac -Xlint:-options -source 11 -target 11 -classpath $androidJar -d "$build\classes" $javaFiles
if ($LASTEXITCODE -ne 0) { Write-Error "javac failed"; exit 1 }

$classFiles = @(Get-ChildItem "$build\classes" -Filter "*.class" -Recurse | Select-Object -ExpandProperty FullName)
$quotedClasses = ($classFiles | ForEach-Object { "`"$_`"" }) -join ' '
& cmd /c "`"$bt\d8.bat`" --min-api 29 --lib `"$androidJar`" --output `"$build\dex`" $quotedClasses"
if ($LASTEXITCODE -ne 0) { Write-Error "d8 failed"; exit 1 }

Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$build\unaligned.apk", [System.IO.Compression.ZipArchiveMode]::Update)
[System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$build\dex\classes.dex", "classes.dex", [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
$zip.Dispose()

& "$bt\zipalign.exe" -f -p 4 "$build\unaligned.apk" "$build\aligned.apk"
if ($LASTEXITCODE -ne 0) { Write-Error "zipalign failed"; exit 1 }

$ks = "$proj\volaccel.jks"
if (-not (Test-Path $ks)) {
  $keytool = (Get-Command keytool -ErrorAction SilentlyContinue).Source
  if (-not $keytool) { $keytool = (Get-ChildItem "C:\Program Files\Java" -Filter "keytool.exe" -Recurse -ErrorAction SilentlyContinue | Select-Object -First 1).FullName }
  & $keytool -genkeypair -keystore $ks -storepass volaccel -keypass volaccel -alias volaccel -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=VolAccel,O=Local" 2>&1 | Out-Null
  if ($LASTEXITCODE -ne 0) { Write-Error "keytool failed"; exit 1 }
}

& cmd /c "`"$bt\apksigner.bat`" sign --ks `"$ks`" --ks-pass pass:volaccel --key-pass pass:volaccel --ks-key-alias volaccel --out `"$build\VolAccel.apk`" `"$build\aligned.apk`"" 2>&1 | Out-Null
if ($LASTEXITCODE -ne 0) { Write-Error "apksigner sign failed"; exit 1 }

Write-Host "Built: $build\VolAccel.apk ($((Get-Item "$build\VolAccel.apk").Length) bytes)"
