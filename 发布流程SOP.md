# WFly GitHub Actions 发布流程 SOP

> 适用：WFly 微信全能体验增强模块（基于 OKK 开源二改，包名 `io.github.wfly`；仅发布到当前 GitHub 仓库 `Snow0xcc/WFly`，不发布任何第三方收录仓）
> 整理时间：2026-11-27（最近更新：2026-12-19）
> 本文件不含明文凭据；keystore 密码只保存在本地被 `.gitignore` 忽略的 `keystore.properties` 和 GitHub Secrets 中。

---

## 0. 仓库与流水线分工

| 工作流 | 触发条件 | 作用 |
|---|---|---|
| `.github/workflows/build.yml` | push `main` / 手动 | Debug 编译验证，不读取签名 Secrets |
| `.github/workflows/release.yml` | 推送 `v*` 标签 | 正式签名、校验两个风味（`api100` / `api102`）、在当前仓库创建 GitHub Release |

**数据流**：本地提交并推送到 `main` → 推送 `v<versionName>` 标签 → GitHub Actions 在 Runner 内解码 keystore 并正式签名 → 校验版本、包名和证书指纹 → 在当前仓库自动发布 Release。

---

## 1. 版本号与 tag 规则

| 项 | 位置 | 当前值 |
|---|---|---|
| versionCode | `app/build.gradle.kts` → `defaultConfig.versionCode` | `47` |
| versionName | 同上 → `versionName` | `1.2.91` |
| GitHub Release tag | 当前仓库 | `v1.2.91`（= `v` + VersionName） |

**每次发版必须同时递增 versionCode 和 versionName，并创建全新的 tag；旧 tag 不得复用。**

> ⚠️ 发布前用以下命令确认代码版本与 tag 一致：
> `grep 'versionCode =' app/build.gradle.kts && grep 'versionName =' app/build.gradle.kts`
>
> **双风味 API 注意**（`xposedApi` flavor dimension，同一 versionCode/versionName）：
> - `api100`：`module.prop` 为 `minApiVersion=100` / `targetApiVersion=100`，无热重载；适用于 LSPosed 1.9.x。
> - `api102`：`module.prop` 为 `minApiVersion=102` / `targetApiVersion=102`，且 `autoHotReload=true`；适用于 LSPosed 2.0.3+ / Vector 2.2+。
> - 两个风味的入口与 Xposed 兼容层分别位于 `loader/src/<flavor>`、`core/src/<flavor>`；`xposed-api100` 模块仅为 API 100 编译期 stub，不得打包进 APK。
> - **Native 隐藏层**：`core/src/main/cpp/wfly_hide.cpp` 通过 ShadowHook `2.0.1` 生成 `libwflyhide.so`（arm64-v8a + armeabi-v7a），由 `NativeHider` 按 `native_hide_enabled` 开关加载，拦截系统属性（ADB/USB/调试）与 root 路径探测。

---

## 2. 发布前检查

- [ ] 源码已提交并推送到 `Snow0xcc/WFly` 的 `main` 分支
- [ ] `app/build.gradle.kts` 的 `namespace` / `applicationId` = `io.github.wfly`
- [ ] `java_init.list` 入口类名为 `io.github.wfly.loader.ModernHookEntry`
- [ ] README 的“开源二改版”声明与 upstream 归属说明仍在
- [ ] README 适配口径与 `WeChatVersion.PRIMARY_RANGE_LABEL` 一致（微信 8.0.69–8.0.80，当前验证 8.0.80）
- [ ] 双风味资源齐全：`app/src/api100/resources/META-INF/xposed/{module.prop,java_init.list}`（API 100 / `Api100HookEntry`）与 `app/src/api102/...`（API 102 / `ModernHookEntry`）
- [ ] Native 构建环境已安装 NDK `29.0.14206865` / CMake `3.31.6`；`libwflyhide.so` 与 `libshadowhook.so` 同时包含 arm64-v8a / armeabi-v7a
- [ ] 未将任何 keystore / 密码 / Token 提交到仓库
- [ ] `WFLY_KEYSTORE_BASE64` / `WFLY_STORE_PASSWORD` / `WFLY_KEY_ALIAS` / `WFLY_KEY_PASSWORD` 已配置到 `release` Environment
- [ ] 本地 `release-wfly.keystore` 已有离线备份；丢失后无法对同包名覆盖升级

