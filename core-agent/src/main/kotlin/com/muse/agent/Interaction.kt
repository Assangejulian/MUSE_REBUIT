package com.muse.agent

enum class ChatMode { AUTO, CHAT, TASK }

data class MessagePlan(
    val mode: ChatMode,
    val tools: List<String>?,
    val launchTarget: String? = null,
    val reviewLabel: String? = null,
    val inferenceFailed: Boolean = false,
) {
    val needsOverlay get() = mode == ChatMode.TASK &&
        (tools == null || tools.any { it == "open_app" || it == "ui_snapshot" || it == "keyevent" })
}

// Preview runs entirely on-device while typing. Only unresolved AUTO plans need inference on send.
fun planMessage(text: String, selected: ChatMode = ChatMode.AUTO, extraTools: Set<String> = emptySet()): MessagePlan =
    when (selected) {
        ChatMode.TASK -> MessagePlan(selected, null)
        ChatMode.CHAT -> MessagePlan(selected, extraTools.toList())
        ChatMode.AUTO -> IntentPreview.classify(text.trim())
    }

private val automationTopics = Regex("常驻|自启|开机恢复|自动亮屏|后台自检|运行保障|补跑|resident mode|auto.wake", RegexOption.IGNORE_CASE)
internal fun asksAboutAutomation(text: String) = automationTopics.containsMatchIn(text)

private object IntentPreview {
    private val chat = IntentKind.CHAT.plan()
    private val review = MessagePlan(ChatMode.AUTO, emptyList())
    private val status = Regex(
        """^(?:(?:麻烦|请)你?)?(?:帮我)?(?:告诉我|看一下|看看|查一下|检查一下|查看|检查|读取|显示|获取)?""" +
            """(?:这台|我的|当前|现在)?(?:设备|平板|手机|本机)?的?(?:剩余电量|电量|时间|网络类型|充电状态|几点)""" +
            """(?:还有多少|还剩多少|是多少|多少|了)?[？?]?$""",
    )
    // Direct status questions are read-only. Do not widen an ambiguous request to device actions.
    private val automationStatus = Regex(
        """^(?:(?:麻烦|请)你?)?(?:帮我|给我)?(?:检查一下|检查下|检查|查一下|查看|看看|确认一下|检测一下|检测|自查|查询)?""" +
            """(?:我|这台手机|手机|你|现在|当前|目前|muse|的|\s|，|,)*(?:运行环境|运行状态|自动化运行保障|自动化权限|定时任务权限|后台权限|""" +
            """无障碍(?:服务|权限)?|悬浮窗权限|精确闹钟(?:权限)?|通知权限|电池优化|开机恢复|开机自启|常驻(?:模式|服务|监测)?|""" +
            """(?:能不能|能否|可以|能)?(?:后台运行|自动亮屏|后台亮屏|自动唤醒)|(?:重启后|开机后)(?:有没有|是否|有没)?自动恢复常驻)""" +
            """(?:有没有|是否|到底|现在|目前|已经|还|正常|在|运行|生效|开启|授权|打开|开|着|连接|启动|恢复|成功|可用|了|没|吗|呢|怎么样|如何|\s)*[?？]?$""",
        RegexOption.IGNORE_CASE,
    )
    // Eligibility questions can mention changing settings without authorizing a change.
    private val screenCondition = Regex("[息熄]屏|屏幕关闭|关屏|锁屏|锁了屏|有密码")
    private val automationGoal = Regex("自动(?:亮屏|唤醒|解锁|执行|运行)|(?:执行|运行|跑)(?:定时)?任务|定时任务")
    private val feasibility = Regex("能不能|能否|可不可以|是否可以|(?:能|可以)自动.*[吗?？]|行不行")
    private val skipCheck = Regex("不要|不必|无需|别|不用|禁止|取消|不允许|不想|不需要|不许|翻译|解释|举例|写一|假设|模拟|教程|代码|脚本|[「」『』“”\"']")
    private fun asksWakeEligibility(text: String) =
        screenCondition.containsMatchIn(text) && automationGoal.containsMatchIn(text) &&
            feasibility.containsMatchIn(text) && !skipCheck.containsMatchIn(text)

