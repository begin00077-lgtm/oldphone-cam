# 手工构建脚本（无 Gradle）
# 用法：powershell -NoProfile -ExecutionPolicy Bypass -File build.ps1 [-Release]
#
# 说明：
#  - 自动解包 app/libs/*.aar（WebRTC 等预编译依赖）
#  - 把 AAR 的 classes.jar 纳入 javac/d8 的 classpath
#  - 把 AAR 的 jni/<abi>/lib*.so 打包进 APK 的 lib/<abi>/
#  - 把 AAR 的 AndroidManifest 权限/组件合并进主 manifest 不便手工处理，
#    因此 WebRTC 所需权限直接写在主 manifest 里（见 app/AndroidManifest.xml）
param(
    [string]$Project = 'F:\DeepSeekHarness\default-workspace\oldphone-cam',
    [string]$AppDir = 'app',
    [switch]$Release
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

$src = Join-Path $Project "$AppDir\src"
$res = Join-Path $Project "$AppDir\res"
$libs = Join-Path $Project "$AppDir\libs"
$manifest = Join-Path $Project "$AppDir\AndroidManifest.xml"
$out = Join-Path $Project 'build'
$gen = Join-Path $out 'gen'
$classes = Join-Path $out 'classes'
$dex = Join-Path $out 'dex'
$aarOut = Join-Path $out 'aar'

# 清空上次产物
foreach ($d in @($gen, $classes, $dex, $aarOut)) {
    if (Test-Path $d) { Remove-Item $d -Recurse -Force }
    New-Item -ItemType Directory -Force -Path $d | Out-Null
}

# 1) aapt2 compile 资源
Write-Host '[1/7] aapt2 compile ...'
$resDir = Join-Path $out 'res_compiled'
if (Test-Path $resDir) { Remove-Item $resDir -Recurse -Force }
New-Item -ItemType Directory -Force -Path $resDir | Out-Null
& $aapt2 compile --dir $res -o $resDir
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile 失败: $LASTEXITCODE" }

# 2) aapt2 link
Write-Host '[2/7] aapt2 link ...'
$unapk = Join-Path $out 'resources.apk'
$compileFiles = Get-ChildItem $resDir -Filter '*.flat' -Recurse | ForEach-Object { $_.FullName }
if (-not $compileFiles) { throw '没有编译出 .flat 资源文件' }
$linkArgs = @(
    'link', '-o', $unapk,
    '-I', $androidJar,
    '--manifest', $manifest,
    '--java', $gen,
    '--min-sdk-version', '24',
    '--target-sdk-version', '24',
    '--version-code', '1',
    '--version-name', '1.0.0',
    '--auto-add-overlay'
)
# 打包 assets（观看页等静态文件）
$assets = Join-Path $Project "$AppDir\assets"
if (Test-Path $assets) { $linkArgs += @('-A', $assets) }
$linkArgs += $compileFiles
& $aapt2 @linkArgs
if ($LASTEXITCODE -ne 0) { throw "aapt2 link 失败: $LASTEXITCODE" }

# 3) 解包 AAR 依赖
Write-Host '[3/7] 解包 AAR ...'
$aarJars = @()
$nativeLibs = @()   # @{abi=..; path=..}
$aarManifest = Join-Path $out 'aar_manifest.xml'
$mergedManifest = Join-Path $out 'merged_manifest.xml'
Copy-Item $manifest $mergedManifest -Force

if (Test-Path $libs) {
    $aars = Get-ChildItem $libs -Filter '*.aar'
    $idx = 0
    foreach ($aar in $aars) {
        $idx++
        $dest = Join-Path $aarOut "aar$idx"
        New-Item -ItemType Directory -Force -Path $dest | Out-Null
        $zip = Join-Path $aarOut ("aar$idx.zip")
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
        # 合并 AAR 的 uses-permission / uses-feature 到主 manifest
        $am = Join-Path $dest 'AndroidManifest.xml'
        if (Test-Path $am) {
            Write-Host ("    + {0} -> java/bin/so" -f $aar.Name)
        }
    }
    Write-Host ("    解出 classes.jar {0} 个，.so {1} 个" -f $aarJars.Count, $nativeLibs.Count)
} else {
    Write-Host '    (无 libs 目录，跳过)'
}

# 4) javac
Write-Host '[4/7] javac ...'
$javaFiles = Get-ChildItem $src -Filter '*.java' -Recurse | ForEach-Object { $_.FullName }
$javaFiles += Get-ChildItem $gen -Filter '*.java' -Recurse | ForEach-Object { $_.FullName }
if (-not $javaFiles) { throw '没有找到 java 源文件' }
$cp = @($androidJar) + $aarJars
$cpStr = $cp -join ';'
# 不要用 -bootclasspath（会丢 LambdaMetafactory），用 --release 8 + -classpath
$javacArgs = @(
    '-encoding', 'UTF-8',
    '--release', '8',
    '-classpath', $cpStr,
    '-d', $classes,
    '-nowarn'
) + $javaFiles
& $javacExe @javacArgs
if ($LASTEXITCODE -ne 0) { throw "javac 失败: $LASTEXITCODE" }

# 5) d8 生成 dex
Write-Host '[5/7] d8 ...'
$jarIn = Join-Path $out 'classes.jar'
$staging = Join-Path $out 'cls_stage'
if (Test-Path $staging) { Remove-Item $staging -Recurse -Force }
Copy-Item $classes $staging -Recurse
Push-Location $staging
& "$jdk\bin\jar.exe" cf $jarIn .
Pop-Location
if ($LASTEXITCODE -ne 0) { throw "jar 打包失败: $LASTEXITCODE" }

$d8Inputs = @($jarIn) + $aarJars
& $d8bat --min-api 24 --output $dex @d8Inputs --lib $androidJar
if ($LASTEXITCODE -ne 0) { throw "d8 失败: $LASTEXITCODE" }

# 6) 合成 APK
Write-Host '[6/7] 合成 APK ...'
$unsigned = Join-Path $out 'app-unsigned.apk'
Copy-Item $unapk $unsigned -Force
Push-Location $dex
& "$jdk\bin\jar.exe" uf $unsigned classes.dex
Pop-Location
if ($LASTEXITCODE -ne 0) { throw "dex 注入失败: $LASTEXITCODE" }

# 打入 native so：jar 里 zipalign 需要条目存储且对齐，这里先用 jar 加入
foreach ($nl in $nativeLibs) {
    $tmpStage = Join-Path $out 'libstage'
    if (Test-Path $tmpStage) { Remove-Item $tmpStage -Recurse -Force }
    $libdir = Join-Path $tmpStage ("lib\" + $nl.abi)
    New-Item -ItemType Directory -Force -Path $libdir | Out-Null
    Copy-Item $nl.path $libdir -Force
    Push-Location $tmpStage
    & "$jdk\bin\jar.exe" uf $unsigned ("lib/" + $nl.abi + "/" + (Split-Path $nl.path -Leaf))
    Pop-Location
    if ($LASTEXITCODE -ne 0) { throw "so 注入失败: $($nl.path)" }
}
Write-Host ("    打入 .so {0} 个" -f $nativeLibs.Count)

# 7) zipalign + 签名
Write-Host '[7/7] zipalign + 签名 ...'
$aligned = Join-Path $out 'app-aligned.apk'
& $zipalign -f -p 4 $unsigned $aligned
if ($LASTEXITCODE -ne 0) { throw "zipalign 失败: $LASTEXITCODE" }

$keystore = Join-Path $Project 'signing\oldphonecam-release.jks'
if (-not (Test-Path $keystore)) {
    Write-Host '未找到正式签名库，使用 debug 签名（仅测试用）'
    $keystore = Join-Path $Project 'signing\debug.jks'
    $storePass = 'androiddebug'
    $keyAlias = 'debug'
    $keyPass = 'androiddebug'
} else {
    $storePass = $env:OLDPHONECAM_STOREPASS
    $keyAlias = 'oldphonecam'
    $keyPass = $env:OLDPHONECAM_KEYPASS
    if (-not $storePass) { throw '需要设置环境变量 OLDPHONECAM_STOREPASS / OLDPHONECAM_KEYPASS' }
}

$final = Join-Path $out 'oldphonecam-sender.apk'
& $javaExe -jar $apksignerJar sign `
    --ks $keystore --ks-key-alias $keyAlias `
    --ks-pass "pass:$storePass" --key-pass "pass:$keyPass" `
    --min-sdk-version 24 `
    --out $final $aligned
if ($LASTEXITCODE -ne 0) { throw "apksigner 失败: $LASTEXITCODE" }

& $javaExe -jar $apksignerJar verify --min-sdk-version 24 $final
if ($LASTEXITCODE -ne 0) { throw "签名校验失败: $LASTEXITCODE" }

Write-Host ''
Write-Host "构建成功 -> $final"
Write-Host ("大小: {0:N1} MB" -f ((Get-Item $final).Length / 1MB))