---

## 3. GitHub 签名配置

签名密钥位于本机 `release-wfly.keystore`（被 `.gitignore` 的 `*.keystore` 规则忽略），本地密码记录在 `keystore.properties`（同样被忽略）。**不要提交、上传或打印这两个文件的内容。**

当前仓库只需要配置以下 Secrets，建议全部放在 GitHub Environment `release` 下：

| Secret | 内容 |
|---|---|
| `WFLY_KEYSTORE_BASE64` | `release-wfly.keystore` 文件的 Base64（单行） |
| `WFLY_STORE_PASSWORD` | keystore 密码 |
| `WFLY_KEY_ALIAS` | key alias，当前为 `wfly` |
| `WFLY_KEY_PASSWORD` | key 密码 |

`WFLY_EXPECTED_SHA256` 不需要手工维护，workflow 会用 `keytool` 从 keystore 现场提取并注入；这样可以避免证书指纹与 keystore 漂移。

创建环境并写入 Secrets（在本机终端执行，不要把密码粘贴到聊天或提交到仓库）：

```bash
gh api --method PUT repos/Snow0xcc/WFly/environments/release

base64 < release-wfly.keystore | tr -d '\n' | \
  gh secret set WFLY_KEYSTORE_BASE64 -R Snow0xcc/WFly -e release
gh secret set WFLY_STORE_PASSWORD -R Snow0xcc/WFly -e release
gh secret set WFLY_KEY_ALIAS -R Snow0xcc/WFly -e release --body "wfly"
gh secret set WFLY_KEY_PASSWORD -R Snow0xcc/WFly -e release
```

交互式粘贴密码的命令不要加 `--body`，避免密码进入 shell 历史；无交互时可用 `gh secret set --env-file` 导入被忽略的本地文件，用完立即删除该文件。

---

## 4. 本地正式编译（备用）

GitHub Actions 是正式发布主路径。需要本地排查时，同步设置环境变量后执行：

```powershell
$env:WFLY_STORE_FILE = "C:\path\to\release-wfly.keystore"
$env:WFLY_STORE_PASSWORD = "<从 keystore.properties 读取>"
$env:WFLY_KEY_ALIAS = "wfly"
$env:WFLY_KEY_PASSWORD = "<从 keystore.properties 读取>"

# 从 keystore 提取 SHA-256，LegitCheck 使用
$env:WFLY_EXPECTED_SHA256 = (keytool -list -v -keystore $env:WFLY_STORE_FILE `
  -storepass $env:WFLY_STORE_PASSWORD -alias $env:WFLY_KEY_ALIAS |
  Select-String "SHA256:" | Select-Object -First 1).Line -replace '.*SHA256:\s*', '' -replace ':', ''

gradle :app:assembleRelease -x lintVitalRelease -x lintVitalAnalyzeRelease
```

- `wfly.allowCustomSignature` 必须保持 `false`；正式签名包不得关闭证书校验。
- Release 构建要求 `WFLY_STORE_FILE` / `WFLY_STORE_PASSWORD` / `WFLY_KEY_ALIAS` / `WFLY_KEY_PASSWORD` 齐全，缺少时 Gradle 配置阶段直接失败。
- 通过 `WFLY_EXPECTED_SHA256` 注入正式证书指纹，否则 `LegitCheck` 会失去防重签能力。
- 仓库未附带 `gradle-wrapper.jar`；使用系统 Gradle 9.6.1 或补全 wrapper jar。

---

## 5. 云端流水线发布

确认 `main` 已推送且工作区干净后，创建并推送版本标签：

```bash
git tag -a v1.2.91 -m "WFly 1.2.91"
git push origin v1.2.91

