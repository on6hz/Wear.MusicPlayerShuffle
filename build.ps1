$ErrorActionPreference = "Stop"

$proj = $PSScriptRoot
$jdkCandidates = @(
    $env:JAVA_HOME,
    "C:\Program Files\Eclipse Adoptium\jdk-17.0.21.10002-hotspot",
    "C:\Users\zyguo\.jdks\jdk-17.0.21.1+2"
)
$jdkHome = $jdkCandidates | Where-Object { $_ -and (Test-Path "$_\bin\javac.exe") } | Select-Object -First 1
if (-not $jdkHome) {
    $found = Get-ChildItem "C:\Program Files" -Filter "javac.exe" -Recurse -Depth 3 -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($found) { $jdkHome = $found.Directory.Parent.FullName }
}
if (-not $jdkHome) { throw "JDK 17+ javac.exe not found" }

$jdkBin = "$jdkHome\bin"
$sdk = "$env:LOCALAPPDATA\Android\Sdk"
$androidJar = "$sdk\platforms\android-35\android.jar"
$bt = "$sdk\build-tools\36.0.0"
if (-not (Test-Path "$bt\aapt2.exe")) { $bt = "$sdk\build-tools\35.0.1" }
if (-not (Test-Path "$bt\aapt2.exe")) { throw "Android SDK build-tools not found" }

$env:JAVA_HOME = $jdkHome
$env:PATH = "$jdkBin;$env:PATH"

$build = "$proj\build"
if (Test-Path $build) { Remove-Item -Recurse -Force $build }
New-Item -ItemType Directory -Force -Path "$build\classes", "$build\dex" | Out-Null

Write-Host "[1/5] Compiling resources with aapt2..."
& "$bt\aapt2.exe" compile --dir "$proj\res" -o "$build\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }
& "$bt\aapt2.exe" link -o "$build\base.apk" --manifest "$proj\AndroidManifest.xml" -I $androidJar --java "$build\gen" "$build\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "[2/5] Compiling Java sources..."
$javaFiles = @()
$javaFiles += Get-ChildItem "$proj\src" -Recurse -Filter "*.java" | ForEach-Object { $_.FullName }
$javaFiles += Get-ChildItem "$build\gen" -Recurse -Filter "*.java" | ForEach-Object { $_.FullName }
& "$jdkBin\javac.exe" --release 11 -Xlint:all,-deprecation -encoding UTF-8 -cp $androidJar -d "$build\classes" @javaFiles
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "[3/5] Dexing classes with d8..."
$classFiles = Get-ChildItem "$build\classes" -Recurse -Filter "*.class" | ForEach-Object { $_.FullName }
& "$bt\d8.bat" --min-api 30 --lib $androidJar --output "$build\dex" @classFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "[4/5] Packaging classes.dex..."
Copy-Item "$build\base.apk" "$build\unaligned.apk" -Force
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$build\unaligned.apk", [System.IO.Compression.ZipArchiveMode]::Update)
try {
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$build\dex\classes.dex", "classes.dex", [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
} finally {
    $zip.Dispose()
}

Write-Host "[5/5] Zipaligning and signing APK..."
& "$bt\zipalign.exe" -p -f 4 "$build\unaligned.apk" "$build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

$keystore = "$proj\debug.keystore"
if (-not (Test-Path $keystore)) {
    & "$jdkBin\keytool.exe" -genkeypair -v -keystore $keystore -storepass android -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US" | Out-Null
}

$outApk = "$build\WearShufflePlayer.apk"
& "$bt\apksigner.bat" sign --ks $keystore --ks-pass pass:android --key-pass pass:android --out $outApk "$build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }
& "$bt\apksigner.bat" verify --print-certs $outApk
Write-Host "Built APK: $outApk"
