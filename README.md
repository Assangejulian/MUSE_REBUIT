# Muse

跑在 Android 上的个人 Agent。默认 Model 是 DeepSeek V4 Flash，可一键切到 Pro。

## 使用

- 默认自动判断聊天和任务。顶部显示发送前的模式预览，点按可手动切换。聊天默认不使用工具，可单独勾选。
- “怎么打开相机”直接回答，“打开相机”使用设备工具。意图不清时，模型只能建议切换到任务。点选建议后仍需检查草稿并发送。
- 询问时间或电量、搜索网页、记笔记时，自动模式仅提供对应的工具。手动任务模式保留完整工具集。
- 悬浮球支持拖动吸边、点按展开、长按暂停或继续。暂停从下一次模型请求或工具调用前生效，已开始的动作可能完成。截图和手势期间悬浮球会暂时隐藏。
- 新安装默认 Claude 暖沙。设置的外观页可选择 Claude 暗夜、跟随系统或其他主题，也能切换任务开始时的悬浮球和展开面板。
- 英文界面使用 Poppins，阅读字体使用 Lora 和 Noto Serif SC。字体授权随包放在 `assets/licenses` 下。Android 8 和 9 使用 Noto Serif SC 作为阅读字体。

## 定时任务

从侧栏打开「定时任务」，点「新建」。选一次、每天或工作日（周一至周五，不跟随节假日调休），再选择时间。默认「对话」只生成回复。「操作手机」可使用设备工具，需要相应权限。也可以在自动模式发「工作日早上八点提醒我喝水」，请在清单核对时间和模式。

点任务卡片可以编辑或删除，用右侧开关暂停或启用。点「查看结果」打开本次对话。任务页右上角的静音铃铛可以开启通知。精确闹钟未授权、系统省电或设备锁屏可能导致延迟或操作失败。很久以前错过的任务（超过 90 分钟）会跳过。已有任务运行时会顺延 3 分钟。

## 构建

本机需要 JDK 17+ 和 Android SDK 35。

```powershell
$env:ANDROID_HOME = "C:\Users\Lenovo\AppData\Local\Android\Sdk"
.\gradlew.bat testDebugUnitTest --console=plain
.\gradlew.bat assembleDebug --console=plain
```

构建完成后，APK 会自动复制到 `dist/Muse-<version>-debug.apk`。设置 `MUSE_CAPTURES` 环境变量后运行单元测试，还可以导出 Robolectric 界面截图。

设备操作可在设置的设备页启用 Muse 无障碍和 Shizuku。外观页提供显示悬浮窗的授权入口。

## 更新

启动时自动检查，也可在「设置 → 更新」手动检查。从 0.7.2 开始，Muse 同时查询 [Gitee 更新仓库](https://gitee.com/moderlick/muse-updates/releases) 和 [GitHub Releases](https://github.com/Assangejulian/MUSE_REBUIT/releases)，选择可用的最新正式版。同版本优先从 Gitee 下载，失败时可尝试另一来源。安装前校验 SHA-256，同版本校验值冲突时停止更新。安装需用户确认。

发布时在两个仓库使用相同的版本标签和 APK。Gitee 发布说明需单独写一行 `SHA-256: <64 位十六进制摘要>`。源码维护在 GitHub。

## 第一次使用

1. 安装 APK
2. 在 [DeepSeek 开放平台](https://platform.deepseek.com/api_keys) 申请 API Key
3. 粘贴 Key，选 Flash 或 Pro
4. 开始对话。可以说「记住我喜欢短回复」，或问现在的时间和电量

## 模块

- `app` — Compose UI
- `core-design` — 主题、配色与字体
- `core-llm` — DeepSeek Stream / Tool 协议
- `core-agent` — 模式判断、工具授权与 Agent 循环
- `core-memory` — Session、memory.md、加密设置