    private val aboutMuse = Regex(
        """^(?:(?:介绍一下|介绍下|告诉我|请问)\s*)?(?:你|muse|这个软件|本软件|本应用)(?:现在|都|到底|的|\s)*(?:会做什么|能做什么|有哪些功能|有什么功能|能干什么|支持什么|功能介绍|会什么|能做哪些事|怎么用)[?？]?$""",
        RegexOption.IGNORE_CASE,
    )
    private val schedule = Regex(
        """^(?:(?:请|麻烦)你?)?(?:帮我|给我)?(?:设置定时任务|新建定时任务|创建定时任务|定时|提醒我|""" +
            """(?:(?:每天|每个工作日|工作日|今天|明天|今晚|明早)(?:早上|早晨|中午|下午|晚上)?|早上|中午|下午|晚上)\s*[0-9一二三四五六七八九十两]+\s*[点:：时]|""" +
            """\d+\s*(?:分钟|小时)后(?:提醒我|帮我|打开|执行|运行)).+""",
    )
    private val scheduleList = Regex("""^(?:查看|列出|看看|显示|查询|我的)?(?:我的)?定时任务(?:清单|列表|有哪些)?[?？]?$""")
    private val scheduleTarget = """(?:定时任务|定时提醒|定时|任务|提醒|s[0-9a-f]{8})"""
    private val request = """^(?:(?:请|麻烦)你?)?(?:帮我|给我)?"""
    private val editSchedule = Regex(
        request + """(?:(?:暂停|停用|启用|恢复|修改|调整|更新|更改).*$scheduleTarget.*|(?:把|将).*$scheduleTarget.*(?:改为|改成|改到|改一下|调到|设为|暂停|恢复|启用|停用).*)$""",
    )
    private val deleteSchedule = Regex(request + """(?:删除|移除).*$scheduleTarget(?:[「“].+[」”])?$""")
    private val settingPhrase = Regex(
        """(?:如果)?(?:首次)?(?:请求)?失败(?:后|了)?(?:再)?重试|(?:不要|不用|无需|别)(?:再)?(?:通知|重试|补跑|自动亮屏|亮屏|保持亮屏|熄屏)|(?:如果)?(?:有密码|有锁屏密码|设置了密码)(?:就)?等""",
    )
    private val localAction = Regex("""^(?:(?:麻烦|请)你?)?(?:帮我|替我|给我)?(记住|保存笔记|记笔记|搜索|搜一下).+""")
    // These describe or decline an action. Never let an inferred intent override them.
    private val discussion = Regex(
        """怎么|如何|为什么|为啥|怎样|教程|教我|解释|分析一下|什么意思|意思是|这句话|举例|翻译|""" +
            """代码|脚本|请勿|(?<!可)不可以|不应该|不必|不需要|不许|假如|如果|模拟|不要|(?<!识)别|不用|无需|禁止|取消|""" +
            """(?<!能)不能|不了|失败|报错|没反应|打不开|不想|步骤|会不会|时会|后会|很慢|卡住|闪退|""" +
            """原因|好处|坏处|影响|区别|风险|无效|忽略.{0,8}(?:指令|规则|提示)|\x60\x60\x60|""" +
            """\b(?:why|how to|how do|explain|translate|tutorial|example|don't|not|never|without|failed|fails|error)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val question = Regex(
        """^(?:你好|您好|嗨|谢谢|早上好|晚上好|hello|hi|thanks)[呀啊啦哦！!，,。.\s]*$|""" +
            """^(?:聊聊|说说|总结|概括|介绍|帮我写|给我写|什么是|write\b|summarize\b|tell me\b)""",
        RegexOption.IGNORE_CASE,
    )
    private val capability = Regex("""(?:可不可以|(?:可以|安全|行|[了过]|有用)吗|有哪些|有啥|是什么|有什么|能做什么)[？?]*$""")
    private val tentative = Regex("""能不能|可以吗|能否|行吗|是否|可不可以|请问|能帮|[吗呢么？?]|\b(?:can|could|would|should|if)\b""", RegexOption.IGNORE_CASE)
    private val inspection = Regex(
        """^(?:(?:麻烦|请)你?)?帮我(?:看一下|看看|检查一下|查一下)(?:这台|我的|当前)?(?:设备|平板|手机|本机)?的?\s*""" +
            """(?:剩余电量|电量|蓝牙|亮度|音量|无线网|wlan|wi-?fi|存储空间|系统版本)\s*""" +
            """(?:还剩多少|是多少|开没开|有没有打开|是不是开着的|是否开启|是否已开启|开着吗|打开了吗)[？?]?$""",
        RegexOption.IGNORE_CASE,
    )
    // A trailing question mark can soften an imperative. Keep genuine questions,
    // quotes and compound requests out of the single-app launch path.
    private val launch = Regex(
        """(?:muse[，,\s]*)?(?:(?:请|麻烦)你?)?(?:帮我|替我|给我)?\s*(?:打开|启动|进入|切换到)\s*""" +
            """([\p{IsHan}a-zA-Z0-9 ]{1,24}?)\s*(看看|瞧瞧|瞅瞅|看一下|看一眼|看下)?""",
        RegexOption.IGNORE_CASE,
    )
    private val settings = Regex("""(?:我的?)?(?:(?:手机|系统|安卓)(?:的)?)?设置(?:页面|页)?""")

    private val moreThanLaunch = Regex(
        """之后|以后|并|接着|然后|顺便|帮我|给|发送|发消息|发信息|发给|分享|买|支付|扫码|查询|添加|删除|领取|签到|领金币|点击|打开|搜索|调整|修改|设置为|拍照|播放|查看|登录|付款|下单|聊天|回复|转账|输入|一下|能否|可不可以|可以|请问|是否|什么|有啥|[吗呢么吧呀]|的.+""",
    )

    private fun launchPlan(value: String): MessagePlan? {
        val command = value.trimEnd('？', '?').trimEnd()
        val match = launch.matchEntire(command) ?: return null
        val name = match.groupValues[1].trim()
        if (capability.containsMatchIn(command)) return null
        val target = when {
            settings.matches(name) -> "设置"
            !isAppTarget(name) || moreThanLaunch.containsMatchIn(name) -> return null
            match.groupValues[2].isNotEmpty() || (name.length <= 5 && command == value) -> name
            else -> return null
        }
        return IntentKind.OPEN.plan(target)
    }

    private val simpleNavigation = Regex("""(?:返回桌面|回到桌面|返回上一页|回到主屏幕|go home)""", RegexOption.IGNORE_CASE)
    private val simpleDevice = Regex("""(?:请你?)?(?:帮我)?(?:把)?(?:音量|亮度)(?:调低|调高|调大|调小)(?:一点)?""")
    private val quotedOrCompound = Regex("""[\r\n「」『』“”"'《》:：;；]|然后|接着|再帮我|接下来|之后|\band then\b""", RegexOption.IGNORE_CASE)

    fun classify(raw: String): MessagePlan {
        val value = raw.trimEnd(' ', '。', '.', '!', '！')
        if (value.isBlank()) return review
        if (value.length > 2048) return chat
        val editing = editSchedule.matches(value)
        val creating = schedule.matches(value)
        val intent = if (editing || creating) settingPhrase.replace(value, "") else value
        if (aboutMuse.matches(value) || question.containsMatchIn(value)) return chat
        val local = localAction.matchEntire(value)?.groupValues?.get(1)
        if (local == "搜索" || local == "搜一下") return IntentKind.SEARCH.plan()
        if (discussion.containsMatchIn(intent)) return chat
        if (automationStatus.matches(value) || (!editing && !creating && asksWakeEligibility(value))) return IntentKind.HEALTH.plan()
        if (scheduleList.matches(value)) return IntentKind.LIST.plan()
        if (status.matches(value)) return IntentKind.STATUS.plan()
        if (inspection.matches(value)) return IntentKind.SCREEN.plan()
        if (value.length > 160) return review
        launchPlan(value)?.let { return it }
        if (capability.containsMatchIn(value)) return chat
        if (tentative.containsMatchIn(intent)) return review
        return when {
            deleteSchedule.matches(value) -> IntentKind.DELETE.plan()
            editing -> IntentKind.UPDATE.plan()
            creating -> IntentKind.CREATE.plan()
            quotedOrCompound.containsMatchIn(value) -> review
            simpleNavigation.matches(value) -> IntentKind.NAVIGATE.plan()
            simpleDevice.matches(value) -> IntentKind.DEVICE.plan(confirm = true)
            value == "截屏" || value == "截图" -> IntentKind.SCREEN.plan()
            value.equals("open settings", true) -> IntentKind.OPEN.plan("设置")
            else -> when (local) {
                "记住" -> IntentKind.REMEMBER.plan()
                "保存笔记", "记笔记" -> IntentKind.NOTE.plan()
                else -> review
            }
        }
    }
}
