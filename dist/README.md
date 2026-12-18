# dist

版本化 APK 出口。构建 `assembleDebug` / `assembleRelease` 后会自动拷到这里。

命名：`Muse-<versionName>-<debug|release>.apk`

| 文件 | versionName | 日期 | 说明 |
|---|---|---|---|
| `Muse-0.1.0-debug.apk` | 0.1.0 | 2026-08-13 | 初版：Chat、Thinking、6 个 Tool、memory.md |
| `Muse-0.1.1-debug.apk` | 0.1.1 | 2026-08-13 | 修复 tools[].type 导致的 400；GitHub Release 更新检测/下载/安装 |
| `Muse-0.1.2-debug.apk` | 0.1.2 | 2026-08-13 | web_search；open_url / share_text / open_app |
| `Muse-0.1.3-debug.apk` | 0.1.3 | 2026-08-13 | 修复 VPN 下 DNS 误杀；Bing/百度/DDG/Wiki 多源搜索 |
| `Muse-0.1.4-debug.apk` | 0.1.4 | 2026-08-13 | 修复 Tool 在主线程联网（NetworkOnMainThreadException） |
| `Muse-0.2.0-debug.apk` | 0.2.0 | 2026-08-13 | Shizuku 控制（tap/type/ui_dump/shell）+ 任务悬浮窗中文 CoT |
| `Muse-0.3.0-debug.apk` | 0.3.0 | 2026-08-13 | 无障碍树 + click_node/click_text；Shizuku 兜底 |
| `Muse-0.3.1-debug.apk` | 0.3.1 | 2026-08-13 | 去掉特化硬编码；点击拦截改为用户 blocklist |
| `Muse-0.3.2-debug.apk` | 0.3.2 | 2026-08-13 | Tool 轮次上限 16 → 100 |
| `Muse-0.3.3-debug.apk` | 0.3.3 | 2026-08-13 | 达上限/中断也把 Thinking 和 Tool 轨迹写入 Session |
| `Muse-0.3.4-debug.apk` | 0.3.4 | 2026-08-13 | 观察 Tool 不误杀；点击后自带新树；修好 open_app / ui_dump / 假成功点击 |
| `Muse-0.4.0-debug.apk` | 0.4.0 | 2026-08-14 | Cream UI；聊天/任务模式；+ 选 Tool；Markdown；复制/删对话；导入 memory |
| `Muse-0.4.1-debug.apk` | 0.4.1 | 2026-08-14 | 端侧 OCR（ML Kit 中文）；ocr_screen 辅助判断自绘/空树界面 |
| `Muse-0.4.2-debug.apk` | 0.4.2 | 2026-08-14 | float_window 开关悬浮窗；任务运行状态栏标志 |
| `Muse-0.4.3-debug.apk` | 0.4.3 | 2026-08-14 | 悬浮窗收成主题色小球；去掉状态栏通知标 |
| `Muse-0.5.0-debug.apk` | 0.5.0 | 2026-08-14 | 定时任务：对话写入清单；每天/一次；到点跑；可读页面时间再补跑 |
| `Muse-0.5.1-debug.apk` | 0.5.1 | 2026-08-14 | 小球人/模型可开关；语音输入；点击/OCR 少等一会 |
| `Muse-0.5.2-debug.apk` | 0.5.2 | 2026-08-14 | 开跑体检；wait_for；点击未跳转留证；定时回执 |
| `Muse-0.5.3-debug.apk` | 0.5.3 | 2026-08-14 | 左滑出历史；打开 Session 不再从头滑；Gemini/Qwen |
| `Muse-0.5.4-debug.apk` | 0.5.4 | 2026-08-19 | 按厂商扩目录：OpenAI / xAI / Kimi / GLM / MiniMax / OpenRouter；Gemini 3.x、Qwen 3.x |
| `Muse-0.5.5-debug.apk` | 0.5.5 | 2026-08-19 | Gemini 3.7 Flash；厂商改为下拉框 |
| `Muse-0.5.6-debug.apk` | 0.5.6 | 2026-08-19 | Gemini 回传 thought_signature；see_screen 把截图发给视觉模型 |
| `Muse-0.5.7-debug.apk` | 0.5.7 | 2026-08-19 | 各厂商 CoT 显示；悬浮窗跟小球位置展开 |
| `Muse-0.5.8-debug.apk` | 0.5.8 | 2026-08-19 | Gemini 只发 thinking_config，不再和 reasoning_effort 打架 |
| `Muse-0.5.9-debug.apk` | 0.5.9 | 2026-08-19 | Gemini `<thought>` 收到思考区；不再把 true 当成思维链 |
| `Muse-0.6.0-debug.apk` | 0.6.0 | 2026-08-19 | 自定义 Model ID，未知 id 不再掉回 Flash |
| `Muse-0.7.0-debug.apk` | 0.7.0 | 2026-12-18 | 本地调试包，自动模式、Claude 主题和字体、悬浮球与任务控制 |
| `Muse-0.7.1-debug.apk` | 0.7.1 | 2026-12-18 | 修复固定网络导致的 EPERM，聊天、任务、搜索和更新跟随系统默认网络 |
| `Muse-0.7.2-debug.apk` | 0.7.2 | 2026-12-18 | Gitee 与 GitHub 双源更新，定时任务支持编辑、工作日、通知和查看结果 |
| `Muse-0.7.3-debug.apk` | 0.7.3 | 2026-12-18 | 仅提醒、解锁后执行和到点立即执行，设备任务临时防熄屏，支持结果通知和首次请求重试 |
| `Muse-0.7.4-debug.apk` | 0.7.4 | 2026-12-18 | 定时任务可主动亮屏、自动恢复熄屏，安全锁等待本人解锁，可选等待时限 |
| `Muse-0.7.5-debug.apk` | 0.7.5 | 2026-12-18 | Agent 可配置和修改定时任务的全部选项，对话卡片可核对、修改、暂停、恢复和删除任务 |
| `Muse-0.7.6-debug.apk` | 0.7.6 | 2026-12-18 | 自动化运行保障、后台亮屏自检、全局和按任务补跑策略、本地诊断、可选常驻监测 |
| `Muse-0.7.7-debug.apk` | 0.7.7 | 2026-12-18 | Muse 功能说明、只读运行检查、开机常驻恢复验证和定时任务卡片提示 |
| `Muse-0.7.8-debug.apk` | 0.7.8 | 2026-12-19 | 切换对话保留模式与工具，熄屏执行条件只读自检，修复仅回复文字时误报操作成功的问题 |
| `Muse-0.7.9-debug.apk` | 0.7.9 | 2026-12-19 | 自动模式本地初筛、AI 意图判断、逐轮工具授权与指定应用单次打开 |