# 查看流水线
gh run list -R Snow0xcc/WFly --workflow release.yml
gh run watch -R Snow0xcc/WFly
```

`.github/workflows/release.yml` 会自动完成：

1. 校验 tag `v<versionName>` 与 `app/build.gradle.kts` 的 `versionName` 一致；
2. 从 `WFLY_KEYSTORE_BASE64` 解码临时 keystore（仅存在于 Runner 临时目录）；
3. 用 `keytool` 提取证书 SHA-256，写入 `WFLY_EXPECTED_SHA256` 注入构建；
4. 执行 `gradle :app:assembleApi100Release :app:assembleApi102Release -x lintVitalRelease -x lintVitalAnalyzeRelease`；
5. 对两个风味分别用 `apksigner` 验证签名证书指纹，用 `aapt` 验证包名、versionName、versionCode，并校验 `META-INF/xposed/module.prop` 的 min/target API 与风味一致；
6. 生成 `WFly-<versionName>-release-api100.apk` / `WFly-<versionName>-release-api102.apk` 及各自 `.sha256`；
7. 在当前仓库创建 GitHub Release（附两个风味的 APK、SHA-256 与证书指纹）。

GitHub Release **发布后不可修改**（tag、资产、正文均不可变）；如需修复只能递增版本并使用全新 tag。

---

## 6. 发布后核验

```bash
gh release view v1.2.91 -R Snow0xcc/WFly
gh run view -R Snow0xcc/WFly --log
```

下载 Release 附件后核验：

```bash
apksigner verify --verbose --print-certs WFly-1.2.91-release-api102.apk
sha256sum -c WFly-1.2.91-release-api102.apk.sha256
apksigner verify --verbose --print-certs WFly-1.2.91-release-api100.apk
sha256sum -c WFly-1.2.91-release-api100.apk.sha256
```

确认证书 SHA-256 与 Release 说明、`keystore.properties` 中记录一致；任何版本号、包名或证书指纹不一致都不能对外发布。

---

## 7. 红线与排障

| 项 | 说明 |
|---|---|
| Secrets 隔离 | 签名 Secrets 只配置在 `release` Environment；Release workflow 只由 `v*` tag 触发，不用于普通 PR |
| keystore 备份 | `release-wfly.keystore` 与密码必须离线备份；丢失后无法对 `io.github.wfly` 做覆盖升级 |
| 禁止泄露 | 不提交 `*.keystore`、`*.jks`、`keystore.properties`；不在日志或文档中写明文密码/Token |
| 禁止自定义放行 | `gradle.properties` 中 `wfly.allowCustomSignature=false`，不得为正式发布包改成 `true` |
| tag 不可复用 | 发布后的 Release/tag 不可修改；下一次发版先递增 `versionCode` / `versionName` |
| 编译环境 | 云端使用 JDK 17 + Android platform `android-37`（由 `android-37.2` 解压）+ build-tools `37.0.0` + NDK `29.0.14206865` + CMake `3.31.6` + Gradle 9.6.1 |
| Native 隐藏层 | `core/src/main/cpp/wfly_hide.cpp` 通过 ShadowHook `com.bytedance.android:shadowhook:2.0.1` 拦截 `__system_property_get` / `__system_property_read_callback` 及 libc 文件探测接口；构造失败必须放行（fail-open），配置开关 `native_hide_enabled` 默认开启，关闭或安装后需重启微信生效 |
| 风味选择 | `api100` 面向 LSPosed 1.9.x（libxposed API 100）；`api102` 面向 LSPosed 2.0.3+ / Vector 2.2+（API 102）。LSPosed 2.x 已移除对 API 100 的支持，低版本用户必须使用 `api100` 包；2.x 用户必须使用 `api102` 包 |
| API 100 Hooker | 框架按类反射查找 `@XposedHooker` 的 `public static` `@BeforeInvocation` / `@AfterInvocation` 方法；`LegacyHooker100` 与其内部类已被 ProGuard keep，禁止重命名或删除注解 |
| 公共目录 | 公共配置目录为 `/storage/emulated/0/Android/media/com.tencent.mm/WFly`；WFly 不读取也不自动迁移旧 `OKK` / `AChat` 目录 |
