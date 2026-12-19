# WFly 发版打包：固定 assembleRelease（R8 压缩混淆 + 资源裁剪）
# 产物命名规范：WFly-{versionName}.apk，同时生成 WFly-latest.apk
# 用法:
#   powershell -File pack.ps1              # 仅构建（默认不安装）
#   powershell -File pack.ps1 -Install     # 构建后 adb 安装并强停微信
param(
    [switch]$Install,
    # 不升版本号时用于区分修 bug 包：WFly-1.2.88-fix-grouptab.apk
    [string]$Tag = ""
)

$ErrorActionPreference = "Stop"
$Root = $PSScriptRoot
$OutDir = Join-Path (Split-Path $Root -Parent) "APK"
if (-not (Test-Path $OutDir)) {
    New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
}

# 缺少任一签名环境变量则终止：绝不产出 unsigned release 冒充正式包
$required = @("WFLY_STORE_FILE", "WFLY_STORE_PASSWORD", "WFLY_KEY_ALIAS", "WFLY_KEY_PASSWORD")
$missing = $required | Where-Object { [string]::IsNullOrWhiteSpace([System.Environment]::GetEnvironmentVariable($_)) }
if ($missing) {
    throw "release 签名环境变量缺失: $($missing -join ', ')。请先设置后再打包。"
}

# ── 自动注入正式证书指纹 ────────────────────────────────────────
# 优先用外部显式给的 WFLY_EXPECTED_SHA256；否则从 keystore 现场提取，
# 保证「LegitCheck 期望指纹」永远等于「实际签名证书」，不会再和 keystore 漂移。
if (-not $env:WFLY_EXPECTED_SHA256) {
    $keytool = $null
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\keytool.exe"))) {
        $keytool = Join-Path $env:JAVA_HOME "bin\keytool.exe"
    } else {
        $kt = Get-Command keytool -ErrorAction SilentlyContinue
        if ($kt) { $keytool = $kt.Source }
    }
    if (-not $keytool) {
        throw "未找到 keytool，无法自动提取证书指纹。请设置 JAVA_HOME，或手动设置 WFLY_EXPECTED_SHA256。"
    }
    $storePath = $env:WFLY_STORE_FILE
    if (-not (Test-Path $storePath)) { $storePath = Join-Path $Root $env:WFLY_STORE_FILE }
    $ktOut = & $keytool -list -v -keystore $storePath -storepass $env:WFLY_STORE_PASSWORD -alias $env:WFLY_KEY_ALIAS 2>&1
    $fpLine = ($ktOut | Select-String "SHA256:" | Select-Object -First 1).Line
    if (-not $fpLine -or $fpLine -notmatch "SHA256:\s*([0-9A-Fa-f:]+)") {
        throw "无法从 keystore 解析 SHA256 指纹，请检查 keystore / 密码 / alias。"
    }
    $env:WFLY_EXPECTED_SHA256 = $Matches[1].Replace(":", "").ToUpperInvariant()
    Write-Host "==> injected WFLY_EXPECTED_SHA256 from keystore: $($env:WFLY_EXPECTED_SHA256)"
}

