# WFly 定制版一键构建（6 项消息保护功能 · 微信 8.0.80）
# 与仓库自带 pack.ps1 的区别：自动探测 Android SDK / adb，不依赖作者本机硬编码路径。
#
# 用法（PowerShell）:
#   .\build-custom.ps1                 # 仅构建
#   .\build-custom.ps1 -Install        # 构建后 adb 安装并强停微信
#   .\build-custom.ps1 -Debug          # 构建 debug 包（较快，便于排查）
# 也可用环境变量提供签名（推荐，生成 release 签名包）:
#   $env:WFLY_STORE_FILE="C:\keys\wfly.jks"
#   $env:WFLY_STORE_PASSWORD="..."
#   $env:WFLY_KEY_ALIAS="wfly"
#   $env:WFLY_KEY_PASSWORD="..."
param(
    [switch]$Install,
    [switch]$Debug
)

$ErrorActionPreference = "Stop"
$Root = $PSScriptRoot
$OutDir = Join-Path $Root "APK-custom"
if (-not (Test-Path $OutDir)) { New-Item -ItemType Directory -Force -Path $OutDir | Out-Null }

# ── 环境预检 ────────────────────────────────────────────────────
$javaCmd = Get-Command java -ErrorAction SilentlyContinue
if (-not $javaCmd) { throw "未找到 java，请安装 JDK 17+ 并加入 PATH" }
$jv = (& java -version 2>&1 | Select-Object -First 1).ToString()
Write-Host "==> Java: $jv"

if (-not $env:ANDROID_HOME -and -not $env:ANDROID_SDK_ROOT) {
    Write-Warning "ANDROID_HOME / ANDROID_SDK_ROOT 未设置，尝试用 ANDROID_SDK_HOME 或常见路径"
}
$sdk = $env:ANDROID_HOME
if (-not $sdk) { $sdk = $env:ANDROID_SDK_ROOT }
if (-not $sdk) { $sdk = $env:ANDROID_SDK_HOME }
if (-not $sdk -and (Test-Path "C:\Android")) { $sdk = "C:\Android" }
if (-not $sdk) { throw "未找到 Android SDK，请设置 ANDROID_HOME 指向 SDK 目录（需 API 37）" }
Write-Host "==> Android SDK: $sdk"

# local.properties（Gradle 需要）
$lp = Join-Path $Root "local.properties"
$sdkPath = $sdk -replace '\\', '/'
"sdk.dir=$sdkPath" | Set-Content -Path $lp -Encoding ascii
Write-Host "==> wrote local.properties"

# ── 自动注入正式证书指纹 ────────────────────────────────────────
if (-not $Debug) {
    $missingSigning = @("WFLY_STORE_FILE", "WFLY_STORE_PASSWORD", "WFLY_KEY_ALIAS", "WFLY_KEY_PASSWORD") |
        Where-Object { [string]::IsNullOrWhiteSpace([Environment]::GetEnvironmentVariable($_)) }
    if ($missingSigning) {
        throw "release 构建缺少签名环境变量: $($missingSigning -join ', ')"
    }
}
# 与 pack.ps1 一致：优先外部显式值，否则从 keystore 现场提取，避免指纹与 keystore 漂移。
if (-not $env:WFLY_EXPECTED_SHA256 -and $env:WFLY_STORE_FILE -and $env:WFLY_STORE_PASSWORD -and $env:WFLY_KEY_ALIAS) {
    $keytool = $null
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\keytool.exe"))) {
        $keytool = Join-Path $env:JAVA_HOME "bin\keytool.exe"
    } else {
        $kt = Get-Command keytool -ErrorAction SilentlyContinue
        if ($kt) { $keytool = $kt.Source }
    }
    if ($keytool) {
        $storePath = $env:WFLY_STORE_FILE
        if (-not (Test-Path $storePath)) { $storePath = Join-Path $Root $env:WFLY_STORE_FILE }
        $ktOut = & $keytool -list -v -keystore $storePath -storepass $env:WFLY_STORE_PASSWORD -alias $env:WFLY_KEY_ALIAS 2>&1
        $fpLine = ($ktOut | Select-String "SHA256:" | Select-Object -First 1).Line
        if ($fpLine -and $fpLine -match "SHA256:\s*([0-9A-Fa-f:]+)") {
            $env:WFLY_EXPECTED_SHA256 = $Matches[1].Replace(":", "").ToUpperInvariant()
            Write-Host "==> injected WFLY_EXPECTED_SHA256 from keystore: $($env:WFLY_EXPECTED_SHA256)"
        }
    }
}

