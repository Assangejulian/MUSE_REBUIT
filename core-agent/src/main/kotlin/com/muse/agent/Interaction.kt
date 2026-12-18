package com.muse.agent

enum class ChatMode { AUTO, CHAT, TASK }

data class MessagePlan(val mode: ChatMode, val tools: List<String>?) {
    val needsOverlay get() = mode == ChatMode.TASK && tools == null
}

// The composer and executor use the same decision. Only explicit task mode
// and clear device commands get a full tool list.
fun planMessage(text: String, selected: ChatMode = ChatMode.AUTO, extraTools: Set<String> = emptySet()): MessagePlan =
    when (selected) {
        ChatMode.TASK -> MessagePlan(selected, null)
        ChatMode.CHAT -> MessagePlan(selected, extraTools.toList())
        ChatMode.AUTO -> IntentPreview.classify(text.trim())
    }

private val automationTopics = Regex("常驻|自启|开机恢复|自动亮屏|后台自检|运行保障|补跑|resident mode|auto.wake", RegexOption.IGNORE_CASE)
internal fun asksAboutAutomation(text: String) = automationTopics.containsMatchIn(text)

private object IntentPreview {
    private val chat = MessagePlan(ChatMode.CHAT, emptyList())
    private val review = MessagePlan(ChatMode.AUTO, emptyList())
    private val task = MessagePlan(ChatMode.TASK, null)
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
    private val discussion = Regex(
        """怎么|如何|为什么|为啥|怎样|能否|是否可以|可不可以|教程|教我|请问|解释|告诉我|分析一下|""" +
            """什么意思|意思是|这句话|举例|翻译|写一|代码|脚本|不想要|请勿|不可以|不应该|能帮|不必|不需要|不许|忘了|假如|如果|模拟|不要|别|不用|无需|禁止|取消|""" +
            """能不能|可以吗|行吗|[吗呢么？?]|不能|不了|失败|报错|没反应|请别|不能|打不开|不想|什么|有啥|步骤|会不会|时会|后会|""" +
            """很慢|卡住|闪退|一直|偶尔|原因|好处|坏处|影响|区别|风险|无效|""" +
            """\b(?:why|how|what|where|when|should|would|could|can|explain|translate|tutorial|example|if|don't|not|never|without|failed|fails|error)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val question = Regex(
        """^(?:你好|您好|嗨|谢谢|早上好|晚上好|聊聊|说说|推荐|总结|概括|介绍|帮我写|帮我想|给我写|什么是|""" +
            """hello\b|hi\b|thanks\b|write\b|summarize\b|tell me\b)""", RegexOption.IGNORE_CASE,
    )
    private val inspection = Regex(
        """^(?:(?:麻烦|请)你?)?帮我(?:看一下|看看|检查一下|查一下)(?:这台|我的|当前)?(?:设备|平板|手机|本机)?的?\s*""" +
            """(?:剩余电量|电量|蓝牙|亮度|音量|无线网|wlan|wi-?fi|存储空间|系统版本)\s*""" +
            """(?:还剩多少|是多少|开没开|有没有打开|是不是开着的|是否开启|是否已开启|开着吗|打开了吗)[？?]?$""",
        RegexOption.IGNORE_CASE,
    )
    private val imperative = Regex(
        """^(?:muse[，,\s]*)?(?:麻烦你?|请你?)?(?:帮我|替我|给我)?\s*(?:""" +
            """(?:回到桌面|返回桌面|回到主页|返回上一页|截屏|截图|锁屏|回到主屏幕)$|""" +
            """(?:打开|启动|切换到|进入|点按|点击|滑动到|跳转到|关掉|关闭|开启|调高|调低|调大|调小|设置闹钟|播放|暂停播放|运行应用).+|""" +
            """(?:把|将).+(?:打开|关掉|关闭|调到|调高|调低|调大|调小|设为|切换到).*|""" +
            """(?:查看|查一下|看看|检查|读取|显示|查查|获取).*(?:本机|手机|设备|平板|屏幕|当前页面|电量|蓝牙|亮度|音量|无线网|wlan|wi-?fi|存储空间|系统版本).*|""" +
            """(?:在|用|去).+(?:搜索|查找|打开|播放|点击|查看).+|""" +
            """(?:please\s+)?(?:(?:open|launch|switch to|tap|click|scroll to|turn on|turn off|enable|disable|play)\s+.+|go home|take a screenshot|check (?:my |the )?(?:battery|wi-?fi|bluetooth).*))$""",
        RegexOption.IGNORE_CASE,
    )
    private val quotedOrCompound = Regex("""[\r\n「」『』“”"'《》:：;；]|然后|接着|再帮我|接下来|之后|\band then\b""", RegexOption.IGNORE_CASE)

    fun classify(raw: String): MessagePlan {
        val value = raw.trimEnd(' ', '。', '.', '!', '！')
        if (value.isBlank() || value.length > 160) return review
        val editing = editSchedule.matches(value)
        val creating = schedule.matches(value)
        val intent = if (editing || creating) settingPhrase.replace(value, "") else value
        return when {
            aboutMuse.matches(value) -> chat
            automationStatus.matches(value) || (!editing && !creating && asksWakeEligibility(value)) ->
                MessagePlan(ChatMode.TASK, listOf("muse_status"))
            scheduleList.matches(value) -> MessagePlan(ChatMode.TASK, listOf("schedule_list"))
            status.matches(value) -> MessagePlan(ChatMode.TASK, listOf("device_status"))
            inspection.matches(value) -> task
            discussion.containsMatchIn(intent) || question.containsMatchIn(value) -> chat
            deleteSchedule.matches(value) -> MessagePlan(ChatMode.TASK, listOf("schedule_list", "schedule_cancel"))
            editing -> MessagePlan(ChatMode.TASK, listOf("schedule_list", "schedule_update"))
            creating ->
                MessagePlan(ChatMode.TASK, listOf("schedule_task", "schedule_list", "device_status"))
            quotedOrCompound.containsMatchIn(value) -> review
            else -> when (localAction.matchEntire(value)?.groupValues?.get(1)) {
                "记住" -> MessagePlan(ChatMode.TASK, listOf("memory_write"))
                "保存笔记", "记笔记" -> MessagePlan(ChatMode.TASK, listOf("note_save"))
                "搜索", "搜一下" -> MessagePlan(ChatMode.TASK, listOf("web_search", "http_fetch"))
                else -> if (imperative.matches(value)) task else review
            }
        }
    }
}