Push-Location $Root
try {
    # 优先系统 gradle；仓库未附带 gradle-wrapper.jar
    $gradleCmd = Get-Command gradle -ErrorAction SilentlyContinue
    if (-not $gradleCmd) {
        $wrapperJar = Join-Path $Root "gradle\wrapper\gradle-wrapper.jar"
        if (-not (Test-Path $wrapperJar)) {
            throw "未找到 gradle-wrapper.jar，且系统 PATH 无 gradle。请安装 Gradle 9.6.1 或补全 wrapper jar。"
        }
        $gradleCmd = Get-Command ".\gradlew.bat" -ErrorAction SilentlyContinue
    }
    Write-Host "==> assembleApi100Release + assembleApi102Release (minify + shrink + obfuscate)"
    & $gradleCmd.Source :app:assembleApi100Release :app:assembleApi102Release -x lintVitalRelease -x lintVitalAnalyzeRelease --no-daemon
    if ($LASTEXITCODE -ne 0) {
        throw "assembleRelease failed: $LASTEXITCODE"
    }

    $flavors = @("api100", "api102")
    $apks = @{}
    foreach ($f in $flavors) {
        $dir = Join-Path $Root "app\build\outputs\apk\$f\release"
        $p = Join-Path $dir "app-$f-release.apk"
        if (-not (Test-Path $p)) {
            $p = Get-ChildItem $dir -Filter "*.apk" -ErrorAction SilentlyContinue |
                Select-Object -First 1 -ExpandProperty FullName
        }
        if (-not $p -or -not (Test-Path $p)) {
            throw "release apk not found for $f"
        }
        $apks[$f] = $p
    }
    $apk = $apks["api102"]

    # 从 SDK 解析 aapt（不再硬编码作者本机路径）
    $sdk = $env:ANDROID_HOME
    if (-not $sdk) { $sdk = $env:ANDROID_SDK_ROOT }
    if (-not $sdk) { $sdk = $env:ANDROID_SDK_HOME }
    if (-not $sdk -and (Test-Path "C:\Android")) { $sdk = "C:\Android" }
    $aapt = if ($sdk) {
        Get-ChildItem (Join-Path $sdk "build-tools") -Recurse -Filter "aapt.exe" -ErrorAction SilentlyContinue |
            Sort-Object FullName -Descending | Select-Object -First 1 -ExpandProperty FullName
    } else { $null }
    if (-not $aapt) {
        $cmd = Get-Command aapt -ErrorAction SilentlyContinue
        if ($cmd) { $aapt = $cmd.Source }
    }
    if (-not $aapt) { throw "未找到 aapt，请设置 ANDROID_HOME 或将 aapt 加入 PATH" }

    $tmpApk = Join-Path $env:TEMP "_wfly_badging.apk"
    Copy-Item $apk $tmpApk -Force
    $line = (& $aapt dump badging $tmpApk 2>$null | Select-String "package:.*versionName='([^']+)'" | Select-Object -First 1).Line
    Remove-Item $tmpApk -Force -ErrorAction SilentlyContinue
    if ($line -notmatch "versionName='([^']+)'") { throw "无法从 APK 解析 versionName，拒绝生成无名包" }
    $verName = $Matches[1]

    # apksigner 校验签名指纹（如可用），防止错签名包流出
    $apksigner = if ($sdk) {
        Get-ChildItem (Join-Path $sdk "build-tools") -Recurse -Filter "apksigner.bat" -ErrorAction SilentlyContinue |
            Sort-Object FullName -Descending | Select-Object -First 1 -ExpandProperty FullName
    } else { $null }
    if ($apksigner) {
        foreach ($f in $flavors) {
            Write-Host "==> verifying $f APK signature"
            & $apksigner verify --verbose $apks[$f]
            if ($LASTEXITCODE -ne 0) { throw "$f apksigner 校验失败，终止打包" }
        }
    }

    $suffix = if ([string]::IsNullOrWhiteSpace($Tag)) { "" } else { "-$($Tag.Trim('-'))" }
    foreach ($f in $flavors) {
        $named = Join-Path $OutDir "WFly-$verName-$f$suffix.apk"
        $latest = Join-Path $OutDir "WFly-latest-$f.apk"
        Copy-Item $apks[$f] $latest -Force
        Copy-Item $apks[$f] $named -Force
        $len = (Get-Item $named).Length
        Write-Host "OK  $named"
        Write-Host "    size = $([math]::Round($len/1MB, 2)) MB"
        Write-Host "    also -> $(Split-Path $latest -Leaf)"
    }

    # 默认不安装；必须显式 -Install
    if ($Install) {
        $adb = Get-Command adb -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source
        if (-not $adb -and $sdk) {
            $adbCandidate = Join-Path $sdk "platform-tools\adb.exe"
            if (Test-Path $adbCandidate) { $adb = $adbCandidate }
        }
        if (-not $adb) { throw "未找到 adb，请安装 platform-tools 或加入 PATH" }
        # LSPosed 1.9.x 使用 api100；2.0.3+ / Vector 2.2+ 使用 api102
        $installFlavor = "api102"
        $lspVer = (& $adb shell "dumpsys package org.lsposed.manager | grep versionName" 2>$null | Select-Object -First 1)
        if ($lspVer -match "versionName=1\.9\.") { $installFlavor = "api100" }
        $installApk = $apks[$installFlavor]
        Write-Host "==> installing $installFlavor to device via $adb ..."
        & $adb install -r $installApk
        if ($LASTEXITCODE -ne 0) { throw "adb install failed: $LASTEXITCODE" }
        & $adb shell am force-stop com.tencent.mm
        Write-Host "installed + wechat force-stop done."
    }
}
catch {
    Write-Error $_
    exit 1
}
finally {
    Pop-Location
}