Push-Location $Root
try {
    if ($Debug) {
        $task = ":app:assembleApi100Debug :app:assembleApi102Debug"
        $buildType = "debug"
    } else {
        $task = ":app:assembleApi100Release :app:assembleApi102Release -x lintVitalRelease -x lintVitalAnalyzeRelease"
        $buildType = "release"
    }

    # 优先用系统 gradle（CI 与本机安装均走此路径）；仓库未附带 gradle-wrapper.jar，
    # 只有在本机确实存在 wrapper jar 时才回退到 gradlew。
    $gradleCmd = Get-Command gradle -ErrorAction SilentlyContinue
    if ($gradleCmd) {
        Write-Host "==> gradle $task"
        & $gradleCmd.Source $task.Split() --no-daemon
    } else {
        $wrapperJar = Join-Path $Root "gradle\wrapper\gradle-wrapper.jar"
        if (-not (Test-Path $wrapperJar)) {
            throw "未找到 gradle-wrapper.jar，且系统 PATH 无 gradle。请安装 Gradle 9.6.1 或补全 wrapper jar。"
        }
        Write-Host "==> gradlew $task"
        if ($IsWindows -or $env:OS -eq "Windows_NT") {
            & .\gradlew.bat $task.Split()
        } else {
            & .\gradlew $task.Split()
        }
    }
    if ($LASTEXITCODE -ne 0) { throw "Gradle build failed: $LASTEXITCODE" }

    $flavors = @("api100", "api102")
    $apks = @{}
    foreach ($f in $flavors) {
        $dir = Join-Path $Root "app\build\outputs\apk\$f\$buildType"
        $p = Join-Path $dir "app-$f-$buildType.apk"
        if (-not (Test-Path $p)) {
            $p = Get-ChildItem $dir -Filter "*.apk" -ErrorAction SilentlyContinue |
                Select-Object -First 1 -ExpandProperty FullName
        }
        if (-not $p -or -not (Test-Path $p)) { throw "apk not found for $f ($buildType)" }
        $apks[$f] = $p
    }

    $stamp = Get-Date -Format "yyyyMMdd-HHmm"
    $flavor = if ($Debug) { "debug" } else { "release" }
    foreach ($f in $flavors) {
        $named = Join-Path $OutDir "WFly-Custom-6Features-$flavor-$f-$stamp.apk"
        Copy-Item $apks[$f] $named -Force
        $len = (Get-Item $named).Length
        Write-Host "OK  $named"
        Write-Host "    size = $([math]::Round($len/1MB, 2)) MB"
    }

    if ($Install) {
        $adb = Get-Command adb -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source
        if (-not $adb -and (Test-Path "$sdk\platform-tools\adb.exe")) { $adb = "$sdk\platform-tools\adb.exe" }
        if (-not $adb) { throw "未找到 adb，请安装 platform-tools 或加入 PATH" }
        # LSPosed 1.9.x 使用 api100；2.0.3+ / Vector 2.2+ 使用 api102
        $installFlavor = "api102"
        $lspVer = (& $adb shell "dumpsys package org.lsposed.manager | grep versionName" 2>$null | Select-Object -First 1)
        if ($lspVer -match "versionName=1\.9\.") { $installFlavor = "api100" }
        $installApk = $apks[$installFlavor]
        Write-Host "==> adb install -r ($installFlavor)"
        & $adb install -r $installApk
        if ($LASTEXITCODE -ne 0) { throw "adb install failed: $LASTEXITCODE" }
        & $adb shell am force-stop com.tencent.mm
        Write-Host "installed + 微信已强停，请重新打开微信使模块生效。"
    }
}
catch {
    Write-Error $_
    exit 1
}
finally {
    Pop-Location
}
