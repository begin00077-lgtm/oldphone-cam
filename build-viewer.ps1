# 构建观看端 APK
# 用法：powershell -NoProfile -ExecutionPolicy Bypass -File build-viewer.ps1
param(
    [string]$Project = 'F:\DeepSeekHarness\default-workspace\oldphone-cam'
)
$ErrorActionPreference = 'Stop'

$tools = 'F:\DeepSeekHarness\default-workspace\tools'
$jdk = "$tools\jdk"
$aapt2 = "$tools\build-tools\android-14\aapt2.exe"
$d8bat = "$tools\build-tools\android-14\d8.bat"
$zipalign = "$tools\build-tools\android-14\zipalign.exe"
$apksignerJar = "$tools\build-tools\android-14\lib\apksigner.jar"
$androidJar = "$tools\platform\android-34\android.jar"
$javaExe = "$jdk\bin\java.exe"
$javacExe = "$jdk\bin\javac.exe"
$env:JAVA_HOME = $jdk
$env:Path = "$jdk\bin;$env:Path"

$src = Join-Path $Project 'viewer-src'
$res = Join-Path $Project 'viewer-res'
$libs = Join-Path $Project 'viewer-libs'
$manifest = Join-Path $Project 'viewer\AndroidManifest.xml'
$out = Join-Path $Project 'build\viewer'
$gen = Join-Path $out 'gen'
$classes = Join-Path $out 'classes'
$dex = Join-Path $out 'dex'
$aarOut = Join-Path $out 'aar'

foreach ($d in @($gen, $classes, $dex, $aarOut)) {
    if (Test-Path $d) { Remove-Item $d -Recurse -Force }
    New-Item -ItemType Directory -Force -Path $d | Out-Null
}

Write-Host '[1/6] aapt2 compile ...'
$resDir = Join-Path $out 'res_compiled'
if (Test-Path $resDir) { Remove-Item $resDir -Recurse -Force }
New-Item -ItemType Directory -Force -Path $resDir | Out-Null
$resItems = Get-ChildItem $res -Recurse -File -ErrorAction SilentlyContinue
if ($resItems) {
    & $aapt2 compile --dir $res -o $resDir
    if ($LASTEXITCODE -ne 0) { throw "aapt2 compile 失败" }
}

Write-Host '[2/6] aapt2 link ...'
$unapk = Join-Path $out 'resources.apk'
$linkArgs = @(
    'link', '-o', $unapk, '-I', $androidJar,
    '--manifest', $manifest, '--java', $gen,
    '--min-sdk-version', '24', '--target-sdk-version', '24',
    '--version-code', '1', '--version-name', '1.0.0',
    '--auto-add-overlay'
)
$compileFiles = Get-ChildItem $resDir -Filter '*.flat' -Recurse -ErrorAction SilentlyContinue | ForEach-Object { $_.FullName }
if ($compileFiles) { $linkArgs += $compileFiles }
& $aapt2 @linkArgs
if ($LASTEXITCODE -ne 0) { throw "aapt2 link 失败" }

Write-Host '[3/6] 解包 AAR ...'
$aarJars = @(); $nativeLibs = @()
$idx = 0
foreach ($aar in Get-ChildItem $libs -Filter '*.aar') {
    $idx++
    $dest = Join-Path $aarOut "aar$idx"
    New-Item -ItemType Directory -Force -Path $dest | Out-Null
    $zip = Join-Path $aarOut "aar$idx.zip"
    Copy-Item $aar.FullName $zip -Force
    Expand-Archive -Path $zip -DestinationPath $dest -Force
    $cj = Join-Path $dest 'classes.jar'
    if (Test-Path $cj) { $aarJars += $cj }
    $jniDir = Join-Path $dest 'jni'
    if (Test-Path $jniDir) {
        foreach ($abiDir in Get-ChildItem $jniDir -Directory) {
            foreach ($so in Get-ChildItem $abiDir.FullName -Filter '*.so') {
                $nativeLibs += [pscustomobject]@{ abi = $abiDir.Name; path = $so.FullName }
            }
        }
    }
}
Write-Host ("    classes.jar {0} 个，.so {1} 个" -f $aarJars.Count, $nativeLibs.Count)

Write-Host '[4/6] javac ...'
$javaFiles = @()
$javaFiles += Get-ChildItem $src -Filter '*.java' -Recurse | ForEach-Object { $_.FullName }
$javaFiles += Get-ChildItem $gen -Filter '*.java' -Recurse | ForEach-Object { $_.FullName }
$cp = (@($androidJar) + $aarJars) -join ';'
& $javacExe -encoding UTF-8 --release 8 -classpath $cp -d $classes -nowarn @javaFiles
if ($LASTEXITCODE -ne 0) { throw "javac 失败" }

Write-Host '[5/6] d8 ...'
$jarIn = Join-Path $out 'classes.jar'
$staging = Join-Path $out 'cls_stage'
if (Test-Path $staging) { Remove-Item $staging -Recurse -Force }
Copy-Item $classes $staging -Recurse
Push-Location $staging; & "$jdk\bin\jar.exe" cf $jarIn .; Pop-Location
$d8Inputs = @($jarIn) + $aarJars
& $d8bat --min-api 24 --output $dex @d8Inputs --lib $androidJar
if ($LASTEXITCODE -ne 0) { throw "d8 失败" }

Write-Host '[6/6] 合成 + 签名 ...'
$unsigned = Join-Path $out 'viewer-unsigned.apk'
Copy-Item $unapk $unsigned -Force
Push-Location $dex; & "$jdk\bin\jar.exe" uf $unsigned classes.dex; Pop-Location
foreach ($nl in $nativeLibs) {
    $tmpStage = Join-Path $out 'libstage'
    if (Test-Path $tmpStage) { Remove-Item $tmpStage -Recurse -Force }
    $libdir = Join-Path $tmpStage ("lib\" + $nl.abi)
    New-Item -ItemType Directory -Force -Path $libdir | Out-Null
    Copy-Item $nl.path $libdir -Force
    Push-Location $tmpStage
    & "$jdk\bin\jar.exe" uf $unsigned ("lib/" + $nl.abi + "/" + (Split-Path $nl.path -Leaf))
    Pop-Location
}
$aligned = Join-Path $out 'viewer-aligned.apk'
& $zipalign -f -p 4 $unsigned $aligned
if ($LASTEXITCODE -ne 0) { throw "zipalign 失败" }

$keystore = Join-Path $Project 'signing\debug.jks'
$final = Join-Path $out 'oldphonecam-viewer.apk'
& $javaExe -jar $apksignerJar sign --ks $keystore --ks-key-alias debug `
    --ks-pass 'pass:androiddebug' --key-pass 'pass:androiddebug' `
    --min-sdk-version 24 --out $final $aligned
if ($LASTEXITCODE -ne 0) { throw "签名失败" }
& $javaExe -jar $apksignerJar verify --min-sdk-version 24 $final | Out-Null
Write-Host ''
Write-Host "构建成功 -> $final"
Write-Host ("大小: {0:N1} MB" -f ((Get-Item $final).Length / 1MB))
