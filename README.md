> ## ⚠️ 开源二次修改版（Non-Official Fork）
>
> 本仓库是 **[vip772/OKK](https://github.com/vip772/OKK)** 的**开源二次修改版**（基于 OKK 二改，现更名 **WFly**），由 **lovkem1** 独立维护，与原作者及官方项目**无关联**。
>
> | 项目 | 说明 |
> |---|---|
> | 上游来源 | [vip772/OKK](https://github.com/vip772/OKK)（Apache-2.0 / 以原仓库 LICENSE 为准） |
> | 修改者 | lovkem1（二改维护者） |
> | 本版定位 | 模块名 **WFly**（由 OKK / Lokk 重构更名），包名 `io.github.wfly`。适配微信 8.0.69–8.0.80（当前验证 8.0.80，国服 / Play）；提供 `api100`（LSPosed 1.9.x）与 `api102`（LSPosed 2.0.3+ / Vector 2.2+）双风味安装包；新增朋友圈视频不自动播放、群成员头衔（文字与配色可自定义）；修复朋友圈广告拦截；放行自定义签名、保留上游全部功能 |
> | 发布流程 | 详见 [发布流程SOP.md](发布流程SOP.md) |
>
> 问题与反馈请提本仓库 Issue，**不要**打扰上游作者。

<p align="center">
  <img src="./app/src/main/res/drawable/ic_launcher.png" width="108" height="108" alt="WFly Logo">
</p>

<h1 align="center">WFly</h1>

<p align="center">
  <b>基于 LSPosed / Xposed 的微信全能体验增强模块</b>
</p>

<p align="center">
  提供消息保护 · 聊天增强 · 会话分组 · 界面美化 · 实用工具 · 在线插件扩展
</p>

<p align="center">
  <a href="https://www.android.com/"><img src="https://img.shields.io/badge/Platform-Android-green.svg?style=flat-square&logo=android" alt="Platform"></a>
  <a href="https://github.com/LSPosed/LSPosed"><img src="https://img.shields.io/badge/Framework-LSPosed%20%2F%20libxposed-blue.svg?style=flat-square" alt="Framework"></a>
  <a href="https://kotlinlang.org/"><img src="https://img.shields.io/badge/Language-Kotlin-purple.svg?style=flat-square&logo=kotlin" alt="Language"></a>
  <a href="https://github.com/matsushita-takeo/MIUIX-KMP"><img src="https://img.shields.io/badge/UI-Compose%20%26%20MIUIX-ff69b4.svg?style=flat-square" alt="UI Style"></a>
</p>

<br>

---

<br>

> ⚠️ **免责声明**  
> 本项目仅供 Android 逆向工程、Hook 技术交流与个人本地学习分析使用。请勿用于任何商业用途或违反相关服务协议的行为。

<br>

## ✨ 功能特性

### 🛡️ 消息保护

- **消息防撤回**：支持拦截文本、图片、语音、视频等消息撤回并显式标记
- **朋友圈防删除**：保留好友已删除的朋友圈动态
- **评论防撤回**：朋友圈互动评论删除拦截与记录
- **自身撤回保留**：支持选择性保留自身撤回的消息内容

<br>

### 💬 聊天增强

- **会话气泡主题**：支持自定义聊天气泡样式与双向配色
- **精准时间显示**：支持毫秒级时间与自定义时间格式
- **快捷操作**：支持长按快速引用、重新编辑已发送消息
- **群聊特征增强**：群成员自定义头衔展示、转账实名尾字提示
- **输入统计**：输入框实时字数与行数统计

<br>

### 📁 会话分组与管理

- **首页多 Tab 分组**：支持在微信首页顶部或悬浮栏快速切换分组
- **智能预设分类**：自动归类置顶、单聊、群聊、公众号与服务号
- **自由自定义分组**：自由创建新分组、拖拽排序、批量添加联系人
- **密友模式**：支持对特定好友与群聊进行隐身与伪装保护

<br>

### 🎨 界面美化

- **悬浮底部栏**：Liquid / 毛玻璃风格悬浮导航栏，支持阻尼手势交互
- **全景壁纸透视**：首页与会话列表纯净壁纸透视与半透明卡片渲染
- **圆角定制**：自定义头像圆角半径、移除列表分割线
- **现代原生 UI**：微信内嵌 Compose / MIUIX 风格设置面板

<br>

### 🧰 实用工具箱

- **存储重定向**：自动将接收的文件重定向转存至系统自定义目录
- **视频号提取**：一键提取并保存视频号高清视频资源
- **位置模拟**：支持手动输入经纬度与全局/独立坐标伪装
- **PC 自动登录**：免手机端确认自动同意电脑端登录请求
- **屏蔽热更新**：拦截微信热补丁下发，锁定运行版本
- **Native 环境隐藏**：拦截 libc 系统属性与 root 路径探测（ADB/USB 调试、su、Magisk），与 Java 层隐藏互补

<br>

### 🧩 在线扩展市场

- **动态脚本引擎**：支持 Java / BeanShell 动态脚本扩展
- **社区在线市场**：一键浏览、下载、体验与更新在线插件
- **即时热加载**：无需重启微信即可动态载入与运行脚本

<br>

---

<br>

## 🏗️ 架构设计

```text
WFly/
├── app/       # APK 壳：提供应用清单、Xposed Scope 与图标资源（设置界面内嵌微信）
├── loader/    # 核心加载器：libxposed / Xposed 入口、Compose 设置界面
├── core/      # Hook 引擎：DexKit 智能特征匹配、业务 Hook 逻辑
├── bsh/       # 动态脚本解释引擎（基于 Beanshell 与 JavaCC）
└── pack.ps1   # 自动化发版与打包脚本
```

<br>

---

<br>

## 🛠️ 构建与编译

### 编译环境

- **JDK**：17+
- **Android SDK**：API 37+
- **Android NDK**：29.0.14206865（Native 隐藏层 `libwflyhide.so`）
- **CMake**：3.31.6
- **Gradle**：9.6.1（仓库未附带 `gradle-wrapper.jar`，需系统安装或补全 wrapper）

### GitHub Actions 发布

- 推送到 `main` 会运行 `.github/workflows/build.yml`，验证 debug 编译。
- 推送 `v1.2.91` 这种 `v<versionName>` 标签会触发 `.github/workflows/release.yml`：在 GitHub Runner 中使用 Android keystore Secrets 完成正式签名、校验版本与证书指纹，并在当前仓库自动创建 GitHub Release（附 `api100`（适配低版本 API，LSPosed 1.9.x）/ `api102` 两个 APK 与各自 SHA-256 校验文件）。
- 正式签名 Secrets 只需放在本仓库的 `release` Environment 中，不需要发布到任何第三方仓库。

### 执行编译

```powershell
# 推荐使用自带脚本一键打包（正式签名通过环境变量提供）
# WFLY_STORE_FILE / WFLY_STORE_PASSWORD / WFLY_KEY_ALIAS / WFLY_KEY_PASSWORD
# 脚本会自动从 keystore 提取并注入 WFLY_EXPECTED_SHA256
.\pack.ps1

# 或使用系统 Gradle 直接构建（仓库未附带 wrapper jar；需先设置上述签名环境变量）
# 同时构建 LSPosed 1.9.x（api100）与 LSPosed 2.x（api102）两份安装包
gradle :app:assembleApi100Release :app:assembleApi102Release
```

<br>

---

<br>

## 💡 使用方法

1. 在已安装 **LSPosed** 的 Android 环境中安装对应风味的 **WFly**（包名 `io.github.wfly`）：LSPosed 1.9.x 使用 `api100` 包，LSPosed 2.0.3+ / Vector 2.2+ 使用 `api102` 包。本项目与旧 OKK / Lokk 包名不兼容，**请先卸载旧模块再安装**。
2. 打开 LSPosed 管理器，启用 **WFly** 模块并勾选作用域 **微信 (`com.tencent.mm`)**。
3. 在系统设置中为 **WFly** 开启「所有文件访问权限」（特殊应用权限 → 所有文件访问权限）。公共配置目录为 `/storage/emulated/0/Android/media/com.tencent.mm/WFly`，WFly 使用全新配置，不读取也不自动迁移旧 `OKK` / `AChat` 目录中的配置或脚本。
4. 强行停止微信进程后重新启动。
5. 在微信主界面或通过浮动入口进入 **WFly 设置** 开启所需功能。

<br>
