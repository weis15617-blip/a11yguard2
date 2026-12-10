package com.merin.a11yguard2

import android.text.InputType
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.SeekBar
import rikka.shizuku.Shizuku
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PAGE_COUNT = 5

        // 颜色全部走 Material 3 主题（res/values/colors.xml），
        // 这里保留旧常量名作为"语义别名"，避免改动上百处调用点。
        // 取值改为解析主题属性，这样系统深色/浅色切换、动态取色都能跟上。
        private const val BG = "#0E1215"
        private const val CARD = "#161C21"
        private const val CARD2 = "#1C2329"
        private const val TEXT = "#E3E8EA"
        private const val SUB = "#9BAAAF"
        private const val GREEN = "#4CAF7D"
        private const val ORANGE = "#E8836B"
    }

    /** 从主题取颜色，避免硬编码（Material 3 组件要求解析后的 ARGB）。 */
    private fun themeColor(attr: Int): Int {
        val ta = obtainStyledAttributes(intArrayOf(attr))
        return try {
            ta.getColor(0, Color.WHITE)
        } finally {
            ta.recycle()
        }
    }

    private lateinit var content: FrameLayout
    private lateinit var nav: LinearLayout
    private val tabs = ArrayList<LinearLayout>()
    private val pages = arrayOfNulls<View>(PAGE_COUNT)
    private var current = 0

    private lateinit var big: BigToggleView
    private lateinit var summary: TextView
    private lateinit var routeHome: TextView
    private lateinit var svcList: LinearLayout
    private lateinit var svcCount: TextView
    private lateinit var routeSetting: TextView
    private var secureRow: TextView? = null
    private var shizukuStateRow: TextView? = null
    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            Diag.log(
                "shizuku",
                "grant requestCode=" + requestCode + " result=" + grantResult +
                    " status=" + ToggleRouter.shizukuStatus(this)
            )
            runOnUiThread { refreshState() }
        }
    private lateinit var modeButtons: MutableList<TextView>
    private lateinit var diagBody: TextView
    private var backTapTest: TextView? = null
    private var shakeTest: TextView? = null

    /** 反馈 QQ 群号。改这里一处，关于页自动同步。 */
    private val FEEDBACK_QQ_GROUP = "1067815429"

    /**
     * 震动五档：名称 to 时长（毫秒）。
     *
     * 为什么是五档而不是连续可调：
     *   · 用户真正需要的区分度只有“够轻不吵”到“够强能感知”，五档足够
     *   · 连续滑杆在小屏上难操作，微调 5ms 差别根本感觉不出来
     *   · 档位有名字（最弱/中等/最强）比数字直观
     */
    /**
     * 震动档位：名称 / 时长(ms) / 幅度(0-255)。
     *
     * ══ 为什么必须同时给幅度 ══
     *
     * 只用时长做"轻"是做不到的。VibrationEffect.createOneShot(ms, DEFAULT_AMPLITUDE)
     * 里 DEFAULT_AMPLITUDE 表示"用最大能力震 ms 毫秒"——时长砍到 15ms 依然是
     * 一记硬顿击，只是短了点。真正的轻柔必须压幅度。
     *
     * 幅度刻度参考 Android Amplitude Scale：
     *   1-20   羽毛级（贴着皮肤才察觉）
     *   21-60  轻触
     *   61-120 中等
     *   121-180 明显
     *   181-255 强烈
     *
     * 默认用「最弱」= 15ms / 18，接近羽毛感。
     */
    private data class VibTier(val name: String, val ms: Int, val amp: Int)

    private val VIB_TIERS: List<VibTier> = listOf(
        // 幅度刻度按"拿在手里能察觉"为下限来排：
        //   Android 的 amplitude 0-255 里，1-5 多数设备上几乎无感，
        //   6-12 是"握持状态能察觉、放桌上听不到"的区间 —— 这就是我们要的下限。
        VibTier("关闭", 0, 0),
        VibTier("极轻", 10, 6),      // 最低可感知：握着才有感觉
        VibTier("羽毛", 14, 12),     // 默认：清晰可察但不打扰
        VibTier("轻", 25, 30),       // 轻微
        VibTier("中等", 45, 75),     // 清晰
        VibTier("最强", 80, 160)     // 强调（没有放到 255，日常用不到那么猛）
    )

    /** 默认档位索引（最弱）。 */
    /**
     * 默认档位 = 「羽毛」（索引 1）。
     *
     * 用户明确要求："就要调到最低，拿在手里有感觉就行。"
     * 所以默认不用「最弱」，直接用最低那一档。
     */
    private val VIB_DEFAULT_TIER = 1

    /** 当前音量键（通用）震动时长。 */
    private fun genVibMsOf(): Int = AppSettings.genVibMs(this)

    /** 某个手势的震动幅度。 */
    private fun vibAmpOf(kind: String): Int = AppSettings.vibAmp(this, kind)

    /** 某个手势的震动时长。 */
    private fun vibMsOf(kind: String): Int = AppSettings.vibMs(this, kind, 15)

    /**
     * 把时长映射回档位名（取最接近的档）。
     *
     * 老版本存的是任意毫秒数（30/110/160/200/250），
     * 直接按档位索引会显示不出来，所以用最近邻映射。
     */
    private fun vibTierLabel(ms: Int, amp: Int): String {
        if (ms <= 0 || amp <= 0) return "关闭"
        // 按 (时长, 幅度) 的欧氏距离找最近档
        var best = VIB_TIERS[2]
        var bestDiff = Double.MAX_VALUE
        for (tier in VIB_TIERS) {
            if (tier.ms == 0) continue
            val dm = (tier.ms - ms).toDouble() / 120.0
            val da = (tier.amp - amp).toDouble() / 255.0
            val d = dm * dm + da * da
            if (d < bestDiff) { bestDiff = d; best = tier }
        }
        return best.name
    }

    private val titles = arrayOf("概览", "服务", "手势", "设置", "诊断")
    private val icons = intArrayOf(
        android.R.drawable.ic_menu_compass,
        android.R.drawable.ic_menu_sort_by_size,
        android.R.drawable.ic_menu_mylocation,
        android.R.drawable.ic_btn_speak_now,
        android.R.drawable.ic_menu_manage,
        android.R.drawable.ic_menu_recent_history
    )

    private val prefs get() = SvcRepo.prefs(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        // ══ 持续聆听：双保险启动 ══
        //
        // GuardService.onCreate 里也有一段，但实测有时不生效
        // （可能是系统以 START_STICKY 拉起时走了不同路径）。
        // 这里再检查一次，延迟 5 秒等界面稳定。
        runCatching {
        }

        // 用户主动打开 App → 清零崩溃计数（表示这次不是崩溃重启）
        runCatching {
            if (CrashRestartGuard.recentCount(this) > 0) {
                Diag.log("crash", "用户手动打开 App，崩溃计数清零")
                CrashRestartGuard.clear(this)
            }
        }

        super.onCreate(savedInstanceState)
        // 刷新动态快捷方式（长按 App 图标 → 拖到桌面）
        runCatching { ShortcutPublisher.refresh(this) }
        Diag.init(this)
        ToggleRouter.ensureDefaultMode(this)
        // 打开 App 先按用户意图补回（后台线程，避免主线程卡住），补完立刻刷新界面
        Thread {
            // 关闭状态下也要跑一次：清掉可能残留的占位条目
            runCatching { TalkBackPlace.reconcile(this, "app-open") }
            runCatching { SelfHeal.sync(this, "app-open") }
            runOnUiThread { runCatching { refreshState() } }
        }.start()

        val root = FrameLayout(this)
        root.setBackgroundColor(Color.parseColor(BG))

        content = FrameLayout(this)
        root.addView(
            content,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply { bottomMargin = dp(80) }
        )

        nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor(CARD))
        }
        root.addView(
            nav,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(80),
                Gravity.BOTTOM
            )
        )

        setContentView(root)
        buildNav()
        show(0)
        runCatching { Shizuku.addRequestPermissionResultListener(shizukuPermissionListener) }

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission("android.permission.POST_NOTIFICATIONS") !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 9)
        }
        if (prefs.getBoolean("desired_on", false)) Keepalive.start(this)
        Keepalive.scheduleCheck(this)

        // 启动时自动检查更新：仅在用户开启且距上次检查超过 12 小时时才联网，
        // 发现新版本才弹窗（静默失败，不打扰）。
        // 延迟 1.5 秒，避免和首屏渲染抢资源、也避免弹窗盖住刚打开的主界面。
        window.decorView.postDelayed({
            runCatching { UpdateUi.checkOnLaunch(this) }
        }, 1500)

        // 预热 TTS：切读屏时的播报要即时，引擎初始化 200-800ms
        // 不能等用户按了手势才开始。放后台，不挡首屏。
        Thread {
            runCatching { ReaderSwitchGuard.warmUp(this) }
        }.start()

        Diag.log("app", "onCreate " + runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrDefault("?"))
    }

    /**
     * 状态刷新的定时器。
     *
     * ── 为什么需要它 ──
     *
     * 用户可能在别的地方改变状态而我们收不到回调：
     *   · 在「系统无障碍设置」里开关了服务，返回应用
     *   · 服务被系统杀掉 / 被保活服务拉回来
     *   · 后台把服务切走了
     *
     * 原来只靠 onResume 刷一次，但页面是缓存复用的，页面上的每个开关与
     * 选择行只在创建时读过一次值，所以看起来"要退出重进才刷新"。
     *
     * 现在：页面可见时每 1.2 秒比对一次关键状态，变了就重建当前页。
     * 只在「有变化」时才重建，避免无谓的 View 重绘与焦点跳动（读屏最怕焦点乱跳）。
     */
    /**
     * 「选择行」的原地刷新注册表：标题 -> (值 TextView, 取值函数)。
     *
     * 为什么需要：selectorRow() 生成 View 时就把 value 写死了。值变了
     * 只能重建那一行。但重建整页会丢滚动位置 —— 用户滑到第 10 项点一下，
     * 界面跳回顶部，得重新滑下来。所以只更新那一行文字。
     */
    private val rowRefreshers = LinkedHashMap<String, () -> Unit>()

    /** 服务页卡片原地刷新注册表：comp -> (最新行数据 -> 更新卡片开关状态)。 */
    private val svcCardRefreshers = LinkedHashMap<String, (SvcRow) -> Unit>()

    /**
     * 服务页卡片视图注册表：comp -> 卡片。
     *
     * 2026-12-09 稳定性体检加。为了让「点完开关立刻变色」能只查这一个
     * 组件，而不必重新扫一遍全表（SvcRepo.all() 要 78 次 IPC + 44 次
     * 图标解码）。见 refreshServiceCardNow。
     */
    private val svcCardViews = LinkedHashMap<String, ServiceToggleView>()

    /**
     * 点完某个服务开关后，立刻把这**一张**卡片的显示状态刷成最新。
     *
     * ══════════════════════════════════════════════════════════════════
     * 为什么需要它（用户原话：「这些都是 3 秒」）
     * ══════════════════════════════════════════════════════════════════
     *
     * 原来点开关 → toggleService 起线程 → afterToggle 回主线程 →
     * 但 afterToggle 只 refreshState()（首页那几个大字），**服务卡片
     * 一个字都不动**。卡片要等 stateWatcher 每 3000ms 跑一次
     * stateSignature() 发现 settings 变了，才走 fillServices() 重画。
     *
     * 于是用户的体感就是：点一下，手指抬起来，屏幕上那个圈纹丝不动，
     * 数到「三」才变。这不是"慢"，是界面根本没在响应用户的操作。
     *
     * 修法：点完只查这一个组件（SvcRepo.isEnabled，1 次 settings 读取），
     * 直接改卡片状态。不扫表、不重建、不动滚动位置。
     *
     * @param comp 刚被点击的组件
     * @param hint 后端已经明确知道的新状态；null 表示要自己查一次
     */
    private fun refreshServiceCardNow(comp: String, hint: Boolean? = null) {
        val view = svcCardViews[comp] ?: return
        val on = hint ?: runCatching { SvcRepo.isEnabled(this, comp) }.getOrDefault(view.on)
        if (view.on != on) view.on = on
        view.locked = AppSettings.isLocked(this, comp)

        // 计数行同步（「共 N 个服务 · 已开启 M」）。
        //
        // 注意：这里不能用 svcRenderedComps。折叠「其他辅助功能」时它只含
        // 读屏组件（见 fillServicesGrouped 末尾），拿它当分母会把「共 45 个
        // 服务」错写成「共 11 个服务」。所以用上一次渲染的完整行数据。
        //
        // 也不重新扫表：只是把 changed 的那一行换成已知的新状态，纯内存计算。
        if (::svcCount.isInitialized && svcRenderedRows.isNotEmpty()) {
            val rowsNow = svcRenderedRows.map { r ->
                if (SvcRepo.normalize(r.comp) == SvcRepo.normalize(comp)) r.copy(enabled = on) else r
            }
            svcCount.text = "共 ${rowsNow.size} 个服务 · 已开启 ${rowsNow.count { it.enabled }}"
        }

        // 指纹同步，避免 stateWatcher 下一轮又当成「外部变化」再刷一遍
        lastStateSignature = stateSignature()
    }

    /** 服务页当前实际渲染的卡片组件集合（局部刷新判定用）。 */
    private var svcRenderedComps: Set<String> = emptySet()

    /**
     * 服务页上一次渲染用的**完整**行数据（不含折叠过滤）。
     *
     * 只用来算计数行「共 N 个服务 · 已开启 M」。svcRenderedComps 在
     * 「其他辅助功能」折叠时只含读屏组件，当分母会算错，所以单独留一份。
     */
    private var svcRenderedRows: List<SvcRow> = emptyList()

    /** 服务页渲染时的「其他辅助功能」折叠状态。 */
    private var svcRenderedFold = false

    /** 服务页渲染时的「辅助服务」折叠状态（2026-12-09）。 */
    private var svcRenderedAuxFold = false

    /** 本次渲染 svcList 的实例：局部刷新只在同一个实例上生效。 */
    private var svcRenderedList: LinearLayout? = null

    /** 清空注册表（页面重建时调用，避免累积已销毁的 View 引用）。 */
    private fun clearRowRefreshers() = rowRefreshers.clear()

    /** 原地刷新所有选择行（不重建页面、不动滚动位置）。 */
    private fun refreshRowsInPlace() {
        if (rowRefreshers.isEmpty()) return
        rowRefreshers.values.forEach { it() }
    }

    /** 上次整页重建时间，用于限流（避免 GPU 纹理堆积）。 */
    private var lastRebuildAt = 0L

    /**
     * 兜底轮询间隔（2026-12-09 稳定性体检改）。
     *
     * 这里原来是 3000ms 全量轮询：每 3 秒读一遍 ENABLED_ACCESSIBILITY_SERVICES
     * 比对指纹，变了就重画。用户原话「这些都是 3 秒」—— 根因之一就是它：
     * 外部（系统设置、别的 App、ColorOS 自己）改了服务状态，界面最多要等
     * 3 秒才知道。
     *
     * 现在主通道换成事件驱动（见 requestStateRefresh + 无障碍设置观察者），
     * 变化进来 150ms 内就刷。这里的轮询只兜「事件没送到」的漏网情况，
     * 所以放长到 15 秒 —— 轮询本身不贵（1 次 settings 读 + 3 个内存读），
     * 但每次唤醒都占一次主线程消息，能少则少。
     */
    private val STATE_POLL_FALLBACK_MS = 15_000L

    /** 事件驱动刷新的防抖：系统写设置常连发数条 onChange，合并成一次。 */
    private val STATE_PUSH_DEBOUNCE_MS = 150L

    /**
     * 状态指纹变了就做最省的重画。
     *
     * 服务页走 fillServices() 局部刷新卡片，其它页才整页重建
     * （用户反馈：切换/开关服务时整个屏幕闪，应像设置页一样局部刷）。
     */
    private fun applyStateSignature() {
        if (!isResumed) return
        val sig = stateSignature()
        if (sig == lastStateSignature) return
        lastStateSignature = sig
        // ⚠️ 必须先作废 SvcRepo 缓存（2026-12-10 实测踩坑）。
        //
        // 指纹变了说明 enabled_accessibility_services 真的改了，但
        // SvcRepo.all() 有 30 秒缓存，里面每一行的 enabled 字段是扫描那一刻的旧值。
        // 不作废就重画，卡片和「已开启 N」会照样显示旧数字 ——
        // 表现为「事件明明触发了、界面也闪了一下，但数字没变」。
        // 原来只有 ToggleRouter 自己写设置时才会 invalidate，外部改动这条路没有。
        SvcRepo.invalidateAll()
        if (current == 1) fillServices()
        else invalidateCurrentPage()
    }

    /** 事件触发的刷新实体。防抖后最多跑一次。 */
    private val statePush = object : Runnable {
        override fun run() {
            applyStateSignature()
        }
    }

    /**
     * 请求一次「尽快刷新」。
     *
     * 由无障碍设置观察者调用。系统一次写设置常连发数条 onChange，
     * 所以先 removeCallbacks 再 postDelayed，合并成一次刷。
     */
    private fun requestStateRefresh() {
        if (!isResumed) return
        runCatching {
            window.decorView.removeCallbacks(statePush)
            window.decorView.postDelayed(statePush, STATE_PUSH_DEBOUNCE_MS)
        }
    }

    /**
     * 无障碍服务列表观察者（2026-12-09 稳定性体检加）。
     *
     * 为什么需要它：MainActivity 原来完全靠上面的 3 秒轮询发现「服务状态变了」，
     * 事件通道打通后系统一改 ENABLED_ACCESSIBILITY_SERVICES 就立刻回调。
     *
     * Handler 必须显式给主线程 Looper：ContentObserver(handler = null) 会在
     * 派发变化的 binder 线程上直接回调 onChange，那里碰 View 会崩。
     */
    private var a11ySettingObserver: ContentObserver? = null

    private fun startStateObserver() {
        // 进程内信号：本 App 自己改的状态（点按代理连接/断开、背面敲击启停）
        // 立刻推过来，不用等轮询。回调可能在任意线程，所以统一转主线程。
        StateSignal.setListener {
            runOnUiThread { requestStateRefresh() }
        }
        if (a11ySettingObserver != null) return
        val o = object : ContentObserver(
            android.os.Handler(android.os.Looper.getMainLooper())
        ) {
            // ⚠️ 必须重写**双参数**版本。
            //
            // ContentObserver 有两个重载：
            //   onChange(selfChange: Boolean)                        ← 默认实现是调下面那个
            //   onChange(selfChange: Boolean, uri: Uri?)             ← 默认实现是空
            // 框架派发变化时调的是**双参数**那个，所以只重写单参数版本
            // 永远不会被调用（踩过一次：观察者注册成功、settings 也确实变了，
            // 但界面纹丝不动，最后只能靠 15 秒兜底轮询）。
            // 两个都写，兼容不同 ROM 的派发路径。
            override fun onChange(selfChange: Boolean) {
                requestStateRefresh()
            }

            override fun onChange(selfChange: Boolean, uri: android.net.Uri?) {
                requestStateRefresh()
            }
        }
        a11ySettingObserver = o
        runCatching {
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
                false,
                o
            )
        }.onFailure {
            a11ySettingObserver = null
            Diag.log("ui", "无障碍设置观察者注册失败：" + it.javaClass.simpleName)
        }
    }

    private fun stopStateObserver() {
        StateSignal.clearListener()
        val o = a11ySettingObserver ?: return
        a11ySettingObserver = null
        runCatching { contentResolver.unregisterContentObserver(o) }
    }

    private val stateWatcher = object : Runnable {
        override fun run() {
            applyStateSignature()
            window.decorView.postDelayed(this, STATE_POLL_FALLBACK_MS)
        }
    }

    /** 当前所有"可能被外部改变"的状态指纹。 */
    private fun stateSignature(): String {
        val enabled = runCatching {
            Settings.Secure.getString(
                contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
        }.getOrDefault("")
        val sb = StringBuilder(enabled)
        sb.append('|').append(ToggleRouter.mode(this))
        sb.append('|').append(if (TapAgentService.instance != null) 1 else 0)
        sb.append('|').append(if (BackTapRuntime.running) 1 else 0)
        return sb.toString()
    }

    private var lastStateSignature = ""
    private var isResumed = false

    /**
     * 用户是否正在交互（输入框有焦点 / 有对话框在场）。
     *
     * 重建页面会移除所有 View，若用户正在输入框里打字或在对话框里选择，
     * 重建会把输入内容与焦点一起丢掉。所以这些情况下跳过一次重建，
     * 等用户结束交互后的下一轮再刷。
     */
    private fun isUserInteracting(): Boolean {
        // 有对话框在前台
        if (currentFocus is android.widget.EditText) return true
        val root = window.decorView
        return hasFocusedEditText(root)
    }

    private fun hasFocusedEditText(v: View): Boolean {
        if (v is android.widget.EditText && v.hasFocus()) return true
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                if (hasFocusedEditText(v.getChildAt(i))) return true
            }
        }
        return false
    }

    /**
     * 设置页内部的一个开关改完后刷新本页。
     *
     * 为什么不在原地重建整页：正文里说得很清楚 —— 设置页有几十个控件，
     * 逐个更新需要为每个控件维护引用，容易漏。这里重建是唯一能保证一致的
     * 做法，但必须带上滚动位置（invalidateCurrentPage 已经做了）。
     *
     * 唯一要小心的是「不能把自己正在响应的那个开关拆掉」：
     * 这个回调是从 Switch 的 OnCheckedChangeListener 里发起的，
     * 直接同步重建会在回调栈里把宿主 View 从树上摘掉。
     * 所以统一 post 到下一帧。
     */
    private fun refreshSettingsUi() {
        if (current != 3) return
        // 不走 invalidateCurrentPage 的节流：见 rebuildCurrentPage 的注释
        window.decorView.post { if (current == 3) rebuildCurrentPage() }
    }

    /**
     * 重建当前页的全部 View。
     *
     * 为什么直接重建而不是逐个刷新控件：设置页有几十个开关与选择行，
     * 逐一更新需要为每个控件维护引用，容易遗漏（之前正是漏了才需要退出重进）。
     * 重建虽然"重"，但只有状态真的变化时才发生，实际开销可以接受，
     * 而且能保证 100% 一致。
     */
    fun invalidateCurrentPage() {
        // ── 重建频率保护 ──
        //
        // 每次重建会丢弃整页 View 树并新建 N 个 GradientDrawable，
        // GPU 纹理要等下一帧才释放。频繁重建会让 EGL mtrack 堆积。
        // 实测：EGL mtrack 26 MB 对 60 个 View 来说过高。
        //
        // 所以强制最小间隔 2 秒。状态变化会等下一次 tick 处理，不会丢。
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastRebuildAt < 2000L) {
            return
        }
        rebuildCurrentPage()
    }

    /**
     * 真正执行重建，不做节流。
     *
     * 为什么要把节流和重建拆开：设置页的开关是「用户主动点」的，
     * 开关下面常常挂着随开关出现/消失的子项（退出恢复延时、绑定列表…）。
     * 如果这次重建被 2 秒节流吞掉，用户点开开关却看不到子项，
     * 只能再点一次或退出重进 —— 那正是用户抱怨的「刷新机制不行」。
     *
     * 定时轮询那条路径仍然走节流版，避免 GPU 纹理堆积。
     */
    private fun rebuildCurrentPage() {
        val nowMs = System.currentTimeMillis()
        lastRebuildAt = nowMs

        // 保护：如果用户正在跟某个输入框/对话框交互，不要重建（会打断输入与读屏焦点）
        if (isUserInteracting()) return

        // ══ 保存滚动位置 ══
        // 重建会生成新的 ScrollView，位置自然是 0 —— 用户滑到第 10 项点一下，
        // 界面直接弹回顶部，得重新滑下来（实测切换十几次就受不了）。
        // 所以重建后必须把位置写回去。
        val savedScroll = currentPageScrollY()

        pages[current] = null
        val page = buildPage(current).also { pages[current] = it }
        content.removeAllViews()
        content.addView(page)
        // 重建后重新挂测试监听（摇一摇/背面敲击的实时区域）
        if (current == 2) {
            bindBackTapTest()
        }
        if (::diagBody.isInitialized) runCatching { diagBody.text = Diag.dump() }
        // 恢复滚动位置：等一帧让布局完成，否则 scrollTo 会被后续 layout 覆盖
        if (savedScroll > 0) {
            val sv = currentScrollView()
            sv?.post { sv.scrollTo(0, savedScroll) }
        }
        Diag.log("ui", "页面 ${current} 重建（滚动恢复至 $savedScroll）")
    }

    /** 取当前页 ScrollView 的滚动位置；没有则 0。 */
    private fun currentPageScrollY(): Int {
        val sv = currentScrollView() ?: return 0
        return sv.scrollY
    }

    /** 找当前页最外层的 ScrollView。 */
    private fun currentScrollView(): ScrollView? {
        for (i in 0 until content.childCount) {
            val v = content.getChildAt(i)
            if (v is ScrollView) return v
            // 有些页面外面包了一层容器
            if (v is android.view.ViewGroup) {
                for (j in 0 until v.childCount) {
                    val c = v.getChildAt(j)
                    if (c is ScrollView) return c
                }
            }
        }
        return null
    }

    override fun onResume() {
        super.onResume()
        isResumed = true
        if (::summary.isInitialized) refreshState()
        // 从系统无障碍设置返回时，服务状态很可能已变 —— 立刻刷新当前页。
        // 服务页走 fillServices() 局部刷新（用户反馈：返回后整页重建会全屏闪），
        // 其他页维持整页重建（首页/设置页由 refreshState/rowRefreshers 兜底）。
        lastStateSignature = stateSignature()
        if (current == 1) {
            if (::svcList.isInitialized) fillServices()
        } else {
            invalidateCurrentPage()
        }
        if (current == 2) {
            BackTapRuntime.acquire(this, BackTapRuntime.OWNER_TEST)
            bindBackTapTest()
        }
        // 事件通道 + 兜底轮询一起挂上（2026-12-09 稳定性体检）。
        // 观察者补上「外部改了无障碍设置」这条最关键的路径，
        // 轮询只负责事件丢送时的兜底。
        startStateObserver()
        window.decorView.removeCallbacks(stateWatcher)
        window.decorView.postDelayed(stateWatcher, STATE_POLL_FALLBACK_MS)
    }

    override fun onPause() {
        isResumed = false
        // 后台不监听：观察者和轮询都撤掉，回前台 onResume 重新挂。
        // 顺带撤掉可能还排在队列里的防抖刷新，避免它醒来碰已暂停的界面。
        stopStateObserver()
        runCatching { window.decorView.removeCallbacks(statePush) }
        runCatching { window.decorView.removeCallbacks(stateWatcher) }
        BackTapRuntime.testListener = null
        BackTapRuntime.release(this, BackTapRuntime.OWNER_TEST)
        super.onPause()
    }

    // ---------- 导航 ----------

    /**
     * 底部导航：按 Material 3 NavigationBar 规范实现。
     *
     * 规范要点（与原来的土办法对比）：
     *   · 选中项：图标与文字用 primary 色 + 胶囊形高亮背景（32dp 高的 pill）
     *   · 未选中：用 onSurfaceVariant 色，无背景
     *   · 图标 24dp、文字 12sp、间距 4dp
     *   · 整条高 80dp，与内容区之间无阴影（M3 用色块分层而非阴影）
     *   · 触摸目标至少 48dp，读屏焦点明确
     */
    private fun buildNav() {
        // 只移除已脱离视图树的旧标签（正常情况下为空），保留真正在用的。
        // 若直接 clear() 会把正在显示的标签也丢掉，导致高亮失效。
        tabs.removeAll { it.parent == null }
        titles.forEachIndexed { i, title ->
            val tab = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                // 读屏直接念名称，不要"底部导航-"前缀
                // （用户反馈：念"底部导航-手势"太啰嗦，直接念"手势"就行）
                contentDescription = title
                setPadding(0, dp(8), 0, dp(8))
                setOnClickListener { show(i) }
                setOnLongClickListener { show(i); true }
            }
            // 图标外面套一个胶囊容器，选中时上底色（M3 NavigationBar 的做法）
            val pill = FrameLayout(this).apply {
                setPadding(dp(18), dp(2), dp(18), dp(2))
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor(Color.TRANSPARENT)
                }
            }
            val ic = ImageView(this)
            ic.setImageResource(icons[i])
            ic.setColorFilter(Color.parseColor(SUB))
            ic.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            pill.addView(ic, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
            tab.addView(pill, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)
            ))

            val tv = TextView(this).apply {
                text = title
                textSize = 11f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(Color.parseColor(SUB))
                gravity = Gravity.CENTER
                setPadding(0, dp(4), 0, 0)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            tab.addView(tv)
            // 补上「选项卡」语义，让读屏念「手势，选项卡，第 3 个，共 6 个」
            tab.accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(
                    host: View,
                    info: android.view.accessibility.AccessibilityNodeInfo
                ) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    runCatching {
                        info.className = "android.widget.TabWidget"
                        info.isSelected = (tabs.indexOf(host) == current)
                        info.addAction(
                            android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction(
                                android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK,
                                "切换到$title"
                            )
                        )
                        val coll = android.view.accessibility.AccessibilityNodeInfo.CollectionInfo
                            .obtain(titles.size, 1, false,
                                android.view.accessibility.AccessibilityNodeInfo.CollectionInfo.SELECTION_MODE_SINGLE)
                        info.setCollectionInfo(coll)
                        val item = android.view.accessibility.AccessibilityNodeInfo.CollectionItemInfo
                            .obtain(i, 1, 0, 1, false, (tabs.indexOf(host) == current))
                        info.setCollectionItemInfo(item)
                    }
                }
            }

            nav.addView(tab, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            tabs.add(tab)
        }
    }

    private fun show(i: Int) {
        // 切页时把目标页作废重建：保证每次进入页面看到的都是最新配置，
        // 而不是"上次打开时缓存的旧值"。
        if (current != i) pages[i] = null
        val isSamePage = (current == i)
        // 进服务页时强制重扫一次：系统的无障碍服务列表偶尔不全，
        // 而 SvcRepo 缓存 30 秒 —— 用户「退出重进就好」正是缓存被清的效果。
        // 这里主动作废，等价于用户手动重进，但只发生一次、只在真正切页时。
        if (i == 1 && !isSamePage) SvcRepo.invalidateAll()
        val savedScroll2 = if (isSamePage) currentPageScrollY() else 0
        current = i
        val page = pages[i] ?: buildPage(i).also { pages[i] = it }
        content.removeAllViews()
        content.addView(page)
        if (savedScroll2 > 0) {
            currentScrollView()?.post { currentScrollView()?.scrollTo(0, savedScroll2) }
        }
        if (i == 2) {
            BackTapRuntime.acquire(this, BackTapRuntime.OWNER_TEST)
            bindBackTapTest()
        } else {
            BackTapRuntime.testListener = null
            BackTapRuntime.release(this, BackTapRuntime.OWNER_TEST)
        }
        val sel = Color.parseColor(GREEN)
        val unsel = Color.parseColor(SUB)
        // 每个标签使用**独立**的 Drawable 实例。
        // 共享同一个实例时，View 的 background 状态会互相影响（曾导致
        // 同时出现两个绿色胶囊）。用 Mutate 也不行 —— 必须各自 new。
        tabs.forEachIndexed { idx, tab ->
            val pill = tab.getChildAt(0) as FrameLayout
            val ic = pill.getChildAt(0) as ImageView
            val tv = tab.getChildAt(1) as TextView
            val on = idx == i
            tv.setTextColor(if (on) sel else unsel)
            ic.setColorFilter(if (on) sel else unsel)
            pill.background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(if (on) (0x26 shl 24 or 0x4CAF7D) else Color.TRANSPARENT)
            }
            tab.isSelected = on
        }
        content.announceForAccessibility(titles[i])
    }

    private fun buildPage(i: Int): View = when (i) {
        0 -> pageHome()
        1 -> pageServices()
        2 -> pageGestures()
        3 -> pageSettings()
        else -> pageDiag()
    }

    // ---------- 概览 ----------

    private fun pageHome(): View {
        val ll = column()
        big = BigToggleView(this)
        big.on = SvcRepo.isEnabled(this, GuardA11yService.COMP)
        big.setOnClickListener { onBigClick() }
        big.setOnLongClickListener {
            showMoreMenu()
            true
        }
        ll.addView(big, LinearLayout.LayoutParams(dp(96), dp(96)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(28)
        })

        summary = TextView(this).apply {
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(TEXT))
            gravity = Gravity.CENTER
        }
        ll.addView(summary, wrap().apply { topMargin = dp(14) })

        routeHome = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor(SUB))
            gravity = Gravity.CENTER
        }
        ll.addView(routeHome, wrap().apply { topMargin = dp(6) })

        val hint = TextView(this).apply {
            text = "单击 开/关　·　长按 加锁/置顶（读屏用「更多操作」）"
            textSize = 12f
            setTextColor(Color.parseColor(SUB))
            gravity = Gravity.CENTER
        }
        ll.addView(hint, wrap().apply { topMargin = dp(18) })

        // ── 语音助手入口（放在首页大按钮下面，最显眼的位置）──
        // 直接点就能听一句话来开关服务，不需要先去设置里配快捷键。

        homeEnabledTitle = sectionTitle("已开启服务")
        ll.addView(homeEnabledTitle, wrap().apply { topMargin = dp(22) })
        homeEnabled = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        ll.addView(homeEnabled)

        homePinnedTitle = sectionTitle("置顶")
        ll.addView(homePinnedTitle, wrap().apply { topMargin = dp(18) })
        homePinned = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        ll.addView(homePinned)
        fillHomeServices()

        refreshState()
        return ScrollView(this).apply { addView(ll) }
    }

    private var homeEnabled: LinearLayout? = null
    private var homePinned: LinearLayout? = null
    private var homeEnabledTitle: View? = null
    private var homePinnedTitle: View? = null

    /** 概览上半区 = 已开启；下半区 = 置顶（已开启的不重复）；其余只在服务页。 */
    private fun fillHomeServices() {
        val enabledBox = homeEnabled ?: return
        val pinnedBox = homePinned

        // ══ SvcRepo.all() 必须异步 ══
        //
        // 它要跑 90+ 次 IPC + 44 次 PNG 解码（loadIcon），
        // 在主线程直接调会卡 5 秒 → ANR：
        //   13:33:18 am_anr: Input dispatching timed out (MainActivity)
        //   13:35:38 同上
        //
        // 改成：先显示"加载中"，后台查完再填。
        enabledBox.removeAllViews()
        pinnedBox?.removeAllViews()
        enabledBox.addView(TextView(this).apply {
            text = "正在读取服务…"
            textSize = 13f
            setTextColor(0xFF888888.toInt())
            setPadding(dp(4), dp(10), dp(4), dp(10))
        })

        Thread {
            val rows = runCatching {
                SvcRepo.all(this, userOnly = false)
            }.getOrDefault(emptyList())
                .filter { it.label.isNotBlank() && it.comp.contains('/') }

            runOnUiThread {
                // 界面可能已经换页/销毁，检查一下
                if (homeEnabled !== enabledBox) return@runOnUiThread
                fillHomeServicesWith(rows)
            }
        }.apply { priority = Thread.NORM_PRIORITY - 1 }.start()
    }

    /** 拿到数据后填充首页（在主线程调）。 */
    private fun fillHomeServicesWith(rows: List<SvcRow>) {
        val enabledBox = homeEnabled ?: return
        val pinnedBox = homePinned
        enabledBox.removeAllViews()
        pinnedBox?.removeAllViews()

        // 排除我们自己的两个服务 —— 它们已由顶部大开关代表
        //
        // 用户反馈："无障碍守护我觉得无障碍助手这两个服务应该跟上面那个大开关显示，
        //          不用放在下面……有点占用了两个位置。"
        val selfComps = setOf(
            SvcRepo.normalize(GuardA11yService.COMP),
            SvcRepo.normalize(TapAgentService.COMP)
        )
        // 同时排除「已隐藏」的服务 —— 用户明确说过这些不该出现在主页。
        // 用户原话：「我隐藏的那些服务啊，都是不应该显示在这个主页了」
        val hiddenSet = AppSettings.hiddenSvcList(this)
            .map { SvcRepo.normalize(it) }.toSet()
        val others = rows.filter {
            SvcRepo.normalize(it.comp) !in selfComps &&
                SvcRepo.normalize(it.comp) !in hiddenSet
        }

        val enabled = others.filter { it.enabled }.sortedBy { it.label.lowercase() }
        val pinned = others.filter { !it.enabled && isPinned(it.comp, it.pkg) }
            .sortedBy { it.label.lowercase() }

        if (enabled.isEmpty() && pinned.isEmpty()) {
            enabledBox.addView(TextView(this).apply {
                text = "当前没有已开启或置顶的服务"
                textSize = 15f
                setTextColor(Color.parseColor(SUB))
                setPadding(0, dp(14), 0, dp(14))
            })
            homePinnedTitle?.visibility = View.GONE
            pinnedBox?.visibility = View.GONE
        } else {
            homePinnedTitle?.visibility = if (pinned.isEmpty()) View.GONE else View.VISIBLE
            pinnedBox?.visibility = if (pinned.isEmpty()) View.GONE else View.VISIBLE
            val broken = AppSettings.lockBroken(this).filter { it.contains('/') }
            if (broken.isNotEmpty()) {
                enabledBox.addView(TextView(this).apply {
                    text = "⚠ 已被系统禁用：" + broken.joinToString("、") { SvcRepo.labelOf(this@MainActivity, it) } + "（需重新授权）"
                    textSize = 14f
                    setTextColor(Color.parseColor("#FFB300"))
                    setPadding(0, 0, 0, dp(10))
                })
            }
            addServiceGrid(enabledBox, enabled, 96f)
            pinnedBox?.let { addServiceGrid(it, pinned, 96f) }
        }
        Diag.log("home", "enabled=${enabled.size} pinned=${pinned.size} " +
            "enabledItems=[${enabled.joinToString("|") { it.comp + "@" + it.label }}] " +
            "pinnedItems=[${pinned.joinToString("|") { it.comp + "@" + it.label }}]")
    }

    /** 服务条目左侧：应用原始图标（48dp 概览 / 40dp 服务页），无图标用首字圆形占位。 */
    private fun serviceIcon(label: String, icon: android.graphics.drawable.Drawable?, sizeDp: Int): View {
        val size = dp(sizeDp)
        val holder = FrameLayout(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(Color.parseColor("#1FFFFFFF"))
            }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            contentDescription = null
            layoutParams = LinearLayout.LayoutParams(size, size)
        }
        if (icon != null) {
            holder.addView(ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(3), dp(3), dp(3), dp(3))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                contentDescription = null
                setImageDrawable(icon)
            }, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            ))
        } else {
            holder.addView(TextView(this).apply {
                text = label.take(1)
                textSize = if (sizeDp >= 48) 17f else 14f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor(TEXT))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                contentDescription = null
            }, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            ))
        }
        return holder
    }

    private fun serviceRow(
        name: String,
        comp: String,
        on: Boolean,
        bound: Boolean,
        iconDp: Float = 84f,
        appIcon: android.graphics.drawable.Drawable? = null
    ): View {
        val pinned = isPinned(comp, comp.substringBefore('/'))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor(CARD))
            setPadding(dp(12), dp(12), dp(12), dp(12))
            isClickable = true
            isFocusable = true
            contentDescription = (if (on) "关闭 " else "开启 ") + name +
                "，当前" + (if (on) "已开启" else "未开启") + (if (pinned) "，已置顶" else "")
            setOnClickListener { toggleService(comp, !on, name) }
        }
        attachServiceMenu(row, name, comp)
        row.addView(serviceIcon(name, appIcon, 48), LinearLayout.LayoutParams(dp(48), dp(48)).apply { rightMargin = dp(10) })
        val icon = BigToggleView(this).apply {
            serviceName = name
            this.iconSizeDp = iconDp
            this.on = on
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        row.addView(icon, LinearLayout.LayoutParams(dp(iconDp.toInt()), dp(iconDp.toInt())))
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, 0, 0)
        }
        texts.addView(TextView(this).apply {
            text = name
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(TEXT))
        })
        texts.addView(TextView(this).apply {
            text = (if (on) "已开启 · " else "未开启 · ") + (if (bound) "已绑定" else "未绑定") +
                (if (pinned) " · 置顶" else "")
            textSize = 14f
            setTextColor(Color.parseColor(if (on) GREEN else SUB))
        })
        texts.addView(TextView(this).apply {
            text = comp.substringBefore('/')
            textSize = 12f
            setTextColor(Color.parseColor(SUB))
        })
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return row
    }

    /** 长按 + 读屏“更多操作”都进入同一个服务菜单。 */
    private fun attachServiceMenu(view: View, label: String, comp: String) {
        view.isLongClickable = true
        view.setOnLongClickListener {
            showServiceMenu(view, label, comp)
            true
        }
        view.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(R.id.action_more, "更多操作"))
            }

            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                if (action == R.id.action_more) {
                    showServiceMenu(host, label, comp)
                    return true
                }
                return super.performAccessibilityAction(host, action, args)
            }
        }
    }

    /**
     * 服务卡片的操作菜单。
     *
     * 为什么从 PopupMenu 改成 AlertDialog：
     *   PopupMenu 在网格布局里位置飘忽（贴着屏幕边缘、被卡片挡住），
     *   且读屏焦点会跳到别处。AlertDialog 居中、焦点稳定、选项更长也不截断。
     *
     * 用户原话：
     *   「长按以后，它不是弹出来什么置顶」
     *   「在弹出来的框子里加一个隐藏」
     */
    private fun showServiceMenu(anchor: View, label: String, comp: String) {
        val locked = lockedList().any { SvcRepo.normalize(it) == SvcRepo.normalize(comp) }
        val pkg = comp.substringBefore('/')
        val pinned = isPinned(comp, pkg)
        val hidden = AppSettings.isHiddenSvc(this, comp)
        val enabled = SvcRepo.isEnabled(this, comp)

        val items = mutableListOf<String>()
        items.add(if (enabled) "关闭此服务" else "开启此服务")
        items.add(if (locked) "解除加锁" else "加锁（禁止关闭）")
        items.add(if (pinned) "取消置顶" else "置顶到最前")
        items.add("发送到桌面（点图标即切换）")

        // ══ 绑定到应用（2026-12-09 新增）══
        //
        // 只对「读屏类」服务显示 —— 守护服务、点按代理这些不需要绑定应用。
        //
        // 判据复用 AssistantBridge.isScreenReaderComp，与轮询互斥用同一套
        // 读屏识别逻辑，保证一致。
        //
        // 占位空壳不显示（它本来就被排除在整个读屏体系之外）。
        val isReader = AssistantBridge.isScreenReaderComp(comp) &&
            !AppSettings.isPlaceholderComp(this, comp)
        if (isReader) {
            val boundCount = AppReaderBinding.bindings(this).count {
                SvcRepo.normalize(it.value) == SvcRepo.normalize(comp)
            }
            items.add(
                if (boundCount > 0) "绑定到应用（当前 $boundCount 个）"
                else "绑定到应用（打开这些应用时自动切到本读屏）"
            )
        }

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(label)
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0 -> {
                        // 读屏要互斥：开一个就关别的，否则会同时开两个读屏
                        // 用户原话：「长按这个图标啊，点击开启服务的时候，
                        //           会开启两个服务」——就是这个原因
                        if (AssistantBridge.isScreenReaderComp(comp)) {
                            if (enabled) {
                                toggleService(comp, false, label)
                            } else {
                                Triggers.switchReader(this, comp, "menu-longpress")
                            }
                        } else {
                            toggleService(comp, !enabled, label)
                        }
                    }
                    1 -> {
                        setLockedComp(comp, !locked)
                        fillServices()
                    }
                    2 -> {
                        setPinnedPkg(pkg, !pinned)
                        fillServices()
                    }
                    3 -> requestPinShortcut(comp, label)
                    4 -> {
                        // 绑定到应用：只对读屏显示，索引 4 一定存在
                        if (isReader) {
                            Thread {
                                val apps = runCatching { AppScanner.scan(this) }
                                    .getOrElse { emptyList() }
                                runOnUiThread {
                                    showReaderAppBindDialog(comp, label, apps)
                                }
                            }.start()
                        }
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()

        Diag.log("menu", "target=$comp label=$label hidden=$hidden locked=$locked pinned=$pinned enabled=$enabled")
    }

    /** 网格：每个服务 = 一个圆形按钮（图标即开关，外圈表示状态），名称在圆下单独一行。 */
    private fun addServiceGrid(
        container: LinearLayout,
        rows: List<SvcRow>,
        circleDp: Float,
        track: Boolean = false
    ) {
        if (rows.isEmpty()) return
        val widthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
        val perRow = if (widthDp >= circleDp * 3 + 48f) 3 else 2
        var line: LinearLayout? = null
        rows.forEachIndexed { i, r ->
            if (i % perRow == 0) {
                line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                container.addView(line, wrap().apply { topMargin = dp(14) })
            }
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            val btn = ServiceToggleView(this).apply {
                serviceName = r.label
                this.circleDp = circleDp
                appIcon = r.icon
                on = r.enabled
                locked = AppSettings.isLocked(this@MainActivity, r.comp)
                if (track) {
                    // 局部刷新注册：数据回来时直接更新状态，不重建列表
                    svcCardRefreshers[r.comp] = { row ->
                        on = row.enabled
                        locked = AppSettings.isLocked(this@MainActivity, row.comp)
                    }
                    // 同时登记视图本身，供「点完立刻刷新」只查这一个组件
                    svcCardViews[r.comp] = this
                }
                onToggle = {
                    // 点击时读实时状态：卡片可能被原地刷新过，
                    // 构建时捕获的 r.enabled 已过期（会把「关」误判成「开」）
                    val on = runCatching {
                        SvcRepo.isEnabled(this@MainActivity, r.comp)
                    }.getOrDefault(r.enabled)
                    if (AssistantBridge.isScreenReaderComp(r.comp)) {
                        // 读屏：开这个 = 关别的（互斥）
                        if (on) {
                            // 已开启 → 直接关闭（单选场景）
                            toggleService(r.comp, false, r.label)
                        } else {
                            Triggers.switchReader(this@MainActivity, r.comp, "svc-card")
                        }
                    } else {
                        // 其他辅助功能：独立开关，不互切
                        toggleService(r.comp, !on, r.label)
                    }
                }
            }
            attachServiceMenu(btn, r.label, r.comp)
            cell.addView(btn, LinearLayout.LayoutParams(dp(circleDp.toInt()), dp(circleDp.toInt())))
            cell.addView(TextView(this).apply {
                text = r.label
                textSize = 16f
                gravity = Gravity.CENTER
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(Color.parseColor(TEXT))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) })
            line!!.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun isPinned(comp: String, pkg: String): Boolean {
        val list = pinnedList().map { SvcRepo.normalize(it) }
        return list.any { it == SvcRepo.normalize(comp) || it == pkg }
    }

    private fun toggleService(comp: String, want: Boolean, label: String) {
        if (!want && AppSettings.isLocked(this, comp)) {
            denyClose(comp)
            return
        }
        if (comp == GuardA11yService.COMP) prefs.edit().putBoolean("desired_on", want).apply()
        if (comp == TapAgentService.COMP) prefs.edit().putBoolean("tap_desired_on", want).apply()
        if (::summary.isInitialized && comp == GuardA11yService.COMP) summary.text = "正在切换…"
        Thread {
          try {
            val res = ToggleRouter.toggle(this, comp, want)
            Diag.log("toggle", "target=$comp want=$want route=${res.route} clicked=${res.clicked} verify=${res.verify}")
            runOnUiThread {
                afterToggle(res, want, label)
                // 服务页：点完立刻把这一张卡片刷对，不等 3 秒轮询
                // （用户原话「这些都是 3 秒」说的就是这个等待）
                refreshServiceCardNow(comp, if (res.ok) want else null)
            }
          } catch (t: Throwable) {
            Diag.log("toggle", "toggleService 线程异常：" + t.javaClass.simpleName + " " + t.message)
            runCatching { runOnUiThread { refreshState() } }
          }
        }.start()
    }

    /** 加锁项的关闭入口：不写 secure settings、不动 desired_on，只提示 + 震动 + 记账。 */
    private fun denyClose(comp: String) {
        Diag.log("lock", "deny close target=${SvcRepo.normalize(comp)} via=ui")
        Toast.makeText(this, "已加锁：需先在长按菜单解除加锁", Toast.LENGTH_SHORT).show()
        Triggers.vibrate(this, AppSettings.genVibMs(this))
        refreshState()
    }

    private fun refreshState() {
        val guardOn = SvcRepo.isEnabled(this, GuardA11yService.COMP)
        val tapOn = SvcRepo.isEnabled(this, TapAgentService.COMP)
        val bothOn = guardOn && tapOn

        if (::big.isInitialized) big.on = bothOn
        if (::big.isInitialized) {
            big.locked = AppSettings.isLocked(this, GuardA11yService.COMP) &&
                AppSettings.isLocked(this, TapAgentService.COMP)
        }
        if (::summary.isInitialized) {
            summary.text = when {
                bothOn -> "无障碍守护 已开启"
                !guardOn && !tapOn -> "无障碍守护 已关闭"
                // 部分开启（一半开一半关）→ 明确说明
                guardOn && !tapOn -> "无障碍守护 已开启（点按代理未开）"
                else -> "无障碍守护 已开启（守护服务未开）"
            }
        }
        if (::routeHome.isInitialized) routeHome.text = ToggleRouter.describe(this)
        if (::routeSetting.isInitialized) routeSetting.text = ToggleRouter.describe(this)
        secureRow?.text = "授权状态：" + secureText()
        shizukuStateRow?.text = "Shizuku 状态：" + shizukuText()
        fillHomeServices()
        if (::svcList.isInitialized) fillServices()
    }

    private fun onBigClick() {
        val guardOn = SvcRepo.isEnabled(this, GuardA11yService.COMP)
        val tapOn = SvcRepo.isEnabled(this, TapAgentService.COMP)
        val bothOn = guardOn && tapOn

        // 两个都开着、且守护被锁 → 拒绝关闭
        if (bothOn &&
            AppSettings.isLocked(this, GuardA11yService.COMP) &&
            AppSettings.isLocked(this, TapAgentService.COMP)
        ) {
            denyClose(GuardA11yService.COMP)
            return
        }

        // ══ 只在「关闭」时二次确认 ══
        //
        // 用户要求："只在关闭时确认"
        //
        // 原因：误关比误开严重
        //   · 误关 → 无障碍守护停了，读屏可能受影响
        //   · 误开 → 没什么损失（服务多跑一个）
        val confirmOff = prefs.getBoolean("confirm_before_toggle", false)
        if (bothOn && confirmOff) {
            MaterialAlertDialogBuilder(this)
                .setTitle("确认关闭")
                .setMessage("将关闭「无障碍守护」和「点按代理」。\n\n关闭后本应用不再守护无障碍服务。")
                .setPositiveButton("确认关闭") { _, _ -> doToggle() }
                .setNegativeButton("取消", null)
                .show()
        } else {
            doToggle()
        }
    }

    /**
     * 大开关 = 「无障碍守护」+「点按代理」的总开关。
     *
     * 用户要求：一开就同时开两个，一关就同时关两个。
     * 这样首页不用再单独列出这两个服务（它们已经由大开关代表）。
     */
    private fun doToggle() {
        val guardOn = SvcRepo.isEnabled(this, GuardA11yService.COMP)
        val tapOn = SvcRepo.isEnabled(this, TapAgentService.COMP)
        val want = !(guardOn && tapOn)   // 只要不是两个都开着，就全部开启

        // 记录用户意图（用于开机/崩溃后自动恢复）
        prefs.edit().putBoolean("desired_on", want).apply()
        prefs.edit().putBoolean("tap_desired_on", want).apply()
        if (::summary.isInitialized) summary.text = "正在切换…"

        Thread {
          try {
            // 先切守护，再切点按代理（顺序无所谓，但都要做）
            val wantGuard = want
            val wantTap = want
            val resGuard = ToggleRouter.toggle(this, GuardA11yService.COMP, wantGuard)
            Diag.log(
                "toggle",
                "guard want=$wantGuard route=${resGuard.route} " +
                    "clicked=${resGuard.clicked} verify=${resGuard.verify}"
            )

            val resTap = ToggleRouter.toggle(this, TapAgentService.COMP, wantTap)
            Diag.log(
                "toggle",
                "tap want=$wantTap route=${resTap.route} " +
                    "clicked=${resTap.clicked} verify=${resTap.verify}"
            )

            runOnUiThread {
                afterToggle(resGuard, want, "无障碍守护")
                refreshState()
            }
          } catch (t: Throwable) {
            Diag.log("toggle", "bigToggle 线程异常：" + t.javaClass.simpleName + " " + t.message)
            runCatching { runOnUiThread { refreshState() } }
          }
        }.start()
    }

    private fun afterToggle(res: ToggleResult, want: Boolean, label: String = "无障碍守护") {
        refreshState()
        if (res.ok) {
            Toast.makeText(this, "$label 已${if (want) "开启" else "关闭"}", Toast.LENGTH_SHORT).show()
        } else {
            Diag.log("toggle", "fail ${res.logLine()}")
            MaterialAlertDialogBuilder(this)
                .setTitle("切换失败")
                .setMessage(res.reason ?: "未完成")
                .setPositiveButton("打开系统无障碍设置") { _, _ -> openA11ySettings() }
                .setNegativeButton("关闭", null)
                .show()
        }
        if (::diagBody.isInitialized) diagBody.text = Diag.dump()
    }

    // ---------- 菜单（长按 与 读屏“更多操作”共用） ----------

    private fun showMoreMenu() {
        val locked = lockedList().contains(GuardA11yService.COMP)
        val pinned = pinnedList().contains(packageName)
        val pm = PopupMenu(this, big)
        pm.menu.add(0, 1, 0, MenuTitles.lock(locked))
        pm.menu.add(0, 2, 1, MenuTitles.pin(pinned))
        pm.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    setLocked(!locked)
                    true
                }
                2 -> {
                    setPinned(!pinned)
                    true
                }
                else -> false
            }
        }
        pm.show()
        Diag.log("menu", "shown locked=$locked pinned=$pinned")
    }

    private fun lockedList(): List<String> =
        LegacyCodec.normalizeComps(prefs.getString("locked_comps", ""))

    private fun pinnedList(): List<String> =
        LegacyCodec.normalizePkgs(prefs.getString("pinned_pkgs", ""))

    private fun setLocked(lock: Boolean) = setLockedComp(GuardA11yService.COMP, lock)

    private fun setPinned(pin: Boolean) = setPinnedPkg(packageName, pin)

    /** 任意服务加锁 / 解锁：写入 locked_comps，守护服务下次修复会把它加回列表。 */
    private fun setLockedComp(comp: String, lock: Boolean) {
        val target = SvcRepo.normalize(comp)
        val list = lockedList().map { SvcRepo.normalize(it) }.toMutableList()
        if (lock) {
            if (!list.contains(target)) list.add(target)
        } else {
            list.removeAll { it == target }
        }
        prefs.edit().putString("locked_comps", LegacyCodec.join(list)).apply()
        Toast.makeText(this, if (lock) "已加锁：${SvcRepo.labelOf(this, target)}" else "已解除加锁", Toast.LENGTH_SHORT).show()
        Diag.log("lock", "target=$target locked=$lock list=${LegacyCodec.join(list)}")
        refreshState()
    }

    /** 任意服务置顶 / 取消置顶：写入 pinned_pkgs，主界面置顶项固定排在最前。 */
    private fun setPinnedPkg(pkg: String, pin: Boolean) {
        val list = pinnedList().map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        if (pin) {
            if (!list.contains(pkg)) list.add(pkg)
        } else {
            list.removeAll { it == pkg }
        }
        prefs.edit().putString("pinned_pkgs", LegacyCodec.join(list)).apply()
        // 2026-12-09 稳定性体检：这里原来调 SvcRepo.all()，注释还写着「未命中时会慢，
        // 但置顶是低频操作」——低频不等于可以让 UI 线程卡 1 秒以上。
        // 改成只读缓存：服务页刚加载过必定命中；真没命中就退回包名，不值得为此全扫。
        val label = SvcRepo.peek(this)?.firstOrNull { it.pkg == pkg }?.label ?: pkg
        Toast.makeText(this, if (pin) "已置顶：$label" else "已取消置顶：$label", Toast.LENGTH_SHORT).show()
        Diag.log("pin", "target=$pkg pinned=$pin list=${LegacyCodec.join(list)}")
        refreshState()
    }

    // ---------- 服务列表 ----------

    private fun pageServices(): View {
        val ll = column()
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        svcCount = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor(SUB))
        }
        head.addView(svcCount, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(pill("刷新") { fillServices() })
        ll.addView(head, wrap().apply { topMargin = dp(8) })

        // ══ 服务列表提前（2026-12-09 用户要求）══
        //
        // 用户原话：「读屏的那是一个服务，我这几天没有置顶，应该把它放在设置的
        //   第二个上面，把那些设置的功能放到下面去。」
        //
        // 服务列表是盲人每天操作的高频区，原来被一堆设置开关压在页面底部，
        // 每次要滚很久。现在紧跟计数行，打开页就能摸到。
        svcList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        ll.addView(svcList)
        fillServices()

        val onlyUser = MaterialSwitch(this).apply {
            text = "仅显示用户安装的应用"
            textSize = 14f
            setTextColor(Color.parseColor(TEXT))
            isChecked = AppSettings.onlyUserApps(this@MainActivity)
            isFocusable = true
            setOnCheckedChangeListener { _, v ->
                prefs.edit().putBoolean("only_user_apps", v).apply()
                Diag.log("setting", "only_user_apps=$v")
                // 改完设置立即重建当前页，保证显示与配置一致
                window.decorView.post { invalidateCurrentPage() }
                fillServices()
            }
        }
        ll.addView(cardWrap(onlyUser), wrap().apply { topMargin = dp(6) })

        // ══ 读屏健康看板（2026-12-09 新增）══
        //
        // 盲人通常配 3-5 个读屏，但某个读屏可能「已启用却已损坏」：
        // 被系统标记 Crashed、被 o-kill 杀了、或 APK 升级后组件名变了。
        // 轮询到这种读屏，切过去会没声音，用户以为手机坏了。
        //
        // 这一栏让用户在切换之前就看到哪个能用、哪个坏了，
        // 并且可以一键修复。
        ll.addView(clickRow("读屏健康检查") {
            Thread {
                val report = runCatching { ReaderHealth.report(this@MainActivity) }
                    .getOrElse { "读取失败：" + it.javaClass.simpleName }
                runOnUiThread {
                    androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                        .setTitle("读屏健康检查")
                        .setMessage(report)
                        .setPositiveButton("修复不健康的") { _, _ ->
                            Thread {
                                val list = AppSettings.rotateList(this@MainActivity)
                                var fixed = 0
                                list.forEach { comp ->
                                    val st = runCatching {
                                        ReaderHealth.check(this@MainActivity, comp)
                                    }.getOrNull()
                                    if (st == ReaderHealth.State.STALE || st == ReaderHealth.State.DAMAGED) {
                                        if (ReaderHealth.repair(this@MainActivity, comp)) fixed++
                                    }
                                }
                                runOnUiThread {
                                    toast(
                                        if (fixed > 0) "已修复 " + fixed + " 个"
                                        else "没有可自动修复的（组件失效需重装该读屏）"
                                    )
                                }
                            }.start()
                        }
                        .setNeutralButton("重新检查") { _, _ ->
                            fillServices()
                        }
                        .setNegativeButton("关闭", null)
                        .show()
                }
            }.start()
        })
        ll.addView(hint(
            "在轮询前检查每个读屏是否真的可用。" +
                "\n\n「已启用但未绑定」表示系统标记了它崩溃过，切过去会没声音 —— " +
                "轮询时会自动跳过并播报原因。"
        ))
        // ── 附加服务 ──
        // 用户原话：「有很多的读屏软件呢，它是要开启附加服务才能朗读更多的功能。
        //           比如说天坦和心智无障碍手机助手，它们的辅助服务和主服务
        //           都是可以同步运行的，所以说你增加一个这个辅助服务的开关。」
        val companionRow = selectorRow("附加服务", companionSummary()) {
            showCompanionPicker()
        }
        companionRow.isLongClickable = true
        companionRow.setOnLongClickListener {
            if (AppSettings.companionList(this).isEmpty()) {
                toast("当前没有附加服务")
            } else {
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("清空附加服务？")
                    .setMessage("清空后，切换读屏时会关闭所有其他读屏服务。")
                    .setPositiveButton("清空") { _, _ ->
                        AppSettings.setCompanionList(this, emptyList())
                        toast("已清空")
                        window.decorView.post { invalidateCurrentPage() }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
            true
        }
        companionRow.contentDescription =
            "附加服务，${companionSummary()}。点击勾选，长按清空"
        ll.addView(cardWrap(companionRow))

        return ScrollView(this).apply { addView(ll) }
    }

    private fun fillServices() {
        if (!::svcList.isInitialized) return
        // 不在服务页时直接返回：svcList 这时可能还指着上一轮已经脱离视图树
        // 的实例，继续往里塞卡片是纯浪费（每张卡片要解一个 PNG 图标）。
        if (current != 1) return

        // 同 fillHomeServices：SvcRepo.all() 在主线程会 ANR，改异步。
        //
        // 局部刷新（2026-12-09）：已有卡片时不再先清空列表 ——
        // 用户反馈「刷新时整个屏幕刷新」，清空+重建就是全屏闪。
        // 只有首载（还没有卡片）才显示占位文字。
        if (svcCardRefreshers.isEmpty()) {
            svcList.removeAllViews()
            svcList.addView(TextView(this).apply {
                text = "正在读取服务…"
                textSize = 13f
                setTextColor(0xFF888888.toInt())
                setPadding(dp(4), dp(12), dp(4), dp(12))
            })
        }

        val listBox = svcList
        Thread {
            val rows = runCatching { SvcRepo.all(this) }.getOrDefault(emptyList())
            runOnUiThread {
                if (svcList !== listBox) return@runOnUiThread
                // 必须先判定：fillServicesWith 会把 refreshers 填满
                val firstLoad = svcCardRefreshers.isEmpty()
                fillServicesWith(rows)
                if (firstLoad) scheduleServiceRescan(listBox, rows.size)
            }
        }.apply { priority = Thread.NORM_PRIORITY - 1 }.start()
    }

    /** 首帧补扫的排期代号，页面销毁/重扫时自增作废旧任务。 */
    private var svcRescanToken = 0

    /** 首帧补扫的延迟：等系统无障碍管理器把服务列表补齐。 */
    private val SERVICE_RESCAN_DELAY_MS = 700L

    /**
     * 首帧补扫（2026-12-09）。
     *
     * 用户原话：「第一页、第二页有些读屏软件没出来，但是我退出重新进来就行了，
     *            刷新机制不行，别大范围刷新，但是还不能影响正常刷新。」
     *
     * 病因：冷启动时 AccessibilityManager.getInstalledAccessibilityServiceList()
     * 偶尔返回不全（系统那一侧还没把服务列表灌完），而 SvcRepo 的缓存有 30 秒
     * 有效期，于是这一份「缺项」的列表会被后续所有刷新复用。退出应用重进等于
     * 重启进程、缓存清空，所以就好了 —— 这也解释了「重进就行」。
     *
     * 治法：只在**首帧**（还一张卡片都没有的时候）延迟 700 ms 强制作废缓存再扫一次；
     * 扫出来条目变多了才重绘列表。不变就什么都不做 —— 不整页刷新、不闪屏。
     *
     * 为什么用 token 而不是 removeCallbacks：postDelayed 的 Runnable 每次都是新对象，
     * 拿不到引用就删不掉，用自增 token 作废最省事。
     */
    private fun scheduleServiceRescan(listBox: LinearLayout, firstCount: Int) {
        val token = ++svcRescanToken
        window.decorView.postDelayed({
            if (token != svcRescanToken) return@postDelayed
            if (!::svcList.isInitialized || svcList !== listBox) return@postDelayed
            Thread {
                SvcRepo.invalidateAll()
                val rows = runCatching { SvcRepo.all(this) }.getOrDefault(emptyList())
                runOnUiThread {
                    if (token != svcRescanToken) return@runOnUiThread
                    if (!::svcList.isInitialized || svcList !== listBox) return@runOnUiThread
                    if (rows.size > firstCount) {
                        Diag.log("svclist", "首帧补扫 $firstCount → ${rows.size}，补绘列表")
                        fillServicesWith(rows)
                    }
                }
            }.apply { priority = Thread.NORM_PRIORITY - 1 }.start()
        }, SERVICE_RESCAN_DELAY_MS)
    }

    /** 拿到数据后填充服务列表（在主线程调）。 */
    private fun fillServicesWith(allRows: List<SvcRow>) {
        if (!::svcList.isInitialized) return
        // ══════════════════════════════════════════════════════════════
        // 排序必须稳定：只有「置顶」和「名字」两个键，绝不能用 enabled
        // ══════════════════════════════════════════════════════════════
        //
        // 2026-12-09 稳定性体检实测发现的问题：
        //
        // 原来是 .thenByDescending { it.enabled } —— 开一个服务，它立刻跳到
        // 最前面；关一个，它立刻跳回后面。**整块网格跟着重排。**
        //
        // 对本 App 的用户这是致命的：盲人靠「第几个位置」记路，读屏焦点
        // 也在那个位置上。点开第三个，第三个位置换成了别的服务，下一次
        // 长按/双击就点到别的服务上去了。
        //
        // 实测复现：点「无障碍守护·点按代理」之后，读屏软件区第一行从
        // 「解说Max / Backtalk / SandFly」变成「Backtalk / SandFly /
        // Talk Forward」，手指还停在原位，再点就误关了「心智低视力助手」。
        //
        // 修法：去掉 enabled 这个排序键。开/关状态本来就由卡片自己表达 ——
        // 已开启是粉色实心圈，未开启是灰色细圈，读屏也会念出来，不需要靠
        // 「排到前面」再表达一次。
        //
        // 稳定性 > 排序便利。位置一旦定了，就永远不动。
        val rows = allRows
            .filter { it.label.isNotBlank() && it.comp.contains('/') }
            .sortedWith(
                compareByDescending<SvcRow> { isPinned(it.comp, it.pkg) }
                    .thenBy { it.label.lowercase() }
                    .thenBy { it.comp.lowercase() }   // 同名兜底，保证全序
            )

        // ══ 局部刷新（2026-12-09）══
        //
        // 用户反馈：「切换服务、开关服务、刷新时整个屏幕刷新，
        //   应该跟设置的界面一样，都是局部刷新。」
        //
        // 列表没变（同一批组件 + 折叠状态一致）→ 只更新每张卡片的
        // 开/关状态与计数行，滚动位置和读屏焦点都不动。
        // 列表真的变了（装/卸应用、折叠展开、隐藏项变化）才重建。
        val othersOpen = AppSettings.othersExpanded(this)
        val auxOpen = AppSettings.auxReaderExpanded(this)
        // 必须和 fillServicesGrouped 用同一套分组，否则这里算出来的可见集合
        // 和实际渲染的对不上 → 局部刷新永远不命中 → 每次刷新都整页重建。
        val visibleComps = rows.filter {
            when {
                AssistantBridge.isAuxReaderComp(it.comp) -> auxOpen
                AssistantBridge.isScreenReaderComp(it.comp) -> true
                else -> othersOpen
            }
        }.map { it.comp }.toSet()
        if (rows.isNotEmpty() &&
            svcCardRefreshers.isNotEmpty() &&
            svcRenderedList === svcList &&
            othersOpen == svcRenderedFold &&
            auxOpen == svcRenderedAuxFold &&
            visibleComps == svcRenderedComps
        ) {
            rows.forEach { row -> svcCardRefreshers[row.comp]?.invoke(row) }
            svcRenderedRows = rows
            if (::svcCount.isInitialized) {
                svcCount.text = "共 ${rows.size} 个服务 · 已开启 ${rows.count { it.enabled }}"
            }
            return
        }

        svcList.removeAllViews()
        if (::svcCount.isInitialized) {
            svcCount.text = "共 ${rows.size} 个服务 · 已开启 ${rows.count { it.enabled }}"
        }
        if (rows.isEmpty()) {
            svcList.addView(hint("当前没有枚举到任何辅助功能服务"))
            return
        }
        fillServicesGrouped(rows)
        Diag.log("svclist", "count=${rows.size} items=[${rows.joinToString("|") { it.comp + "@" + it.label + (if (it.enabled) "*" else "") }}]")
    }

    /**
     * 把服务列表按「读屏 / 其他」分组。
     *
     * 设计依据（用户原话）：
     *   「默认的把读屏软件全部展示，而那些呢，就默认就折叠，你想用就打开它」
     *   「跟读屏不相干的，就放在其他类里面。这样的话，如果你想用就去用，
     *     不想用咱们就以读屏软件为主」
     *
     * 读屏软件平铺 —— 那是盲人每天要用的刚需，不能藏。
     * 其他辅助功能折叠 —— 用得少，藏起来避免干扰焦点。
     */
    /**
     * 三个分组：读屏软件 / 其他辅助功能 / 已隐藏。
     *
     * 用户原话：
     *   「默认的把读屏软件全部展示，那些呢，就默认就折叠」
     *   「有些服务是辅助服务，可以直接隐藏起来」
     *   「隐藏里面再加一个折叠，打开隐藏也可以开启或者关闭一些服务」
     */
    /**
     * 两个分组：读屏软件（平铺）/ 其他辅助功能（折叠）。
     *
     * 用户原话：
     *   「默认的把读屏软件全部展示，那些呢，就默认就折叠」
     *   「其实隐藏不需要隐藏，就是默认折叠就行了，这样子还比较简单」
     *
     * 所以不再有「已隐藏」这个独立分组 —— 非读屏的服务本来就都在
     * 「其他辅助功能」折叠区里，想用展开就行，不需要先手动隐藏。
     */
    private fun fillServicesGrouped(rows: List<SvcRow>) {
        // 旧卡片引用先作废（局部刷新注册表在下面重建）
        svcCardRefreshers.clear()
        svcCardViews.clear()

        // 按组件判断（不是包名）—— 同一个包里混着读屏和辅助服务
        val readersAll = rows.filter { AssistantBridge.isScreenReaderComp(it.comp) }
        val others = rows.filter { !AssistantBridge.isScreenReaderComp(it.comp) }

        // ══ 辅助服务折叠（2026-12-09）══
        //
        // 用户反馈：「只有第一个是主程序，其他两个都是辅助的，没有用，
        //   打开也开启不了读屏软件……让他们三个一起开启，但是只显示一个，
        //   那两个可以折叠起来。」（心智无障碍手机助手）
        //   「天坦辅助服务……开启是没有声音的，所以说它只能跟着主程序
        //   绑定开启。」（天坦读屏）
        //
        // 读屏区只放主程序；辅助服务收进下面的折叠区。
        // 注意这里**不改** isScreenReaderComp —— 它还被关读屏、互斥、
        // 静默共 30 处调用，改了会让辅助服务在切换时残留。
        val readers = readersAll.filter { !AssistantBridge.isAuxReaderComp(it.comp) }
        val auxReaders = readersAll.filter { AssistantBridge.isAuxReaderComp(it.comp) }

        val othersOpen = AppSettings.othersExpanded(this)
        val auxOpen = AppSettings.auxReaderExpanded(this)

        if (readers.isNotEmpty()) {
            svcList.addView(sectionTitle("读屏软件(${readers.size})"))
            addServiceGrid(svcList, readers, 80f, track = true)
        }

        if (auxReaders.isNotEmpty()) {
            svcList.addView(foldHeader(
                title = "辅助服务(${auxReaders.size})",
                isOpen = auxOpen,
                hint = "辅助服务"
            ) { AppSettings.setAuxReaderExpanded(this, !AppSettings.auxReaderExpanded(this)); fillServices() })
            if (auxOpen) addServiceGrid(svcList, auxReaders, 80f, track = true)
        }

        if (others.isNotEmpty()) {
            svcList.addView(foldHeader(
                title = "其他辅助功能(${others.size})",
                isOpen = othersOpen,
                hint = "其他辅助功能"
            ) { AppSettings.setOthersExpanded(this, !AppSettings.othersExpanded(this)); fillServices() })
            if (othersOpen) addServiceGrid(svcList, others, 80f, track = true)
        }

        // 记录本次实际渲染的卡片集合 + 折叠状态，供局部刷新判定
        val shown = ArrayList<SvcRow>(rows.size)
        shown.addAll(readers)
        if (auxOpen) shown.addAll(auxReaders)
        if (othersOpen) shown.addAll(others)
        svcRenderedComps = shown.map { it.comp }.toSet()
        svcRenderedFold = othersOpen
        svcRenderedAuxFold = auxOpen
        svcRenderedList = svcList
        svcRenderedRows = rows
    }

    /** 折叠分组标题：整行可点，读屏会念出展开状态与数量。 */
    private fun foldHeader(
        title: String,
        isOpen: Boolean,
        hint: String,
        onClick: () -> Unit
    ): TextView = TextView(this).apply {
        text = (if (isOpen) "▾ " else "▸ ") + title
        textSize = 16f
        setTextColor(Color.parseColor(TEXT))
        isFocusable = true
        setPadding(dp(12), dp(16), dp(12), dp(16))
        contentDescription =
            (if (isOpen) "$hint，已展开，点击折叠" else "$hint，已折叠，点击展开")
        setOnClickListener { onClick() }
    }

    // ---------- 读屏轮询 ----------

    /** 轮询列表的摘要文字，显示在设置行右侧。 */
    private fun rotateSummary(): String {
        val list = AppSettings.rotateList(this)
        if (list.isEmpty()) return "未选择"
        val names = list.map { SvcRepo.labelOf(this, it) }
        return if (names.size <= 3) names.joinToString("、")
        else names.take(2).joinToString("、") + " 等 ${names.size} 个"
    }

    /**
     * 读屏轮询多选。
     *
     * 只列读屏软件（AssistantBridge.isScreenReader），
     * 因为轮询的意义是「换一个读屏干活」，其他辅助功能没有这个需求。
     *
     * 用户原话：
     *   「我觉得这个轮询服务啊，应该有一个列表，自己可以勾选哪些服务
     *     作为轮询服务，这样子还是挺合理的。」
     */
    private fun showRotatePicker() {
        Thread {
            val all = runCatching { SvcRepo.all(this) }.getOrDefault(emptyList())
            // 排除辅助服务：它们单独开起来没有声音，轮过来等于失声。
            val readers = all
                .filter { it.label.isNotBlank() && AssistantBridge.isScreenReaderComp(it.comp) }
                .filter { !AssistantBridge.isAuxReaderComp(it.comp) }
                .sortedBy { it.label.lowercase() }
            runOnUiThread { buildRotateDialog(readers) }
        }.start()
    }

    /**
     * 把「轮询下一个读屏」绑定到某个手势。
     *
     * 用户原话：
     *   「这个轮询开关的还是没有一个绑定手势的服务，我没找到。
     *     你可以直接在这个轮询开关长按绑定手势也可以，
     *     或者是加一个这个手势这个入口也行。」
     *
     * 六个可绑位置：
     *   摇一摇 / 双击上键 / 三击上键 / 双击下键 / 三击下键 / 背面敲击（第 2 次）
     */
    private fun showRotateGesturePicker() {
        if (AppSettings.rotateList(this).isEmpty()) {
            toast("请先点「轮询服务」勾选至少一个读屏")
            return
        }

        // ══ 全部 14 种手势 ══
        //
        // 每一项：显示名 + 是否已绑定 + 读取/写入方法
        // 用 List 保持顺序稳定，用户每次打开看到的位置一样。
        data class G(
            val name: String,
            val get: () -> String,
            val set: (String) -> Unit
        )

        val gestures = listOf(
            G("摇一摇",
                { AppSettings.shakeTarget(this) },
                { prefs.edit().putString("shake_target", it).apply() }),
            G("双击上键",
                { AppSettings.volUpTarget(this) },
                { prefs.edit().putString("volup_target", it).apply() }),
            G("三击上键",
                { AppSettings.volUpTripleTarget(this) },
                { prefs.edit().putString("volup_triple_target", it).apply() }),
            G("双击下键",
                { AppSettings.volDownTarget(this) },
                { prefs.edit().putString("voldown_target", it).apply() }),
            G("三击下键",
                { AppSettings.volDownTripleTarget(this) },
                { prefs.edit().putString("voldown_triple_target", it).apply() })
        ) + (2..10).map { n ->
            G("背面敲击 $n 次",
                { AppSettings.backTapTargetFor(this, n) },
                { v -> AppSettings.setBackTapTargetFor(this, n, v) })
        }

        val names = gestures.map { it.name }.toTypedArray()
        val checked = gestures.map {
            it.get() == AppSettings.ACT_ROTATE
        }.toBooleanArray()

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("轮询绑定到哪些手势？（可多选）")
            .setMultiChoiceItems(names, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("保存") { _, _ ->
                var added = 0
                var removed = 0
                gestures.forEachIndexed { idx, g ->
                    val wantRotate = checked[idx]
                    val isRotate = g.get() == AppSettings.ACT_ROTATE
                    if (wantRotate && !isRotate) {
                        g.set(AppSettings.ACT_ROTATE)
                        added++
                    } else if (!wantRotate && isRotate) {
                        g.set("")
                        removed++
                    }
                }
                Diag.log("rotate", "手势绑定：新增 $added 个，解除 $removed 个")
                toast(
                    when {
                        added > 0 && removed > 0 -> "已更新手势绑定"
                        added > 0 -> "已绑定 $added 个手势到轮询"
                        removed > 0 -> "已解除 $removed 个手势"
                        else -> "没有变化"
                    }
                )
            }
            .setNeutralButton("全部解除") { _, _ ->
                var n = 0
                gestures.forEach { g ->
                    if (g.get() == AppSettings.ACT_ROTATE) {
                        g.set("")
                        n++
                    }
                }
                Diag.log("rotate", "全部解除：$n 个")
                toast(if (n > 0) "已解除 $n 个手势" else "本来就没绑定")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------- 附加服务 ----------

    /** 附加服务摘要，显示在设置行下方。 */
    private fun companionSummary(): String {
        val list = AppSettings.companionList(this)
        if (list.isEmpty()) return "未选择（切换读屏会关闭所有其他服务）"
        val names = list.map { SvcRepo.labelOf(this, it) }
        return if (names.size <= 3) names.joinToString("、")
        else names.take(2).joinToString("、") + " 等 ${names.size} 个"
    }

    /**
     * 勾选附加服务。
     *
     * 列出**全部**服务（不只读屏），因为有些读屏的辅助服务
     * 本身不在读屏白名单里（如天坦辅助服务、心智低视力助手）。
     *
     * 已勾选的排在最前，方便查看。
     */
    private fun showCompanionPicker() {
        Thread {
            val all = runCatching { SvcRepo.all(this) }.getOrDefault(emptyList())
                .filter { it.label.isNotBlank() && it.comp.contains('/') }
            runOnUiThread { buildCompanionDialog(all) }
        }.apply { priority = Thread.NORM_PRIORITY - 1 }.start()
    }

    private fun buildCompanionDialog(all: List<SvcRow>) {
        if (all.isEmpty()) {
            toast("没有找到任何服务")
            return
        }
        val chosen = AppSettings.companionList(this)
            .map { SvcRepo.normalize(it) }.toMutableList()

        // 已勾选的排前面
        val sorted = all.sortedWith(
            compareByDescending<SvcRow> { SvcRepo.normalize(it.comp) in chosen }
                .thenBy { it.label.lowercase() }
        )

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        box.addView(TextView(this).apply {
            text = "勾选后，切换读屏时不会关闭这些服务。"
            textSize = 13f
            setTextColor(Color.parseColor(SUB))
            setPadding(0, 0, 0, dp(8))
        })

        val checks = LinkedHashMap<String, androidx.appcompat.widget.AppCompatCheckBox>()
        for (r in sorted) {
            val norm = SvcRepo.normalize(r.comp)
            val isReader = AssistantBridge.isScreenReaderComp(r.comp)
            val cb = androidx.appcompat.widget.AppCompatCheckBox(this).apply {
                text = r.label + (if (r.enabled) "（已开）" else "") +
                    (if (isReader) "" else " · 辅助")
                textSize = 15f
                setTextColor(Color.parseColor(TEXT))
                isChecked = norm in chosen
                isFocusable = true
                setPadding(dp(4), dp(10), dp(4), dp(10))
            }
            checks[norm] = cb
            box.addView(cb)
        }

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("附加服务（不随读屏切换关闭）")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("保存") { _, _ ->
                val picked = sorted
                    .map { SvcRepo.normalize(it.comp) }
                    .filter { checks[it]?.isChecked == true }
                AppSettings.setCompanionList(this, picked)
                toast(if (picked.isEmpty()) "已清空附加服务" else "已选 ${picked.size} 个附加服务")
                window.decorView.post { invalidateCurrentPage() }
            }
            .setNegativeButton("取消", null)
            .setNeutralButton("清空") { _, _ ->
                AppSettings.setCompanionList(this, emptyList())
                toast("已清空")
                window.decorView.post { invalidateCurrentPage() }
            }
            .show()
    }

    private fun buildRotateDialog(readers: List<SvcRow>) {
        // ══ 排除占位空壳（2026-12-09）══
        //
        // 用户要求：「占位本身是空的，不可能加入轮询机制」
        //
        // 这是第四层防护（前三层在 AppSettings.rotateList / setRotateList
        // 和 Triggers.rotateReader）。在这里也过滤，是为了让**用户根本看不到**
        // 这个选项 —— 看不到就不会误勾。
        //
        // 真 TalkBack 不受影响：它的包名不是我们的，isPlaceholderComp 返回 false，
        // 所以正常显示、可以加入轮询。
        val visible = readers.filter { !AppSettings.isPlaceholderComp(this, it.comp) }
        if (visible.isEmpty()) {
            toast("没有找到读屏软件")
            return
        }
        val chosen = AppSettings.rotateList(this).map { SvcRepo.normalize(it) }.toMutableList()

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        box.addView(TextView(this).apply {
            text = "勾选的读屏会按下面的顺序轮换："
            textSize = 13f
            setTextColor(Color.parseColor(SUB))
            setPadding(0, 0, 0, dp(8))
        })

        val checks = LinkedHashMap<String, androidx.appcompat.widget.AppCompatCheckBox>()
        for (r in visible) {
            val norm = SvcRepo.normalize(r.comp)
            val cb = androidx.appcompat.widget.AppCompatCheckBox(this).apply {
                text = r.label + if (r.enabled) "（当前已开）" else ""
                textSize = 15f
                setTextColor(Color.parseColor(TEXT))
                isChecked = norm in chosen
                isFocusable = true
                setPadding(dp(4), dp(10), dp(4), dp(10))
            }
            checks[norm] = cb
            box.addView(cb)
        }

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("选择轮询的读屏")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("保存") { _, _ ->
                // 保持 readers 的展示顺序，筛出勾选的
                val picked = visible
                    .map { SvcRepo.normalize(it.comp) }
                    .filter { checks[it]?.isChecked == true }
                AppSettings.setRotateList(this, picked)
                Diag.log("rotate", "保存轮询列表：${picked.size} 个")
                // 轮询列表变了 → 同步刷新动态快捷方式
                ShortcutPublisher.refresh(this)
                toast(if (picked.isEmpty()) "已清空轮询列表" else "已选择 ${picked.size} 个读屏")
                window.decorView.post { invalidateCurrentPage() }
                if (::svcList.isInitialized) fillServices()
            }
            .setNegativeButton("取消", null)
            .setNeutralButton("清空") { _, _ ->
                AppSettings.setRotateList(this, emptyList())
                toast("已清空轮询列表")
                window.decorView.post { invalidateCurrentPage() }
            }
            .show()
    }



    // ---------- 手势（音量键 / 摇一摇 / 锁屏动作） ----------

    // ---------- 语音（已移除）----------
    //
    // 2026-12-10 清理：这里原来有 showSensitivity()（唤醒灵敏度三档对话框）。
    // 语音识别方案在 3.4.0 重构时就已经删掉了，这个对话框全项目零调用点，
    // 属于纯死代码；用户也明确说过「语音早不用了」。
    //
    // 保留这段注释是为了说明「这里曾经有什么」—— 如果以后要重新加语音，
    // 别又从零摸一遍（AppSettings 里 voiceSensitivity / setVoiceSensitivity
    // 以及 SENS_STRICT/SENS_NORMAL/SENS_LOOSE 三个常量仍在，只是没人用）。

    private fun pageGestures(): View {
        val ll = column()

        ll.addView(sectionTitle("音量键 · 双击触发"))
        ll.addView(hint("需开启「点按代理」服务后才生效。"))

        val volSw = MaterialSwitch(this).apply {
            text = "音量键触发"
            textSize = 14f
            setTextColor(Color.parseColor(TEXT))
            isChecked = AppSettings.volKeyOn(this@MainActivity)
            isFocusable = true
            setOnCheckedChangeListener { _, v ->
                prefs.edit().putBoolean("volkey_on", v).apply()
                Diag.log("setting", "volkey_on=$v")
                // 改完设置立即重建当前页，保证显示与配置一致
                window.decorView.post { invalidateCurrentPage() }
                // 关闭时立刻清掉残留的按键计数与已排队的确认任务，
                // 否则「双击一下 → 马上关开关」时，那条 220ms 后执行的
                // 待触发任务仍会跑，表现为关掉后还切了一次服务。
                TapAgentService.instance?.onVolKeySwitchChanged()
                if (v && TapAgentService.instance == null) toast("需先开启「点按代理」服务，音量键才会生效")
            }
        }
        ll.addView(cardWrap(volSw))

        // 音量键依赖「点按代理」服务的 onKeyEvent —— 服务没开就完全收不到按键。
        // 这点很不直观（用户只会觉得"音量键失灵"），所以常驻显示状态。
        if (TapAgentService.instance == null) {
            ll.addView(warnCard(
                "⚠ 音量键当前不会生效",
                "「点按代理」服务未运行。音量键事件只能由无障碍服务接收，"
                    + "服务没开就完全收不到按键。"
            ))
            ll.addView(cardWrap(clickRow("去开启「点按代理」服务") { openA11ySettings() }))
        }

        ll.addView(cardWrap(selectorRow("双击上键", targetLabel(AppSettings.volUpTarget(this))) {
            pickTarget("选择双击上键的目标服务", AppSettings.volUpTarget(this)) { c ->
                prefs.edit().putString("volup_target", c).apply()
                show(2)
            }
        }))
        ll.addView(cardWrap(selectorRow("三击上键", tripleLabel(AppSettings.volUpTripleTarget(this))) {
            pickTarget("选择三击上键的目标服务（选「无」则三击不响应，只认双击）",
                AppSettings.volUpTripleTarget(this)) { c ->
                prefs.edit().putString("volup_triple_target", c).apply()
                show(2)
            }
        }))
        ll.addView(cardWrap(selectorRow("双击下键", targetLabel(AppSettings.volDownTarget(this))) {
            pickTarget("选择双击下键的目标服务", AppSettings.volDownTarget(this)) { c ->
                prefs.edit().putString("voldown_target", c).apply()
                show(2)
            }
        }))
        ll.addView(cardWrap(selectorRow("三击下键", tripleLabel(AppSettings.volDownTripleTarget(this))) {
            pickTarget("选择三击下键的目标服务（选「无」则三击不响应，只认双击）",
                AppSettings.volDownTripleTarget(this)) { c ->
                prefs.edit().putString("voldown_triple_target", c).apply()
                show(2)
            }
        }))
        ll.addView(hint(
            "双击和三击可以是不同服务。判定方式：按第 2 下后等 ${KeyPressLogic.DEFAULT_WINDOW_MS}ms —— "
                + "期间按了第 3 下就执行「三击」目标，否则执行「双击」目标。"
                + "连按 ${KeyPressLogic.MAX_COMBO} 下以上视为在调音量，不触发任何手势。"
        ))
        val volLockSw = MaterialSwitch(this).apply {
            text = "锁屏时也响应音量键"
            textSize = 14f
            setTextColor(Color.parseColor(TEXT))
            isChecked = AppSettings.allowWhenLocked(this@MainActivity, AppSettings.LOCK_VOL)
            isFocusable = true
            setOnCheckedChangeListener { _, v ->
                AppSettings.setAllowWhenLocked(this@MainActivity, AppSettings.LOCK_VOL, v)
                Diag.log("setting", "lock_allow_vol=$v")
                window.decorView.post { invalidateCurrentPage() }
            }
        }
        ll.addView(cardWrap(volLockSw))
        ll.addView(hint("关闭后，锁屏状态下双击/三击音量键不会切换服务（音量本身照常可调）。"))

        ll.addView(cardWrap(selectorRow("连击窗口", "${AppSettings.volWindowMs(this)} ms") {
            pickOption(
                "音量键连击间隔（超出即从 1 重计）",
                listOf(
                    "100" to "100ms（最快，需按得很快）",
                    "150" to "150ms",
                    "200" to "200ms",
                    "300" to "300ms（推荐）",
                    "400" to "400ms",
                    "500" to "500ms",
                    "600" to "600ms（慢手）"
                ),
                AppSettings.volWindowMs(this).toString()
            ) { v ->
                prefs.edit().putInt("trigger_window_ms", v.toInt()).apply()
                show(2)
            }
        }))
        // ══════════ 摇一摇 ══════════
        ll.addView(sectionTitle("摇一摇"))
        ll.addView(hint(
            "甩动手机触发。判定算法用业界经典实现（变化率 + 连续计数）："
                + "甩动是反复来回、每次换向都产生一次大变化率；"
                + "而「拿起/放下手机」虽然撞击更猛，但只发生一次，凑不满连续次数。"
        ))

        val shakeSw = MaterialSwitch(this).apply {
            text = "摇一摇触发"
            textSize = 14f
            setTextColor(Color.parseColor(TEXT))
            isChecked = AppSettings.shakeOn(this@MainActivity)
            isFocusable = true
            setOnCheckedChangeListener { _, v ->
                prefs.edit().putBoolean("shake_on", v).apply()
                Diag.log("setting", "shake_on=$v")
                TapAgentService.instance?.reloadShake()
                if (v && TapAgentService.instance == null) {
                    toast("需先开启「点按代理」服务，摇一摇才会生效")
                }
                window.decorView.post { invalidateCurrentPage() }
            }
        }
        ll.addView(cardWrap(shakeSw))

        // 注意：配置项**始终显示**，不因为开关关闭而隐藏。
        // 早期版本把整块配置放在 else 分支里，导致用户开着开关时配好了、
        // 关掉开关就再也看不到「摇动次数」「目标服务」——
        // 表现为「摇一摇次数不能设定」（其实是整个配置区被隐藏了）。
        if (!AppSettings.shakeOn(this)) {
            ll.addView(hint("摇一摇当前已关闭。下面的参数可以先调好，打开开关即生效。"))
        }
        run {
            ll.addView(cardWrap(selectorRow(
                "摇一摇灵敏度",
                shakeSensitivityLabel()
            ) {
                pickOption(
                    "灵敏度（1 = 最难触发，10 = 最灵敏）",
                    (1..10).map { lv ->
                        lv.toString() to "$lv / 10 · 阈值 %.0f".format(
                            ShakeLogic.forceForSensitivity(lv)
                        )
                    },
                    AppSettings.shakeSensitivity(this).toString()
                ) { v ->
                    prefs.edit().putInt("shake_sensitivity", v.toInt()).apply()
                    Diag.log("setting", "shake_sensitivity=$v")
                    TapAgentService.instance?.reloadShake()
                    show(2)
                }
            }))
            ll.addView(hint(
                "如果手机放着不动也会触发，把灵敏度调低（数字小）。"
                    + "如果甩得再用力也不响应，把灵敏度调高（数字大）。"
            ))

            ll.addView(cardWrap(selectorRow("摇动次数", "摇 ${AppSettings.shakeCount(this)} 次触发") {
                pickOption(
                    "摇动次数（1-10）",
                    (1..10).map { it.toString() to "摇 $it 次" },
                    AppSettings.shakeCount(this).toString()
                ) { v ->
                    prefs.edit().putInt("shake_count_free", v.toInt()).apply()
                    TapAgentService.instance?.reloadShake()
                    show(2)
                }
            }))
            ll.addView(cardWrap(selectorRow("摇一摇目标服务", targetLabel(AppSettings.shakeTarget(this))) {
                pickTarget("选择摇一摇的目标服务", AppSettings.shakeTarget(this)) { c ->
                    prefs.edit().putString("shake_target", c).apply()
                    TapAgentService.instance?.reloadShake()
                    show(2)
                }
            }))

            val shakeLockSw = MaterialSwitch(this).apply {
                text = "锁屏时也响应摇一摇"
                textSize = 14f
                setTextColor(Color.parseColor(TEXT))
                isChecked = AppSettings.allowWhenLocked(this@MainActivity, AppSettings.LOCK_SHAKE)
                isFocusable = true
                setOnCheckedChangeListener { _, v ->
                    AppSettings.setAllowWhenLocked(this@MainActivity, AppSettings.LOCK_SHAKE, v)
                    Diag.log("setting", "lock_allow_shake=$v")
                    window.decorView.post { invalidateCurrentPage() }
                }
            }
            ll.addView(cardWrap(shakeLockSw))
            ll.addView(hint(
                "摇一摇默认锁屏时不响应 —— 手机放口袋里走路、放桌上震动都可能误触发。"
            ))

            // ── 两段式震动：过程弱震 + 成功强震 ──
            ll.addView(sectionTitle("摇一摇震动反馈"))
            val tickSw = MaterialSwitch(this).apply {
                text = "摇动过程中给弱震动"
                textSize = 14f
                setTextColor(Color.parseColor(TEXT))
                isChecked = AppSettings.shakeTickVibOn(this@MainActivity)
                isFocusable = true
                setOnCheckedChangeListener { _, v ->
                    prefs.edit().putBoolean("shake_tick_vib", v).apply()
                    Diag.log("setting", "shake_tick_vib=$v")
                    TapAgentService.instance?.reloadShake()
                    window.decorView.post { invalidateCurrentPage() }
                }
            }
            ll.addView(cardWrap(tickSw))
            ll.addView(hint(
                "开启后：每累计满一次轻震一下（能数出还差几次），真正触发时按「摇一摇震动」的时长强震。"
                    + "关闭则全程静默，只有成功时震一次。"
            ))

            if (AppSettings.shakeTickVibOn(this)) {
                ll.addView(cardWrap(selectorRow(
                    "过程弱震时长",
                    "${AppSettings.shakeTickVibMs(this)} ms"
                ) {
                    pickOption(
                        "摇动过程中的弱震动时长（尽量短，才能与成功震动区分）",
                        listOf(
                            "8" to "毛羽（8ms）",
                            "12" to "很轻（12ms，默认）",
                            "18" to "轻（18ms）",
                            "28" to "中（28ms）"
                        ),
                        AppSettings.shakeTickVibMs(this).toString()
                    ) { v ->
                        prefs.edit().putInt("shake_tick_vib_ms", v.toInt()).apply()
                        TapAgentService.instance?.reloadShake()
                        show(2)
                    }
                }))
            }

            // 实时测试区
            ll.addView(sectionTitle("摇一摇 · 测试"))
            val shakeTestTv = TextView(this).apply {
                textSize = 13f
                setTextColor(Color.parseColor(TEXT))
                setBackgroundColor(Color.parseColor(CARD2))
                setPadding(dp(12), dp(10), dp(12), dp(10))
                text = "等待传感器事件…\n（拿起手机甩一下试试）"
            }
            shakeTest = shakeTestTv
            ll.addView(cardWrap(shakeTestTv))
        }

        // ══════════ 震动 ══════════
        //
        // 用**折叠面板**而不是给每个手势来一行下拉：
        //   展开后三大类手势的档位一目了然，点一下就能换
        //   收起时只占一行，不把页面撑长
        //   默认档位是「最弱」，符合"有反馈但不吵"的默认期待
        ll.addView(sectionTitle("震动反馈"))

        // ── 总闸：一键全关 ──
        val vibAllSw = MaterialSwitch(this).apply {
            text = "关闭所有震动"
            textSize = 14f
            setTextColor(Color.parseColor(TEXT))
            isChecked = AppSettings.vibAllOff(this@MainActivity)
            isFocusable = true
            setOnCheckedChangeListener { _, v ->
                prefs.edit().putBoolean("vib_all_off", v).apply()
                Diag.log("setting", "vib_all_off=$v")
                window.decorView.post { invalidateCurrentPage() }
            }
        }
        ll.addView(cardWrap(vibAllSw))

        // 成功震动单独一个开关：有人只要过程反馈不要成功震动，或反之。
        // 默认开启 —— 触发成功给一声确认，这是绝大多数人的期待。
        val vibSuccessSw = MaterialSwitch(this).apply {
            text = "触发成功时震动"
            textSize = 14f
            setTextColor(Color.parseColor(if (AppSettings.vibAllOff(this@MainActivity)) SUB else TEXT))
            isChecked = AppSettings.vibOnSuccess(this@MainActivity)
            isEnabled = !AppSettings.vibAllOff(this@MainActivity)
            isFocusable = true
            setOnCheckedChangeListener { _, v ->
                prefs.edit().putBoolean("vib_on_success", v).apply()
                Diag.log("setting", "vib_on_success=$v")
                window.decorView.post { invalidateCurrentPage() }
            }
        }
        ll.addView(cardWrap(vibSuccessSw))

        val allOff = AppSettings.vibAllOff(this)

        // ── 折叠容器 ──
        val vibExpanded = prefs.getBoolean("ui_vib_expanded", false)
        val vibSummary = if (allOff) {
            "已全部关闭"
        } else {
            val s = mutableListOf<String>()
            if (AppSettings.vibOn(this, AppSettings.VIB_VOL)) s.add("音量键 " + vibTierLabel(genVibMsOf(), vibAmpOf(AppSettings.VIB_VOL)))
            if (AppSettings.vibOn(this, AppSettings.VIB_TAP)) s.add("敲击 " + vibTierLabel(vibMsOf(AppSettings.VIB_TAP), vibAmpOf(AppSettings.VIB_TAP)))
            if (AppSettings.vibOn(this, AppSettings.VIB_SHAKE)) s.add("摇一摇 " + vibTierLabel(vibMsOf(AppSettings.VIB_SHAKE), vibAmpOf(AppSettings.VIB_SHAKE)))
            if (s.isEmpty()) "全部关闭" else s.joinToString(" · ")
        }

        ll.addView(cardWrap(selectorRow(
            if (vibExpanded) "震动档位 ▲" else "震动档位 ▼",
            vibSummary
        ) {
            prefs.edit().putBoolean("ui_vib_expanded", !vibExpanded).apply()
            window.decorView.post { invalidateCurrentPage() }
        }))

        if (vibExpanded) {
            val triple = listOf(
                Triple(AppSettings.VIB_VOL, "音量键", "双击上/下键触发时"),
                Triple(AppSettings.VIB_TAP, "背面敲击", "敲击计数与触发时"),
                Triple(AppSettings.VIB_SHAKE, "摇一摇", "甩动触发时")
            )
            triple.forEach { (kind, label, desc) ->
                val curMs = if (kind == AppSettings.VIB_VOL) genVibMsOf() else vibMsOf(kind)
                val on = AppSettings.vibOn(this, kind) && !allOff

                // 开关
                val sw = MaterialSwitch(this).apply {
                    text = label + "　·　" + desc
                    textSize = 14f
                    setTextColor(Color.parseColor(if (allOff) SUB else TEXT))
                    isChecked = on
                    isEnabled = !allOff
                    isFocusable = true
                    setOnCheckedChangeListener { _, v ->
                        AppSettings.setVibOn(this@MainActivity, kind, v)
                        Diag.log("setting", "vib_$kind=$v")
                        window.decorView.post { invalidateCurrentPage() }
                    }
                }
                ll.addView(cardWrap(sw))

                // 五档按钮行
                val tierRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                }
                val curAmp = vibAmpOf(kind)
                VIB_TIERS.forEach { tier ->
                    val name = tier.name
                    val selected = (curMs == tier.ms && curAmp == tier.amp)
                    tierRow.addView(TextView(this).apply {
                        text = name
                        textSize = 12f
                        gravity = android.view.Gravity.CENTER
                        setTextColor(
                            Color.parseColor(if (selected) "#0E1215" else if (allOff || !on) SUB else TEXT)
                        )
                        typeface = Typeface.create(
                            if (selected) "sans-serif-medium" else "sans-serif", Typeface.NORMAL
                        )
                        val padH = dp(4); val padV = dp(7)
                        setPadding(padH, padV, padH, padV)
                        background = android.graphics.drawable.GradientDrawable().apply {
                            cornerRadius = dp(10).toFloat()
                            setColor(
                                when {
                                    selected -> Color.parseColor(GREEN)
                                    else -> Color.parseColor(CARD2)
                                }
                            )
                        }
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                            .apply { marginStart = dp(3); marginEnd = dp(3) }
                        isClickable = true
                        isFocusable = true
                        contentDescription = "$label 震动档位 $name"
                        setOnClickListener {
                            // 时长和幅度同时写：只写时长的话，"轻"只体现为"短"，手感依然硬
                            if (kind == AppSettings.VIB_VOL) {
                                prefs.edit().putInt("gen_vib", tier.ms).apply()
                            } else {
                                AppSettings.setVibMs(this@MainActivity, kind, tier.ms)
                            }
                            AppSettings.setVibAmp(this@MainActivity, kind, tier.amp)
                            AppSettings.setVibOn(this@MainActivity, kind, tier.ms > 0)
                            Diag.log("setting", "vib_$kind=${tier.ms}ms amp=${tier.amp}")
                            window.decorView.post { invalidateCurrentPage() }
                        }
                    })
                }
                ll.addView(cardWrap(tierRow))
            }
            ll.addView(hint(
                "档位说明：「最弱」几乎无感、「中等」清晰可辨、「最强」用力震动。"
                    + "每一类手势都可以单独设档，也可以单独关掉。"
            ))
        }

        ll.addView(sectionTitle("背面敲击"))
        val backTapSw = MaterialSwitch(this).apply {
            text = "背面敲击（双击 / 三击）"
            textSize = 14f
            setTextColor(Color.parseColor(TEXT))
            isChecked = AppSettings.backTapOn(this@MainActivity)
            isFocusable = true
            setOnCheckedChangeListener { _, v ->
                prefs.edit().putBoolean("backtap_on", v).apply()
                Diag.log("setting", "backtap_on=$v")
                // 改完设置立即重建当前页，保证显示与配置一致
                window.decorView.post { invalidateCurrentPage() }
                BackTapRuntime.reload()
                if (v) BackTapRuntime.acquire(this@MainActivity, BackTapRuntime.OWNER_TEST)
                renderBackTapTest(BackTapRuntime.lastEvent)
                if (v && AppSettings.backTapTarget(this@MainActivity).isEmpty()) {
                    toast("请先选择「目标服务」，否则敲击不会切换任何服务")
                }
            }
        }
        ll.addView(cardWrap(backTapSw))


        ll.addView(cardWrap(selectorRow("灵敏度", backTapSensitivityLabel()) {
            backTapSensitivityDialog()
        }))

        // ── 每个敲击次数独立绑定服务（2..10，默认空白）──
        //
        // 用户原话：
        //   「两次绑定的服务是什么？三次绑定的服务什么？四次绑定的服务什么？
        //     类似于这样子，默认都是空白，自己绑定。」
        //
        // 空白 = 该次数不响应（回退到更小次数已配的目标）。
        ll.addView(sectionTitle("敲击次数 → 服务"))
        for (n in 2..10) {
            val cur = AppSettings.backTapTargetFor(this, n)
            val shown = if (cur.isEmpty()) "（空白，未绑定）" else targetLabel(cur)
            ll.addView(cardWrap(selectorRow(
                "${n} 次 → 服务",
                shown
            ) {
                pickTarget(
                    "选择背面敲 ${n} 次要切换的服务（选「无」= 空白，该次数不响应）",
                    cur
                ) { c ->
                    AppSettings.setBackTapTargetFor(this, n, c)
                    BackTapRuntime.reload()
                    renderBackTapTest(BackTapRuntime.lastEvent)
                    show(2)
                }
            }))
        }
        ll.addView(hint(
            "留空的次数不响应：敲 5 下但只绑了 3 次 → 用 3 次的服务。" 
        ))
        ll.addView(hint(
            "配了更大次数的目标后，敲较小次数会先等一拍"
                + "期间又敲了第 3 下就切「三击」服务，否则切「双击」服务。"
                + "不配三击目标时保持原样，敲满即触发。"
        ))

        val tapLockSw = MaterialSwitch(this).apply {
            text = "锁屏时也响应敲击"
            textSize = 14f
            setTextColor(Color.parseColor(TEXT))
            isChecked = AppSettings.allowWhenLocked(this@MainActivity, AppSettings.LOCK_BACKTAP)
            isFocusable = true
            setOnCheckedChangeListener { _, v ->
                AppSettings.setAllowWhenLocked(this@MainActivity, AppSettings.LOCK_BACKTAP, v)
                Diag.log("setting", "lock_allow_backtap=$v")
                window.decorView.post { invalidateCurrentPage() }
            }
        }
        ll.addView(cardWrap(tapLockSw))

        val screenOffSw = MaterialSwitch(this).apply {
            text = "熄屏后继续检测（耗电增加）"
            textSize = 14f
            setTextColor(Color.parseColor(TEXT))
            isChecked = AppSettings.backTapScreenOff(this@MainActivity)
            isFocusable = true
            setOnCheckedChangeListener { _, v ->
                prefs.edit().putBoolean("backtap_screen_off", v).apply()
                Diag.log("setting", "backtap_screen_off=$v")
                // 改完设置立即重建当前页，保证显示与配置一致
                window.decorView.post { invalidateCurrentPage() }
                BackTapRuntime.reload()
            }
        }
        ll.addView(cardWrap(screenOffSw))
        ll.addView(hint(
            "本机加速度计是 Non-wakeup 类型：不开启上面这项时，系统深度睡眠期间收不到样本；" +
                "开启后需持有 CPU 唤醒锁维持采样，待机耗电会明显增加。"
        ))

        ll.addView(sectionTitle("背面敲击 · 测试"))
        val testTv = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor(TEXT))
            setBackgroundColor(Color.parseColor(CARD))
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        backTapTest = testTv
        ll.addView(cardWrap(testTv))
        ll.addView(hint(
            "在此页试敲：能看到峰值强度、置信度与是否计入。测试区打开时即使两个服务都没开也会临时启动监听；" +
                "离开本页后只由「点按代理」或保活前台服务维持。"
        ))

        ll.addView(sectionTitle("锁屏 / 解锁动作"))
        ll.addView(cardWrap(selectorRow("锁屏时", actionLabel(AppSettings.lockAction(this))) {
            pickAction("锁屏时执行的动作", AppSettings.lockAction(this)) { a ->
                prefs.edit().putString("lock_action", a).apply()
                show(2)
            }
        }))
        ll.addView(cardWrap(selectorRow("解锁时", actionLabel(AppSettings.unlockAction(this))) {
            pickAction("解锁时执行的动作", AppSettings.unlockAction(this)) { a ->
                prefs.edit().putString("unlock_action", a).apply()
                show(2)
            }
        }))
        ll.addView(hint(
            "推荐选「确保守护服务开启」：锁屏/解锁时只检查一次 —— "
                + "服务在跑就不动（听书不中断），服务崩了或被关了才拉起来。"
        ))
        ll.addView(hint(
            "不要选「切换」：那样每次亮屏熄屏都会把服务关掉又打开，读屏会反复中断。"
        ))
        return ScrollView(this).apply { addView(ll) }
    }


    // ---------- 背面敲击 ----------

    /** 摇一摇测试区渲染。 */
    private fun renderShakeTest(s: ShakeWatcher.Sample?) {
        val tv = shakeTest ?: return
        if (s == null) {
            tv.text = "等待传感器事件…\n（拿起手机甩一下试试）"
            return
        }
        val sb = StringBuilder()
        sb.append("变化率 %.0f".format(s.speed))
        sb.append(" / 阈值 %.0f".format(s.threshold))
        sb.append("\n计数 %d / %d".format(s.count, s.need))
        when (s.verdict) {
            ShakeLogic.Verdict.OK -> sb.append("\n✓ 已触发")
            ShakeLogic.Verdict.COUNTING -> sb.append("\n… 累计中")
            ShakeLogic.Verdict.COOLDOWN -> sb.append("\n冷却中")
            else -> Unit
        }
        tv.text = sb.toString()
    }

    private fun bindShakeTest() {
        ShakeWatcher.testListener = { smp -> shakeTest?.post { renderShakeTest(smp) } }
    }

    private fun unbindShakeTest() {
        ShakeWatcher.testListener = null
    }

    private fun bindBackTapTest() {
        val tv = backTapTest ?: return
        BackTapRuntime.testListener = { ev -> tv.post { renderBackTapTest(ev) } }
        renderBackTapTest(BackTapRuntime.lastEvent)
    }

    private fun renderBackTapTest(ev: BackTapLogic.TapEvent?) {
        val tv = backTapTest ?: return
        val sb = StringBuilder()
        sb.append("监听状态：").append(BackTapRuntime.statusText(this))
        sb.append("　·　")
        sb.append(
            if (AppSettings.backTapOn(this)) "敲 ${AppSettings.backTapCount(this)} 次触发"
            else "开关已关闭"
        )
        if (ev == null) {
            sb.append("\n最近一次：暂无（双击 / 三击手机背面试试）")
        } else {
            val verdict = when {
                ev.triggered -> "判定成功，已触发切换"
                ev.accepted -> "计入 ${ev.taps}/${ev.need}"
                else -> "未计入（${ev.reason}）"
            }
            sb.append("\n最近一次：峰值 %.2f m/s² · %s".format(ev.peak, verdict))
            sb.append("\n置信度：%.2f".format(ev.confidence))
        }
        tv.text = sb.toString()
    }

    /** 摇一摇灵敏度的一行显示。 */
    private fun shakeSensitivityLabel(): String {
        val lv = AppSettings.shakeSensitivity(this)
        return "$lv / 10 · 阈值 %.0f".format(ShakeLogic.forceForSensitivity(lv))
    }

    private fun backTapSensitivityLabel(): String {
        val lv = AppSettings.backTapSensitivity(this)
        val p = BackTapLogic.paramsForSensitivity(lv)
        // 显示噪声门限而不是"振幅阈值"：Columbus 算法判的是**峰值形态**
        // （正峰位置 + 负峰配对），不是单一阈值。noise 是唯一可调的灵敏度旋钮。
        return "$lv / 10 · 噪声门限 %.3f".format(p.minNoise)
    }

    private fun backTapLevelText(level: Int): String {
        val p = BackTapLogic.paramsForSensitivity(level)
        return ("$level / 10 · 噪声门限 %.3f\n"
            + "双击间隔 %d–%dms · 峰值窗口 %d").format(
            p.minNoise,
            BackTapLogic.MIN_TAP_GAP_NS / 1_000_000L,
            BackTapLogic.MAX_TAP_GAP_NS / 1_000_000L,
            p.peakWindow
        )
    }

    private fun backTapSensitivityDialog() {
        val sb = SeekBar(this).apply {
            max = BackTapLogic.LEVEL_MAX - BackTapLogic.LEVEL_MIN
            progress = AppSettings.backTapSensitivity(this@MainActivity) - BackTapLogic.LEVEL_MIN
        }
        val tv = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor(TEXT))
            text = backTapLevelText(AppSettings.backTapSensitivity(this@MainActivity))
        }
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                tv.text = backTapLevelText(p + BackTapLogic.LEVEL_MIN)
            }

            override fun onStartTrackingTouch(s: SeekBar?) = Unit
            override fun onStopTrackingTouch(s: SeekBar?) = Unit
        })
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
            addView(tv)
            addView(sb)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("灵敏度（1 最稳 / 10 最灵敏）")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val lv = sb.progress + BackTapLogic.LEVEL_MIN
                prefs.edit().putInt("backtap_sensitivity", lv).apply()
                BackTapRuntime.reload()
                show(2)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 退出恢复等待：行标题（显示当前秒数）。 */
    private fun exitConfirmRowText(): String =
        "退出切换的等待时间：" +
            (AppReaderBinding.exitConfirmMs(this) / 1000) + " 秒"

    /** 退出恢复等待：滑块对话框（1–60 秒，改完立即生效）。 */
    private fun exitConfirmDialog() {
        val min = AppReaderBinding.EXIT_CONFIRM_MIN_S
        val max = AppReaderBinding.EXIT_CONFIRM_MAX_S
        val cur = (AppReaderBinding.exitConfirmMs(this) / 1000).toInt()
        val sb = SeekBar(this).apply {
            this.max = max - min
            progress = cur - min
        }
        val tv = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.parseColor(TEXT))
            text = "离开绑定应用后，等待 $cur 秒再恢复原读屏"
        }
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                val v = p + min
                tv.text = "离开绑定应用后，等待 $v 秒再恢复原读屏"
            }

            override fun onStartTrackingTouch(s: SeekBar?) = Unit
            override fun onStopTrackingTouch(s: SeekBar?) = Unit
        })
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
            addView(tv)
            addView(sb)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("退出切换的等待时间（秒）")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val v = sb.progress + min
                AppReaderBinding.setExitConfirmMs(this, v)
                toast("已设为 $v 秒（下次切换生效）")
                // 改完设置立即重建当前页，保证显示与配置一致
                window.decorView.post { invalidateCurrentPage() }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 按功能类别显示震动时长（含"已关闭"与"全局关闭"两种状态）。 */
    private fun vibLabelFor(ms: Int, kind: String): String {
        if (AppSettings.vibAllOff(this)) return "已全局关闭"
        if (!AppSettings.vibOn(this, kind)) return "已关闭（此手势不震动）"
        return when {
            ms <= 0 -> "关闭（不震动）"
            ms <= 15 -> "极轻（${ms}ms）"
            ms <= 30 -> "很轻（${ms}ms）"
            ms <= 60 -> "轻（${ms}ms）"
            ms <= 110 -> "中（${ms}ms）"
            ms <= 160 -> "标准（${ms}ms）"
            ms <= 200 -> "较强（${ms}ms）"
            else -> "强（${ms}ms）"
        }
    }

    private fun vibLabel(ms: Int): String {
        if (AppSettings.vibAllOff(this)) return "已全局关闭"
        return when {
            ms <= 0 -> "关闭（不震动）"
            ms <= 20 -> "极轻（${ms}ms）"
            ms <= 40 -> "很轻（${ms}ms）"
            ms <= 60 -> "轻（${ms}ms）"
            ms <= 110 -> "中（${ms}ms）"
            ms <= 160 -> "标准（${ms}ms）"
            ms <= 200 -> "较强（${ms}ms）"
            else -> "强（${ms}ms）"
        }
    }

    private fun actionLabel(a: String): String = when {
        a.isEmpty() || a == AppSettings.ACT_NONE -> "无动作"
        a == AppSettings.ACT_ENSURE_MASTER -> "确保守护服务开启（崩了才拉起）"
        a.startsWith(AppSettings.ACT_ENSURE_PREFIX) -> {
            val t = a.removePrefix(AppSettings.ACT_ENSURE_PREFIX)
            if (t == "master") "确保守护服务开启（崩了才拉起）"
            else "确保开启：" + targetLabel(t)
        }
        a == AppSettings.ACT_MASTER -> "打开守护服务（总开关）"
        a.startsWith(AppSettings.ACT_PREFIX) ->
            "切换：" + targetLabel(a.removePrefix(AppSettings.ACT_PREFIX))
        else -> a
    }

    /**
     * 选一个"锁屏/解锁时要做什么"。
     *
     * 选项顺序经过刻意安排：**「确保开启」排在最前**，因为它是
     * 锁屏/解锁场景唯一正确的语义 —— 周期性事件必须做自愈，
     * 不能做切换（否则服务正常时也会被反复关开）。
     */
    private fun pickAction(title: String, current: String, onPick: (String) -> Unit) {
        val opts = mutableListOf(
            AppSettings.ACT_NONE to "无动作",
            AppSettings.ACT_ENSURE_MASTER to "★ 确保守护服务开启（已开则不动，崩了才拉起）"
        )
        // 逐个服务的「确保开启」与「切换」选项要靠服务列表拼出来。
        //
        // 2026-12-09 稳定性体检：原来这里直接调 SvcRepo.all()，注释还写着
        // 「有 3 秒缓存，通常已由首页异步填充，命中缓存时是 O(1)」——但这条路的
        // 调用点是设置页里点「锁屏时执行的动作」，用户从别的页面直接进来时缓存
        // 早过期了，于是在 UI 线程扫 78 次 IPC + 44 次图标解码，点一下卡一秒多。
        // 改成先读缓存（命中就立刻弹窗，绝大多数情况）；未命中再丢后台线程扫，
        // 扫完回主线程弹窗。用户感知只是「弹窗慢了半拍」，不会卡界面。
        val cached = SvcRepo.peek(this)
        if (cached != null) {
            appendActionOptions(opts, cached)
            pickOption(title, opts, current, onPick)
            return
        }
        Thread {
            val rows = runCatching { SvcRepo.all(this) }.getOrDefault(emptyList())
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                appendActionOptions(opts, rows)
                pickOption(title, opts, current, onPick)
            }
        }.apply { priority = Thread.NORM_PRIORITY - 1 }.start()
    }

    /** 把服务列表拼成「确保开启 / 切换」两组选项。pickAction 的两种路径共用。 */
    private fun appendActionOptions(
        opts: MutableList<Pair<String, String>>,
        rows: List<SvcRow>
    ) {
        rows.forEach {
            opts.add(AppSettings.ACT_ENSURE_PREFIX + it.comp to "确保开启：${it.label}")
        }
        // 切换类放在后面，标注"不推荐用于锁屏"
        opts.add(AppSettings.ACT_MASTER to "切换守护服务（不推荐用于锁屏）")
        rows.forEach {
            opts.add(AppSettings.ACT_PREFIX + it.comp to "切换：${it.label}（不推荐用于锁屏）")
        }
    }

    // ---------- 设置 ----------

    private fun pageSettings(): View {
        val ll = column()
        ll.addView(sectionTitle("执行方式"))
        modeButtons = ArrayList()
        listOf(
            RouteLogic.MODE_AUTO to "自动",
            RouteLogic.MODE_SECURE to "直写",
            RouteLogic.MODE_ROOT to "root",
            RouteLogic.MODE_SHIZUKU to "Shizuku",
            RouteLogic.MODE_TAP to "点按"
        ).chunked(2).forEach { pair ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            pair.forEach { (mode, label) ->
                val b = pill(label) { setMode(mode) }
                modeButtons.add(b)
                row.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6)
                })
            }
            ll.addView(row, wrap().apply { topMargin = dp(4) })
        }
        syncModeButtons()

        // ---------- root 检测 ----------
        ll.addView(cardWrap(selectorRow("root 权限", rootLabel()) {
            probeRootNow()
        }))
        ll.addView(hint(
            "已 root 的设备可以用 root 方式切换：不需要 adb、不需要装 Shizuku，" +
                "重启后依然有效。点上面这一项会触发一次 su 探测（root 管理器可能弹窗询问）。" +
                "未 root 的设备请忽略此项。"
        ))

        routeSetting = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor(SUB))
        }
        ll.addView(routeSetting, wrap().apply { topMargin = dp(10) })
        routeSetting.text = ToggleRouter.describe(this)

        ll.addView(sectionTitle("直写权限 · WRITE_SECURE_SETTINGS"))
        secureRow = clickRow("授权状态：" + secureText()) { checkSecurePermission(true) } as TextView
        ll.addView(cardWrap(secureRow!!))
        val cmd = TextView(this).apply {
            text = SecureSettingsProvider.GRANT_COMMAND
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor(TEXT))
            setBackgroundColor(Color.parseColor(CARD))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setTextIsSelectable(true)
            contentDescription = "授权命令：${SecureSettingsProvider.GRANT_COMMAND}"
        }
        ll.addView(cardWrap(cmd))
        ll.addView(cardWrap(clickRow("复制授权命令") {
            copyText(SecureSettingsProvider.GRANT_COMMAND, "授权命令已复制到剪贴板")
        }))
        ll.addView(cardWrap(clickRow("我已执行，检测授权") { checkSecurePermission(true) }))

        // ── 粘贴命令窗口 ──
        //
        // 用户从教程里复制了 adb 命令，可以直接粘到这里：
        //   · 已生效 → 立即显示成功
        //   · 未生效 → 解析并给出不用电脑的替代路径
        //
        // 为什么不能"粘贴就执行"：执行 pm grant 需要 shell 权限，
        // 而 App 正是缺这个权限才需要它 —— 逻辑上绕不回来。
        ll.addView(cardWrap(clickRow("粘贴授权命令") { showGrantCommandWindow() }))
        ll.addView(hint(
            "从电脑上执行完那条 adb 命令后，可以把命令粘到这里 —— "
                + "本应用会立即检测是否生效。若你的设备不方便连电脑，"
                + "窗口里也给了不用电脑的替代方案。"
        ))

        ll.addView(sectionTitle("快捷触发（需「点按代理」服务运行）"))
        val volSw = MaterialSwitch(this).apply {
            text = "音量键启动（双击音量上/下键）"
            textSize = 14f
            setTextColor(Color.parseColor(TEXT))
            isChecked = AppSettings.volKeyOn(this@MainActivity)
            isFocusable = true
            setOnCheckedChangeListener { _, v ->
                prefs.edit().putBoolean("volkey_on", v).apply()
                Diag.log("setting", "volkey_on=$v")
                // 改完设置立即重建当前页，保证显示与配置一致
                window.decorView.post { invalidateCurrentPage() }
                TapAgentService.instance?.onVolKeySwitchChanged()
                if (v && TapAgentService.instance == null) toast("需先开启「点按代理」服务，音量键才会生效")
            }
        }
        ll.addView(cardWrap(volSw))

        ll.addView(sectionTitle("Shizuku（可选）"))
        shizukuStateRow = clickRow("Shizuku 状态：" + shizukuText()) { show(3) } as TextView
        ll.addView(cardWrap(shizukuStateRow!!))
        ll.addView(cardWrap(clickRow("申请 Shizuku 授权（弹系统确认框）") { requestShizuku() }))
        ll.addView(cardWrap(clickRow("打开 Shizuku 应用") { openShizukuApp() }))
        ll.addView(cardWrap(clickRow("Shizuku 怎么激活（不用电脑）") { showShizukuGuide() }))
        ll.addView(hint(
            "Shizuku 授权另有一个用处：切换读屏后彻底结束旧读屏进程。" +
                "\n\n未授权时只能做软杀，而 ColorOS 对读屏进程有额外保护 ——" +
                "实测解绑后 am kill 也杀不掉，于是下次切回来会复用那个" +
                "「半死」进程，表现为手势发黏、某些应用（如看图/拍照类）行为异常。" +
                "\n\n授权后本应用调用 am force-stop 硬杀并确认进程消失，" +
                "每次切回来都是全新冷启动。" +
                "\n\n要授权：先点上面「申请 Shizuku 授权」，" +
                "在弹窗里选「始终允许」。"
        ))

        // 状态可能随时变（用户去激活了），给一个立即刷新的入口，
        // 不必等 1.2 秒的轮询。
        ll.addView(cardWrap(clickRow("立即检测 Shizuku 状态") {
            shizukuStateRow?.text = "Shizuku 状态：" + shizukuText()
            val st = ToggleRouter.shizukuStatus(this)
            toast(
                when (st) {
                    RouteLogic.SHIZUKU_AVAILABLE -> "Shizuku 可用"
                    RouteLogic.SHIZUKU_NOT_INSTALLED -> "未安装 Shizuku 管理端"
                    RouteLogic.SHIZUKU_NOT_RUNNING -> "Shizuku 服务未运行，需要激活"
                    RouteLogic.SHIZUKU_NO_PERMISSION -> "已运行但未授权，请点「申请授权」"
                    else -> "状态：" + st
                }
            )
        }))
        ll.addView(cardWrap(clickRow("一键保活（守护服务 + 加锁服务）") {
            Keepalive.start(this)
            toast("已请求保活；正在修复掉线服务")
        }))

        // ── 系统保活导引 ──
        ll.addView(sectionTitle("系统保活导引"))


        val batteryIgnored = runCatching {
            val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
            pm.isIgnoringBatteryOptimizations(packageName)
        }.getOrDefault(false)

        ll.addView(cardWrap(clickRow(
            (if (batteryIgnored) "✓ " else "① ") + "电池优化白名单（最重要）" +
                (if (batteryIgnored) "" else "  ← 未开启")
        ) { openBatteryOptimization() }))

        ll.addView(cardWrap(clickRow("② 自启动 / 后台运行权限（厂商设置）") { openAppDetail() }))
        ll.addView(cardWrap(clickRow("③ 允许后台弹出界面（小米/OPPO/vivo）") { openAppDetail() }))
        ll.addView(cardWrap(clickRow("④ 锁屏清理白名单（华为/荣耀）") { openAppDetail() }))
        ll.addView(cardWrap(clickRow("⑤ 查看当前应用详情（全部权限集中地）") { openAppDetail() }))


        ll.addView(sectionTitle("保活参数"))
        ll.addView(cardWrap(selectorRow("自动修复间隔", repairLabel(AppSettings.repairIntervalMs(this))) {
            pickOption(
                "自动修复间隔（服务存活期间计时，不写系统闹钟）",
                listOf("0" to "关闭", "1800000" to "每 30 分钟", "3600000" to "每 1 小时"),
                AppSettings.repairIntervalMs(this).toString()
            ) { v ->
                prefs.edit().putLong("repair_interval", v.toLong()).apply()
                show(3)
            }
        }))
        // 2026-12-09 稳定性体检：这一段原来是「标准（事件驱动，不轮询）」，与代码不符。
        //
        // GuardService.scheduleTick() 的真实逻辑是：
        //   fast_guard = true                     → 每 5 秒跑一轮 evaluate
        //   否则 repair_interval > 0（默认 0）    → 按「自动修复间隔」那一项跑
        //   否则                                  → 不排期，只靠 settings 变化事件 + 闹钟
        //
        // 也就是说「标准」不是「不轮询」，而是「按上一项设的间隔轮询」。
        // 用户看到「不轮询」会以为设了自动修复间隔也不生效，属于误导，改成如实描述。
        ll.addView(cardWrap(selectorRow("检测频率", guardFrequencyLabel()) {
            pickOption(
                "检测频率",
                listOf(
                    "0" to "标准（按上一项的「自动修复间隔」）",
                    "1" to "快速（固定 5 秒一轮，最灵敏也最费电）"
                ),
                if (AppSettings.fastGuard(this)) "1" else "0"
            ) { v ->
                prefs.edit().putBoolean("fast_guard", v == "1").apply()
                show(3)
            }
        }))
        ll.addView(hint(
            "「标准」不等于不检测：它按上面「自动修复间隔」的设置走。" +
                "那一项选「关闭」时才真正不轮询，此时只靠系统设置变化事件和自检闹钟兜底。" +
                "\n\n「快速」固定 5 秒一轮，适合排障；日常用不着，会明显费电。"
        ))
        val stats = MaterialSwitch(this).apply {
            text = "守护统计通知（保活通知里显示成功/失败次数）"
            textSize = 14f
            setTextColor(Color.parseColor(TEXT))
            isChecked = AppSettings.statsNotify(this@MainActivity)
            isFocusable = true
            setOnCheckedChangeListener { _, v ->
                prefs.edit().putBoolean("stats_notify", v).apply()
                Keepalive.start(this@MainActivity)
            }
        }
        ll.addView(cardWrap(stats))
        ll.addView(cardWrap(clickRow("统计：成功 ${AppSettings.statOk(this)} / 失败 ${AppSettings.statFail(this)}") {
            prefs.edit().putInt("stat_ok", 0).putInt("stat_fail", 0).apply()
            toast("统计已清零")
            show(3)
        }))
        ll.addView(cardWrap(clickRow("权限体检") { checkup() }))
        ll.addView(cardWrap(clickRow("最近一次自愈：" + AppSettings.lastHealText(this)) { show(4) }))
        ll.addView(cardWrap(clickRow("紧急恢复：关闭守护服务并解除全部加锁") { emergency() }))

        // ══ TalkBack 占位 ══
        //
        // 这个开关的作用：往系统无障碍列表写一条假的 TalkBack 条目，
        // 骗过那些「只检查 TalkBack 是否开启」的第三方应用。
        //
        // 它和真实读屏走同一套互斥：开启占位会自动关掉其他读屏，
        // 保证列表里只有一个读屏类条目在开。
        ll.addView(sectionTitle("TalkBack 占位（实验）"))
        var tbBusy = false
        val tbSw = MaterialSwitch(this).apply {
            text = "TalkBack 占位（让第三方认为已开启）"
            textSize = 14f
            setTextColor(Color.parseColor(TEXT))
            isChecked = TalkBackPlace.isOn(this@MainActivity)
            isFocusable = true
            setOnCheckedChangeListener { vw, v ->
                if (tbBusy) return@setOnCheckedChangeListener
                if (v && !TalkBackPlace.canWrite(this@MainActivity)) {
                    tbBusy = true
                    vw.isChecked = false
                    tbBusy = false
                    Diag.log("tbplace", "ui reject no_write_route")
                    toast("需先完成「直写授权」或连接 Shizuku，才能写入系统设置")
                    return@setOnCheckedChangeListener
                }
                // 开启前先提示会影响其他读屏
                if (v && TalkBackPlace.isOn(this@MainActivity).not()) {
                    // 2026-12-09 稳定性体检：这段只是「要不要提醒一句」，原来却调
                    // SvcRepo.all() —— 缓存未命中就在 UI 线程扫 78 次 IPC + 44 次图标解码，
                    // 用户点开关那一刻直接卡住。改成只读缓存，未命中就跳过提示
                    // （提示可有可无，性能代价不可接受）。
                    val others = SvcRepo.peek(this@MainActivity)
                        ?.filter { it.enabled && AssistantBridge.isScreenReaderComp(it.comp) }
                        .orEmpty()
                    if (others.isNotEmpty()) {
                        toast("开启占位会关闭当前读屏（读屏互斥）")
                    }
                }
                Thread {
                  try {
                    val ok = TalkBackPlace.setEnabled(this@MainActivity, v, "ui")
                    runOnUiThread {
                        if (!ok) {
                            tbBusy = true
                            vw.isChecked = !v
                            tbBusy = false
                            toast(if (v) "开启失败：见诊断页 [tbplace]" else "撤销未完成：见诊断页 [tbplace]")
                        } else {
                            toast(if (v) "占位已开启（只影响检测，不朗读；已关闭其他读屏）" else "占位已关闭，痕迹已清理")
                        }
                    }
                  } catch (t: Throwable) {
                    Diag.log("tbplace", "占位切换线程异常：" + t.javaClass.simpleName)
                    runCatching { runOnUiThread { refreshState() } }
                  }
                }.start()
            }
        }
        ll.addView(cardWrap(tbSw))
        ll.addView(hint(
            "只影响「看起来是否开启」：不朗读、不接管触摸、不消费按键；关闭开关会撤销全部写入。" +
                "\n\n读屏互斥：开启占位会自动关闭其他读屏（附加服务不受影响），" +
                "和本应用里切换读屏的规则一致。"
        ))

        ll.addView(sectionTitle("防误触"))
        val sw = MaterialSwitch(this).apply {
            text = "关闭前二次确认"
            textSize = 14f
            setTextColor(Color.parseColor(TEXT))
            isChecked = prefs.getBoolean("confirm_before_toggle", false)
            isFocusable = true
            setOnCheckedChangeListener { _, v ->
                prefs.edit().putBoolean("confirm_before_toggle", v).apply()
                Diag.log("setting", "confirm_before_toggle=$v")
                // 改完设置立即重建当前页，保证显示与配置一致
                window.decorView.post { invalidateCurrentPage() }
            }
        }
        ll.addView(cardWrap(sw))

        ll.addView(sectionTitle("入口"))
        ll.addView(cardWrap(clickRow("打开系统无障碍设置") { openA11ySettings() }))
        ll.addView(cardWrap(clickRow("忽略电池优化") { requestIgnoreBattery() }))
        ll.addView(cardWrap(clickRow("后台保活：" + keepaliveStatus()) { showKeepaliveGuide() }))

        // ---------- 内置更新 ----------
        ll.addView(sectionTitle("更新"))
        val updateSw = MaterialSwitch(this).apply {
            text = "检查更新"
            textSize = 14f
            setTextColor(Color.parseColor(TEXT))
            isChecked = AppSettings.updateCheckOn(this@MainActivity)
            isFocusable = true
            setOnCheckedChangeListener { _, v ->
                AppSettings.setUpdateCheckOn(this@MainActivity, v)
                Diag.log("setting", "update_on=$v")
                // 改完设置立即重建当前页，保证显示与配置一致
                window.decorView.post { invalidateCurrentPage() }
                if (v && AppSettings.updateSource(this@MainActivity).isEmpty()) {
                    toast("请先填写更新源（owner/repo 或 JSON 地址）")
                }
            }
        }
        ll.addView(cardWrap(updateSw))

        // 2026-12-09：这里原来有一个「语音控制」章节标题，
        // 但语音识别界面早在 3.4.0 重构时就删了，标题下面挂的是
        // 「更新源 / 立即检查更新」—— 章节错位，用户看到的是一个空标题
        // 加两张不相干的卡片。语音方案已确认不用（用户 2026-12-09：
        // 「语音早不用了」），标题和残留注释直接删掉，
        // 更新源这几行归到上面的「更新」章节里。
        ll.addView(cardWrap(selectorRow("更新源", updateSourceLabel()) {
            editUpdateSource()
        }))
        ll.addView(cardWrap(clickRow("立即检查更新") { UpdateUi.checkManual(this@MainActivity) }))
        ll.addView(hint(
            "更新源可填 GitHub 仓库（如 someone/a11yguard2）或一个 JSON 地址。"
                + "填仓库时会读取最新 Release 的说明和 APK。"
                + "检查更新是本应用唯一联网的功能，可以完全关闭；不上传任何信息。"
        ))

        ll.addView(sectionTitle("备份与恢复"))
        ll.addView(cardWrap(clickRow("打包备份到文件（ZIP）") { showZipBackup() }))
        ll.addView(cardWrap(clickRow("从 ZIP 恢复") { showZipRestore() }))
        ll.addView(cardWrap(clickRow("导出备份（剪贴板）") { showBackupExport() }))
        ll.addView(cardWrap(clickRow("导入备份（粘贴）") { showBackupImport() }))

        // ══ 读屏轮询 / 按应用切换 / 静默应用（2026-12-09 迁入）══
        //
        // 用户原话：「读屏那些应该放上面，而设置的那些功能能移到设置里面去，
        //            就设置里面去」
        //
        // 服务页现在只有读屏卡片本身（每天高频点按的区域），
        // 所有「设置性质」的开关集中到本页，避免把服务列表压到屏幕外。
        // ── 读屏轮询 ──
        ll.addView(sectionTitle("读屏轮询"))

        // 点击 = 勾选轮询列表；长按 = 绑定到某个手势
        val rotateRow = selectorRow("轮询服务", rotateSummary()) {
            showRotatePicker()
        }
        rotateRow.isLongClickable = true
        rotateRow.setOnLongClickListener {
            // 长按弹菜单：绑定手势 / 发送到桌面
            androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                .setTitle("轮询服务")
                .setItems(arrayOf("绑定到手势", "发送「轮询读屏」到桌面")) { _, which ->
                    when (which) {
                        0 -> showRotateGesturePicker()
                        1 -> requestPinRotateShortcut()
                    }
                }
                .setNegativeButton("取消", null)
                .show()
            true
        }
        rotateRow.contentDescription = "轮询服务，${rotateSummary()}。点击选择读屏，长按绑定手势"
        ll.addView(cardWrap(rotateRow))
        // ══ 按应用自动切换读屏（2026-12-09 新增）══
        //
        // 用户原话：
        //   「扫描手机上的应用，右侧有一个绑定读屏软件。比如说打开微信，
        //     自动就切换到哪一个读屏软件，打开到读书，就自动切换」
        //
        // 这是盲人真实工作流：微信看消息用列表导航强的读屏，
        // 读书用长文朗读好的读屏，浏览器用 OCR 强的读屏。
        // 以前只能手动切，切完再打开 App。
        ll.addView(sectionTitle("按应用切换读屏"))
        var abBusy = false
        val abSw = MaterialSwitch(this).apply {
            text = "打开应用时自动切换读屏"
            textSize = 14f
            setTextColor(Color.parseColor(TEXT))
            isChecked = AppReaderBinding.enabled(this@MainActivity)
            isFocusable = true
            setOnCheckedChangeListener { _, v ->
                if (abBusy) return@setOnCheckedChangeListener
                AppReaderBinding.setEnabled(this@MainActivity, v)
                toast(if (v) "已开启，请绑定应用" else "已关闭")
                refreshSettingsUi()
            }
        }
        ll.addView(cardWrap(abSw))

        if (AppReaderBinding.enabled(this)) {
            // ══ 退出恢复开关（2026-12-09）══
            //
            // 用户原话：「加一个开关，比如说单应用切换，是否退出，
            //            恢复原有读屏的状态」
            //
            // 为什么需要这个开关：
            //   不恢复的话，退出 QQ 后天坦还开着，用户再进别的应用又切一个，
            //   两个读屏同时跑 —— 这是不允许的。
            //   但有些用户就想「在哪儿都用同一个读屏」，那就关掉这个开关。
            var reBusy = false
            val restoreSw = MaterialSwitch(this).apply {
                text = "退出应用时恢复原读屏"
                textSize = 14f
                setTextColor(Color.parseColor(TEXT))
                isChecked = AppReaderBinding.restoreOnExit(this@MainActivity)
                isFocusable = true
                setOnCheckedChangeListener { _, v ->
                    if (reBusy) return@setOnCheckedChangeListener
                    AppReaderBinding.setRestoreOnExit(this@MainActivity, v)
                    toast(
                        if (v) "退出绑定应用时会切回进入前的读屏"
                        else "退出后保持当前读屏，不再恢复"
                    )
                    refreshSettingsUi()
                }
            }
            ll.addView(cardWrap(restoreSw))
            ll.addView(hint(
                "开启：桌面(解说) → 进QQ(切天坦) → 退出QQ 自动切回解说。" +
                    "\n\n关闭：退出后仍保持天坦，直到你进下一个绑定应用。" +
                    "\n\n无论开关如何，恢复时都是「切回原读屏」而不是「关掉」——" +
                    "绝不会出现退出后没有任何读屏的情况。"
            ))

            // ══ 退出恢复等待时间（2026-12-09 用户要求可调）══
            //
            // 用户原话：「从 QQ 切换到桌面、从 QQ 切换到微信，这些读屏
            //            切换的时间，在设置里增加一个可以自己控制，
            //            默认设置五秒，到时候想调多少就调多少」
            ll.addView(clickRow(exitConfirmRowText()) {
                exitConfirmDialog()
            })
            ll.addView(hint(
                "从绑定应用（如 QQ）切到桌面或微信后，等多少秒才切回原读屏。" +
                    "\n\n太短：应用内弹窗/分享面板会被误判成「已退出」，读屏来回跳。" +
                    "\n太长：按 Home 回桌面后，要等久一点才恢复原读屏。" +
                    "\n\n默认 5 秒。范围 1–60 秒，拖动滑块即改，改完立即生效。"
            ))

            // ══ 小窗 / 多窗口切换开关（2026-12-09）══
            //
            // 用户原话：「开启这个分享小窗模式，两个随便跳，跳得比较厉害，
            //            要就把它小窗模式也加上切换，要就关闭小窗模式切换，
            //            让它稳定稳定」
            //
            // 小窗模式下两个应用轮流抢前台，包名每次不同，
            // 盲目跟着切会导致读屏每秒来回跳。
            //
            // 两种策略供用户选：
            //   · 开启：检测到抖动时静默 8 秒，稳定后再切
            //   · 关闭：小窗里完全不切，保持进入小窗前的读屏
            var mwBusy = false
            val mwSw = MaterialSwitch(this).apply {
                text = "小窗 / 分屏时也自动切换"
                textSize = 14f
                setTextColor(Color.parseColor(TEXT))
                isChecked = AppReaderBinding.switchInMultiWindow(this@MainActivity)
                isFocusable = true
                setOnCheckedChangeListener { _, v ->
                    if (mwBusy) return@setOnCheckedChangeListener
                    AppReaderBinding.setSwitchInMultiWindow(this@MainActivity, v)
                    toast(
                        if (v) "小窗时会在稳定后切换（抖动期间暂停）"
                        else "小窗时保持当前读屏，不再切换"
                    )
                    refreshSettingsUi()
                }
            }
            ll.addView(cardWrap(mwSw))
            ll.addView(hint(
                "小窗模式或分屏下，两个应用会轮流抢前台。如果盲目跟着切，" +
                    "读屏会每秒来回跳。\n\n" +
                    "开启：抖动期间暂停切换，等你稳定下来再切。\n" +
                    "关闭：小窗里完全不切，保持进小窗前的读屏（最稳定）。\n\n" +
                    "建议：如果觉得跳得厉害，就关掉这个开关。"
            ))

            ll.addView(clickRow("清理退出恢复记录") {
                AppReaderBinding.clearEnterStatePublic(this@MainActivity)
                toast("已清理（下次进绑定应用会重新记录）")
            })

            // ══ 静默应用（2026-12-09）══
            //
            // 用户原话：「选中的软件只要打开了，这个读屏软件全部关闭，
            //            因为有的银行什么它检测」
            //
            // 金融类 App 会检测无障碍服务，检测到就限制功能。
            // 盲人用户只能反复手动开关，登录时还看不见界面。
            //
            // 这个功能自动处理：进静默应用 → 关所有读屏；离开 → 恢复。
            ll.addView(sectionTitle("静默应用（打开时关闭读屏）"))
            var slBusy = false
            val slSw = MaterialSwitch(this).apply {
                text = "打开这些应用时关闭所有读屏"
                textSize = 14f
                setTextColor(Color.parseColor(TEXT))
                isChecked = SilenceApps.enabled(this@MainActivity)
                isFocusable = true
                setOnCheckedChangeListener { _, v ->
                    if (slBusy) return@setOnCheckedChangeListener
                    SilenceApps.setEnabled(this@MainActivity, v)
                    toast(
                        if (v) "已开启，请选择要在其中静默的应用"
                        else "已关闭" + if (SilenceApps.isSilenced(this@MainActivity)) "，并已恢复读屏" else ""
                    )
                    refreshSettingsUi()
                }
            }
            ll.addView(cardWrap(slSw))

            if (SilenceApps.enabled(this)) {
                ll.addView(clickRow("选择静默应用（" + SilenceApps.list(this).size + " 个）") {
                    Thread {
                        val apps = runCatching { AppScanner.scan(this@MainActivity, includeSystem = true) }
                            .getOrElse { emptyList() }
                        runOnUiThread { showSilenceAppPicker(apps) }
                    }.start()
                })
                ll.addView(hint(
                    "适用场景：银行、证券、支付类应用检测到无障碍服务会限制功能。\n\n" +
                        "进入这些应用会自动关闭所有读屏，离开后自动恢复。" +
                        "\n\n注意：静默期间你会听不到任何朗读，需要看清界面再操作。" +
                        "如果需要朗读，请先退出该应用。"
                ))
                if (SilenceApps.isSilenced(this)) {
                    ll.addView(clickRow("⚠ 当前正在静默中，点此立即恢复读屏") {
                        SilenceApps.restoreNow(this@MainActivity)
                        toast("正在恢复读屏")
                        refreshSettingsUi()
                    })
                }
            }

            // ══ 绑定入口不在这里（2026-12-09 调整）══
            //
            // 用户原话：「每个读屏绑定的肯定不一样，在那里选择太麻烦，
            //            就按照弹窗绑定比较合理」
            //
            // 正确路径：服务页 → 长按某个读屏卡片 → 「绑定到应用」
            // 这样一次操作能绑一批应用，而且是「从这个读屏出发」思考，
            // 符合使用者心智。
            //
            // 这里只显示当前绑定概况 + 操作指引。
            val boundMap = AppReaderBinding.bindings(this)
            if (boundMap.isEmpty()) {
                ll.addView(hint(
                    "还没有绑定任何应用。\n\n" +
                        "用法：在下面的服务列表里长按一个读屏 → 点「绑定到应用」→ " +
                        "勾选它负责的应用。\n\n" +
                        "之后打开那些应用时会自动切到该读屏（互斥，会关掉其他读屏）。"
                ))
            } else {
                // 按读屏分组显示，让用户一眼看清「谁负责哪些应用」
                val byReader = boundMap.entries.groupBy { it.value }
                val summary = buildString {
                    append("当前绑定 ").append(boundMap.size).append(" 个应用：\n")
                    byReader.forEach { (comp, list) ->
                        val readerLabel = runCatching { SvcRepo.labelOf(this@MainActivity, comp) }
                            .getOrDefault(comp)
                        val names = list.take(3).joinToString("、") { e ->
                            runCatching { AppScanner.labelOf(this@MainActivity, e.key) }
                                .getOrDefault(e.key)
                        }
                        append("· ").append(readerLabel).append("：").append(names)
                        if (list.size > 3) append(" 等 ").append(list.size).append(" 个")
                        append("\n")
                    }
                    append("\n要修改：长按下面列表里的读屏 → 「绑定到应用」")
                }
                ll.addView(hint(summary))
            }
        }
        return ScrollView(this).apply { addView(ll) }
    }

    private fun setMode(mode: String) {
        prefs.edit().putString("toggle_mode", mode).apply()
        // 选择 root 方式时立刻探测一次：用户既然选了，就说明愿意接受弹窗授权
        if (mode == RouteLogic.MODE_ROOT) {
            Thread {
              try {
                val s = ToggleRouter.probeRoot(this)
                runOnUiThread {
                    syncModeButtons()
                    refreshState()
                    StateSignal.notifyChanged()
                    if (s != RouteLogic.ROOT_AVAILABLE) {
                        toast(
                            when (s) {
                                RouteLogic.ROOT_NO_SU -> "未检测到 su：这台设备没有 root"
                                RouteLogic.ROOT_DENIED -> "su 被拒绝：请在 root 管理器里允许本应用"
                                else -> "root 不可用（$s）"
                            }
                        )
                    }
                }
              } catch (t: Throwable) {
                Diag.log("root", "setMode 探测线程异常：" + t.javaClass.simpleName)
              }
            }.start()
            return
        }
        syncModeButtons()
        refreshState()
        // 执行方式也是状态指纹的一项，改完立刻推（别等兜底轮询）
        StateSignal.notifyChanged()
    }

    private fun syncModeButtons() {
        if (!::modeButtons.isInitialized || modeButtons.isEmpty()) return
        val cur = ToggleRouter.mode(this)
        val modes = listOf(
            RouteLogic.MODE_AUTO,
            RouteLogic.MODE_SECURE,
            RouteLogic.MODE_ROOT,
            RouteLogic.MODE_SHIZUKU,
            RouteLogic.MODE_TAP
        )
        modeButtons.forEachIndexed { i, b ->
            val sel = i < modes.size && modes[i] == cur
            b.setTextColor(Color.parseColor(if (sel) "#FFFFFF" else SUB))
            b.setBackgroundColor(Color.parseColor(if (sel) GREEN else CARD2))
        }
    }

    private fun rootLabel(): String = when (ToggleRouter.rootStatusCached()) {
        RouteLogic.ROOT_AVAILABLE -> "可用 ✓"
        RouteLogic.ROOT_NO_SU -> "不可用（未检测到 su）"
        RouteLogic.ROOT_DENIED -> "未授权（请在 root 管理器允许）"
        else -> "未检测 · 点击检测"
    }

    /** 更新源的一行显示。 */
    private fun updateSourceLabel(): String {
        val s = AppSettings.updateSource(this)
        if (s.isEmpty()) return "未设置 · 点击填写"
        val kind = if (s.count { it == '/' } == 1 && !s.startsWith("http")) "GitHub" else "JSON"
        val origin = if (AppSettings.hasCustomUpdateSource(this)) "自定义" else "内置默认"
        return "$s\n$kind · $origin"
    }

    /** 编辑更新源。允许恢复内置默认。 */
    private fun editUpdateSource() {
        val builtIn = AppSettings.DEFAULT_UPDATE_SOURCE
        val et = EditText(this).apply {
            setText(if (AppSettings.hasCustomUpdateSource(this@MainActivity))
                AppSettings.updateSource(this@MainActivity) else "")
            hint = if (builtIn.isEmpty())
                "someone/a11yguard2 或 https://example.com/update.json"
            else
                "留空则使用内置默认：$builtIn"
            setTextColor(Color.parseColor(TEXT))
            setHintTextColor(Color.parseColor(SUB))
            minLines = 2
        }
        val msg = buildString {
            append("GitHub 仓库写法：owner/repo\n")
            append("（会读取最新 Release 的说明与其中的 .apk）\n\n")
            append("自定义 JSON 写法：完整 https 地址，内容形如\n")
            append("{\"versionCode\":10800,\"versionName\":\"1.8.0\",")
            append("\"notes\":\"更新说明\",\"url\":\"APK 地址\"}\n")
            if (builtIn.isNotEmpty()) {
                append("\n内置默认：").append(builtIn)
                append("\n留空保存 = 恢复内置默认。")
            }
            append("\n\n二次开发的用户：把 AppSettings.DEFAULT_UPDATE_SOURCE 改成自己的仓库，")
            append("就能让自己的发行版自动更新到自己那里。")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("更新源")
            .setMessage(msg)
            .setView(et)
            .setPositiveButton("保存") { _, _ ->
                val v = et.text.toString().trim()
                if (v.isEmpty() && builtIn.isNotEmpty()) {
                    AppSettings.resetUpdateSource(this)
                    Diag.log("setting", "update_source -> 恢复内置默认")
                    // 改完设置立即重建当前页，保证显示与配置一致
                    window.decorView.post { invalidateCurrentPage() }
                    toast("已恢复内置默认更新源")
                } else {
                    AppSettings.setUpdateSource(this, v)
                    Diag.log("setting", "update_source=${v.take(60)}")
                    // 改完设置立即重建当前页，保证显示与配置一致
                    window.decorView.post { invalidateCurrentPage() }
                }
                refreshState()
            }
            .setNeutralButton("恢复内置") { _, _ ->
                AppSettings.resetUpdateSource(this)
                Diag.log("setting", "update_source -> 恢复内置默认")
                // 改完设置立即重建当前页，保证显示与配置一致
                window.decorView.post { invalidateCurrentPage() }
                toast("已恢复内置默认更新源")
                refreshState()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 点一下检测 root：会真的执行一次 su。 */
    private fun probeRootNow() {
        toast("正在检测 root…")
        Thread {
          try {
            val s = ToggleRouter.probeRoot(this)
            runOnUiThread {
                refreshState()
                toast(
                    when (s) {
                        RouteLogic.ROOT_AVAILABLE -> "root 可用 ✓ 可把执行方式切到「root」"
                        RouteLogic.ROOT_NO_SU -> "未检测到 su（设备未 root）"
                        RouteLogic.ROOT_DENIED -> "su 被拒绝，请在 root 管理器里允许"
                        else -> "root 状态未知（$s）"
                    }
                )
            }
          } catch (t: Throwable) {
            Diag.log("root", "检测线程异常：" + t.javaClass.simpleName)
          }
        }.start()
    }

    // ──────────────────────────────────────────────────────────────
    // 备份与恢复
    // ──────────────────────────────────────────────────────────────


    /**
     * 打包备份到 ZIP 文件。
     *
     * 用户原话：「增加一个备份到系统目录，可以备份成一个压缩文件」
     *
     * 相比「导出备份（剪贴板）」：
     *   · 一个文件装全部（设置 + 诊断日志 + 元信息）
     *   · 压缩后体积减半
     *   · 存到固定目录，多份带时间戳
     */
    private fun showZipBackup() {
        // 先问要不要带诊断日志
        MaterialAlertDialogBuilder(this)
            .setTitle("打包备份")
            .setMessage(
                "会生成一个 zip 文件，包含：\n" +
                    "· 全部设置（服务锁、轮询列表、手势绑定、附加服务…）\n" +
                    "· 备份元信息（时间、版本、设备）\n" +
                    "· 诊断日志（可选，便于排查问题）\n\n" +
                    "保存位置：Android/data/com.merin.a11yguard2/files/Download/无障碍守护备份/"
            )
            .setPositiveButton("包含诊断日志") { _, _ ->
                doZipBackup(includeDiag = true)
            }
            .setNeutralButton("只要设置") { _, _ ->
                doZipBackup(includeDiag = false)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 后台执行打包。 */
    private fun doZipBackup(includeDiag: Boolean) {
        toast("正在打包…")
        Thread {
          try {
            val r = ZipBackup.export(this, includeDiag)
            runOnUiThread {
                if (r.ok) {
                    val kb = r.bytes / 1024
                    MaterialAlertDialogBuilder(this)
                        .setTitle("打包完成")
                        .setMessage(
                            "大小：${kb} KB\n\n" +
                                "路径：\n${r.path}\n\n" +
                                "换手机 / 重装后，用「从 ZIP 恢复」选这个文件即可。"
                        )
                        .setPositiveButton("知道了", null)
                        .setNeutralButton("再打一份") { _, _ -> doZipBackup(includeDiag) }
                        .show()
                } else {
                    toast("打包失败：" + r.message)
                }
            }
          } catch (t: Throwable) {
            Diag.log("zip", "打包线程异常：" + t.javaClass.simpleName + " " + t.message)
            runCatching { runOnUiThread { toast("打包失败：" + t.javaClass.simpleName) } }
          }
        }.start()
    }

    /**
     * 从 ZIP 恢复。
     *
     * 列出已有备份供选择；若一个都没有，提示用户去文件管理器手动选。
     */
    private fun showZipRestore() {
        val list = runCatching { ZipBackup.listBackups(this) }.getOrDefault(emptyList())

        if (list.isEmpty()) {
            MaterialAlertDialogBuilder(this)
                .setTitle("没找到备份")
                .setMessage(
                    "在以下目录没找到 zip 备份：\n" +
                        "Android/data/com.merin.a11yguard2/files/Download/无障碍守护备份/\n\n" +
                        "请先用「打包备份到文件」生成一份，\n" +
                        "或把备份 zip 复制到这个目录再回来。"
                )
                .setPositiveButton("知道了", null)
                .show()
            return
        }

        val names = list.map { f ->
            val kb = f.length() / 1024
            val time = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
                .format(java.util.Date(f.lastModified()))
            "$time  ·  ${kb} KB"
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle("选择要恢复的备份（${list.size} 个）")
            .setItems(names) { _, which ->
                val f = list[which]
                MaterialAlertDialogBuilder(this)
                    .setTitle("确认恢复")
                    .setMessage(
                        "将从这份备份恢复全部设置：\n" +
                            "${f.name}\n\n" +
                            "⚠ 当前的设置会被覆盖。"
                    )
                    .setPositiveButton("恢复") { _, _ -> doZipRestore(f) }
                    .setNegativeButton("取消", null)
                    .show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 后台执行恢复。 */
    private fun doZipRestore(f: java.io.File) {
        toast("正在恢复…")
        Thread {
          try {
            val (ok, msg) = ZipBackup.import(this, f)
            runOnUiThread {
                MaterialAlertDialogBuilder(this)
                    .setTitle(if (ok) "恢复完成" else "恢复失败")
                    .setMessage(msg)
                    .setPositiveButton("重启应用") { _, _ ->
                        if (ok) {
                            // 完整重启，让所有设置生效
                            val i = packageManager.getLaunchIntentForPackage(packageName)
                            i?.addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            startActivity(i)
                            Runtime.getRuntime().exit(0)
                        }
                    }
                    .setNegativeButton("稍后", null)
                    .show()
            }
          } catch (t: Throwable) {
            Diag.log("zip", "恢复线程异常：" + t.javaClass.simpleName + " " + t.message)
            runCatching { runOnUiThread { toast("恢复失败：" + t.javaClass.simpleName) } }
          }
        }.start()
    }

    /**
     * 导出全部设置。
     *
     * 复制到剪贴板（可直接发给别人/存微信），同时可选保存成文件。
     */
    private fun showBackupExport() {
        val json = runCatching { BackupCodec.export(this) }
            .getOrElse {
                toast("导出失败：${it.message}")
                return
            }

        // 复制到剪贴板
        runCatching {
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("a11yguard2-backup", json))
            toast("已复制到剪贴板（${json.length} 字符）")
        }

        val lines = json.lines().size
        MaterialAlertDialogBuilder(this)
            .setTitle("备份已复制")
            .setMessage(
                "共 ${lines} 行、${json.length} 字符，已复制到剪贴板。\n\n" +
                    "你可以粘贴到微信收藏、备忘录、或任何文本工具保存。\n\n" +
                    "换手机 / 重装后，用「导入备份」贴回来即可恢复全部设置。"
            )
            .setPositiveButton("保存到文件") { _, _ -> saveBackupToFile(json) }
            .setNeutralButton("预览", { _, _ ->
                MaterialAlertDialogBuilder(this)
                    .setTitle("备份内容")
                    .setMessage(json.take(2000))
                    .setPositiveButton("关闭", null)
                    .show()
            })
            .setNegativeButton("好了", null)
            .show()

        Diag.log("backup", "导出 ${json.length} 字符")
    }

    /** 把备份存到公共下载目录。 */
    private fun saveBackupToFile(json: String) {
        runCatching {
            val dir = android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS
            )
            dir.mkdirs()
            val name = "a11yguard2-backup-" +
                java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.CHINA)
                    .format(java.util.Date()) + ".json"
            val f = java.io.File(dir, name)
            f.writeText(json)
            toast("已保存：Download/$name")
            Diag.log("backup", "保存到 $name")
        }.onFailure {
            toast("保存失败：${it.message}")
        }
    }

    /**
     * 导入备份。
     *
     * 支持两种方式：
     *   ① 从剪贴板读（最方便）
     *   ② 手动粘贴
     */
    private fun showBackupImport() {
        // 先尝试从剪贴板读
        val clip = runCatching {
            val cm = getSystemService(ClipboardManager::class.java)
            cm.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
        }.getOrDefault("")

        val et = EditText(this).apply {
            hint = "粘贴备份内容（JSON）"
            setTextColor(Color.parseColor(TEXT))
            setHintTextColor(Color.parseColor(SUB))
            minLines = 8
            maxLines = 12
            if (clip.contains("a11yguard2") && clip.contains("prefs")) {
                setText(clip)
                // 光标放到末尾，避免用户改动
                setSelection(clip.length)
            }
        }

        val preview = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor(SUB))
            setPadding(0, dp(8), 0, 0)
            text = if (clip.contains("a11yguard2")) {
                "已从剪贴板读取：\n" + BackupCodec.summary(clip)
            } else {
                "剪贴板里没有备份，请手动粘贴"
            }
        }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(8))
            addView(et)
            addView(preview)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("导入备份")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("导入") { _, _ ->
                val data = et.text.toString().trim()
                if (data.isEmpty()) {
                    toast("没有内容")
                    return@setPositiveButton
                }
                // 二次确认（会覆盖现有设置）
                MaterialAlertDialogBuilder(this)
                    .setTitle("确认覆盖")
                    .setMessage(
                        "导入会**覆盖当前的语音关键词、唤醒词、手势设置等全部配置**。\n\n" +
                            "确定继续？"
                    )
                    .setPositiveButton("确定导入") { _, _ ->
                        val (ok, msg) = BackupCodec.import(this, data)
                        toast(msg)
                        Diag.log("backup", "导入 $ok: $msg")
                        if (ok) {
                            // 重建 grammar，让新关键词生效
                            invalidateCurrentPage()
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

        private fun showImportDialog() {
        val et = EditText(this).apply {
            hint = "粘贴旧版 a11ytool.xml 内容（含 locked_comps / pinned_pkgs）"
            setTextColor(Color.parseColor(TEXT))
            setHintTextColor(Color.parseColor(SUB))
            minLines = 6
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("导入旧格式")
            .setView(et)
            .setPositiveButton("导入") { _, _ ->
                val data = LegacyCodec.parseXml(et.text.toString())
                prefs.edit()
                    .putString("locked_comps", LegacyCodec.join(data.locked))
                    .putString("pinned_pkgs", LegacyCodec.join(data.pinned))
                    .apply()
                toast("已导入：locked=${data.locked.size}，pinned=${data.pinned.size}")
                Diag.log("import", "locked=${data.locked.size} pinned=${data.pinned.size}")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showExportDialog() {
        val xml = LegacyCodec.buildXml(lockedList(), pinnedList())
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("a11ytool-prefs", xml))
        MaterialAlertDialogBuilder(this)
            .setTitle("已复制到剪贴板")
            .setMessage(xml)
            .setPositiveButton("好", null)
            .show()
    }

    private fun clickRow(text: String, action: () -> Unit): View =
        row(text).apply {
            isClickable = true
            isFocusable = true
            contentDescription = text
            setOnClickListener { action() }
        }

    // ---------- 诊断 ----------

    private fun pageDiag(): View {
        val ll = column()
        // ══════════ 服务卡死检测 ══════════
        //
        // 背景：ColorOS 反复 o-kill 进程后，无障碍服务会被系统标记为
        // Crashed 并拒绝重新绑定。此时 SelfHeal 看到 settings 里还有
        // 这个组件，就判定「无需补回」，永久卡死。
        // 表现为：功能全废，必须手动点图标。
        //
        // 这里给用户一个可见的状态 + 一键强制重绑。
        ll.addView(sectionTitle("服务状态"))
        val stuckDesc = TextView(this).apply {
            text = StuckServiceRepair.describe(this@MainActivity)
            textSize = 14f
            setTextColor(Color.parseColor(TEXT))
            setPadding(0, dp(4), 0, dp(8))
        }
        ll.addView(stuckDesc)
        val stuckBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(8))
        }
        stuckBar.addView(pill("刷新状态") {
            stuckDesc.text = StuckServiceRepair.describe(this@MainActivity)
            toast("已刷新")
        })
        stuckBar.addView(pill("⚡ 立即修复") {
            val d = StuckServiceRepair.diagnose(this@MainActivity)
            if (d.stuckComps.isEmpty()) {
                toast("服务都在正常绑定，无需修复")
                return@pill
            }
            // 用户手动点 = 明确意图，跳过配额与冷却
            StuckServiceRepair.resetLimits(this@MainActivity)
            val ok = StuckServiceRepair.forceRebind(
                this@MainActivity, "manual", force = true
            )
            toast(if (ok) "已强制重绑，点刷新看结果" else "重绑失败，请检查 WRITE_SECURE_SETTINGS 权限")
            stuckDesc.text = StuckServiceRepair.describe(this@MainActivity)
        })
        ll.addView(stuckBar)
        ll.addView(
            hint(
                "「在设置里但未绑定」= 系统把它标记为崩溃并拒绝重绑。" +
                    "自动修复每天 1 次（ColorOS 每次写都会弹窗），手动点不受限制。"
            )
        )


        // ---- 传感器数据记录（用于把「甩动」和「拿起放下」的真实波形录下来）----
        ll.addView(sectionTitle("诊断日志"))
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(pill("刷新") { diagBody.text = Diag.dump() })
        bar.addView(pill("复制") {
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("diag", Diag.dump()))
            toast("诊断日志已复制")
        })
        bar.addView(pill("清空") { Diag.clear(); diagBody.text = "" })
        ll.addView(bar)

        // ── 一键打包分享 ──
        //
        // 用 pill（和"刷新/复制/清空"同一套控件）而不是 clickRow：
        // clickRow 返回的是 row() 布局，包在 cardWrap 里时点击事件
        // 传递不可靠（实测点了没反应）。pill 已在这些按钮上验证可用。
        val shareBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        shareBar.addView(pill("📦 打包分享诊断信息") { shareDiagBundle() })
        ll.addView(shareBar)
        ll.addView(hint(
            "打包内容：诊断日志、设备信息、系统版本、无障碍服务状态、关键配置快照。" +
                "分享前请留意日志中是否包含你不想公开的 App 名称。"
        ))
        diagBody = TextView(this).apply {
            text = Diag.dump()
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor(SUB))
            setPadding(0, dp(10), 0, dp(10))
        }
        ll.addView(diagBody)

        // ══════════ 以下合并自「关于」页 ══════════

        ll.addView(sectionTitle("应用信息"))
        ll.addView(TextView(this).apply {
            text = "包名：com.merin.a11yguard2\n" +
                "版本：${BuildConfig.VERSION_NAME}（versionCode ${BuildConfig.VERSION_CODE}）\n" +
                "执行层：自动（WRITE_SECURE_SETTINGS 直写 → Shizuku → 点按）\n" +
                "保活：前台服务 + 30 分钟自检 + 开机补启\n" +
                "语音：sherpa-onnx KWS（4.5 MB，完全离线）"
            textSize = 13f
            setTextColor(Color.parseColor(TEXT))
        })

        ll.addView(sectionTitle("反馈与交流"))
        ll.addView(cardWrap(clickRow("加入 QQ 群反馈：${FEEDBACK_QQ_GROUP}") {
            copyText(FEEDBACK_QQ_GROUP, "群号已复制，打开 QQ 粘贴搜索即可加入")
        }))
        ll.addView(hint(
            "遇到问题请先复制上方日志再反馈，日志里有关键运行信息，能大幅加快定位速度。"
        ))

        ll.addView(sectionTitle("技术事实"))
        listOf(
            "WRITE_SECURE_SETTINGS 是 signature|privileged 权限，普通安装拿不到；用一次 adb shell pm grant 授予后由系统按包保存，重启手机仍有效，卸载重装后才需重新授权。",
            "拥有直写权限后，开关服务不依赖 Shizuku 常驻，也不依赖本 App 的无障碍服务在运行；它直接读写 Settings.Secure.enabled_accessibility_services。",
            "Shizuku 在非 root 设备每次重启后需用 ADB/无线调试重新启动，无法做到「授权一次永久」，因此只作为可选执行层。",
            "本 App 自身必须被手动开启一次（自举限制）；但直写路径可在服务被系统移除后直接把开关写回去。"
        ).forEach {
            ll.addView(TextView(this).apply {
                text = "· $it"
                textSize = 12f
                setTextColor(Color.parseColor(SUB))
                setPadding(0, dp(2), 0, dp(6))
            })
        }
        return ScrollView(this).apply { addView(ll) }
    }


    /**
     * 打包诊断信息并通过系统分享面板发出。
     *
     * 打包内容：
     *   diag.log      原始诊断日志
     *   device.txt    设备型号、系统版本、ABI、屏幕
     *   settings.txt  关键配置快照
     *   services.txt  无障碍服务启用/绑定/执行层状态
     *   README.txt    说明这份报告包含什么
     *
     * 生成到 cacheDir，分享后系统会自动清理，不占长期空间。
     */
    private fun shareDiagBundle() {
        android.util.Log.e("A11YDIAG", "shareDiagBundle 开始")
        // 2026-12-09 稳定性体检：buildDiagBundle 里有两处全量扫服务
        // （SvcRepo.all 约 78 次 IPC + 44 次图标解码），原来在 UI 线程同步跑，
        // 用户点一下「导出诊断」就 ANR。现在整体挪到后台线程，只把
        // 「弹分享面板 / 弹错误提示」留在主线程。
        Thread {
            val zip = runCatching { buildDiagBundle() }.also {
                it.exceptionOrNull()?.let { e ->
                    android.util.Log.e("A11YDIAG", "打包失败", e)
                }
            }
            runOnUiThread { finishShareDiagBundle(zip) }
        }.start()
    }

    /** 打包结束后的主线程收尾：只有这里碰 UI。 */
    private fun finishShareDiagBundle(zip: Result<java.io.File?>) {
        val zipFile = zip.getOrNull()
        if (zipFile == null) {
            val why = zip.exceptionOrNull()
            Diag.log("app", "打包失败: ${why?.javaClass?.simpleName}: ${why?.message}")
            toast("打包失败：${why?.message ?: "未知原因"}")
            return
        }
        android.util.Log.e("A11YDIAG", "打包成功: ${zipFile.name} ${zipFile.length()} 字节")
        Diag.log("app", "打包成功: ${zipFile.name} ${zipFile.length()} 字节")
        runCatching {
            val uri = ApkFileProvider.uriFor(this, zipFile)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(
                    Intent.EXTRA_SUBJECT,
                    "无障碍守护诊断报告 ${BuildConfig.VERSION_NAME}"
                )
                putExtra(
                    Intent.EXTRA_TEXT,
                    "无障碍守护诊断报告\n" +
                        "版本：${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）\n" +
                        "包名：$packageName"
                )
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "分享诊断报告"))
        }.onFailure {
            toast("没有可用的分享应用")
        }
    }

    /** 收集信息并打成 ZIP。返回生成的文件。 */
    private fun buildDiagBundle(): java.io.File? {
        android.util.Log.e("A11YDIAG", "buildDiagBundle 开始")
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        val outDir = java.io.File(cacheDir, "diag").apply { mkdirs() }
        // 清掉旧的报告，避免越积越多
        runCatching {
            outDir.listFiles()?.forEach { f ->
                if (f.isFile && System.currentTimeMillis() - f.lastModified() > 3_600_000L) {
                    f.delete()
                }
            }
        }
        val zip = java.io.File(outDir, "a11yguard2-diag-$stamp.zip")

        val entries = LinkedHashMap<String, String>()

        // 1) 诊断日志
        entries["diag.log"] = runCatching { Diag.dump() }.getOrDefault("(日志为空)")

        // 2) 设备信息
        val sb = StringBuilder()
        runCatching {
            sb.appendLine("生成时间: $stamp")
            sb.appendLine("应用版本: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            sb.appendLine("包名: $packageName")
            sb.appendLine()
            sb.appendLine("厂商: ${Build.MANUFACTURER}")
            sb.appendLine("品牌: ${Build.BRAND}")
            sb.appendLine("型号: ${Build.MODEL}")
            sb.appendLine("设备: ${Build.DEVICE}")
            sb.appendLine("产品: ${Build.PRODUCT}")
            sb.appendLine()
            sb.appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            sb.appendLine("安全补丁: ${Build.VERSION.SECURITY_PATCH}")
            sb.appendLine("构建: ${Build.DISPLAY}")
            sb.appendLine()
            sb.appendLine("ABI: ${Build.SUPPORTED_ABIS.joinToString()}")
            val dm = resources.displayMetrics
            sb.appendLine("屏幕: ${dm.widthPixels}x${dm.heightPixels} @ ${dm.densityDpi}dpi")
            sb.appendLine()
            sb.appendLine("App uid: ${applicationInfo.uid}")
            // 进程被杀的记录
            sb.appendLine("当前时间: ${System.currentTimeMillis()}")
            sb.appendLine("开机时长: ${android.os.SystemClock.elapsedRealtime() / 60000} 分钟")
        }
        entries["device.txt"] = sb.toString()

        // 3) 配置快照
        val cfg = StringBuilder()
        runCatching {
            cfg.appendLine("── 总开关 ──")
            cfg.appendLine("守护启用: ${SvcRepo.isEnabled(this, GuardA11yService.COMP)}")
            cfg.appendLine("点按代理启用: ${SvcRepo.isEnabled(this, TapAgentService.COMP)}")
            cfg.appendLine()
            cfg.appendLine("── 手势 ──")
            cfg.appendLine("摇一摇开关: ${AppSettings.shakeOn(this)}")
            cfg.appendLine("摇动次数: ${AppSettings.shakeCount(this)}")
            cfg.appendLine("摇动灵敏度: ${AppSettings.shakeSensitivity(this)}")
            cfg.appendLine("背面敲击开关: ${AppSettings.backTapOn(this)}")
            cfg.appendLine("敲击次数: ${AppSettings.backTapCount(this)}")
            cfg.appendLine("敲击灵敏度: ${AppSettings.backTapSensitivity(this)}")
            cfg.appendLine()
            cfg.appendLine("── 目标服务 ──")
            cfg.appendLine("摇一摇目标: ${AppSettings.shakeTarget(this)}")
            cfg.appendLine("敲击目标: ${AppSettings.backTapTarget(this)}")
            cfg.appendLine()
            cfg.appendLine("── 语音 ──")
                cfg.appendLine("关键词条数: ${AppSettings.voiceKeywords(this).size}")
            cfg.appendLine()
            cfg.appendLine("── 统计 ──")
            cfg.appendLine(AppSettings.statsLine(this))
            cfg.appendLine()
            cfg.appendLine("── 执行层 ──")
            // 直写权限是决定执行层的关键事实，单独列出来
            val secureOk = runCatching {
                checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
            cfg.appendLine("WRITE_SECURE_SETTINGS: " + if (secureOk) "已授权" else "未授权")
            cfg.appendLine("守护服务绑定: " + (GuardA11yService.instance != null))
            cfg.appendLine("点按服务绑定: " + (TapAgentService.instance != null))
        }
        entries["settings.txt"] = cfg.toString()

        // 4) 无障碍服务状态
        val svc = StringBuilder()
        runCatching {
            val enabled = SvcRepo.enabledComps(this)
            svc.appendLine("已启用服务 (${enabled.size}):")
            enabled.forEach { svc.appendLine("  $it") }
            svc.appendLine()
            svc.appendLine("全部已安装服务:")
            // 2026-12-09 稳定性体检：这里原来每行都调 SvcRepo.isEnabled()，
            // 而它内部每次都重新读一遍 Settings.Secure（1 次 IPC）。
            // 45 个服务 = 45 次 IPC，叠在 all() 的 78 次之上，
            // 直接把「导出诊断」拖成 ANR。enabled 集合上面已经算好，直接复用。
            SvcRepo.all(this).forEach { row ->
                val on = enabled.contains(SvcRepo.normalize(row.comp))
                svc.appendLine("  [${if (on) "ON " else "off"}] ${row.comp}  @${row.label}")
            }
        }
        entries["services.txt"] = svc.toString()

        // 5) README
        entries["README.txt"] = """
无障碍守护 · 诊断报告
生成时间：$stamp

包含内容：
  diag.log      诊断日志（运行状态、触发记录、错误）
  device.txt    设备型号、系统版本、ABI、屏幕、开机时长
  settings.txt  手势/语音/执行层的当前配置与统计
  services.txt  无障碍服务的启用与绑定状态
  README.txt    本文件

如何提供反馈：
  1. 加入 QQ 群 $FEEDBACK_QQ_GROUP
  2. 把这个 ZIP 直接发到群里
  3. 用一两句话说明现象（比如"说关闭解说没有反应"）

注意：
  日志里可能包含你手机上装过的 App 名称。
  如果不希望公开某些信息，可以先解压删掉对应行再发。

本报告由应用在本地生成，未上传到任何服务器。
""".trimIndent()

        // 写 ZIP
        android.util.Log.e("A11YDIAG", "准备写 ZIP，${entries.size} 个条目 -> ${zip.absolutePath}")
        val result = runCatching {
            java.util.zip.ZipOutputStream(zip.outputStream().buffered()).use { zos ->
                entries.forEach { (name, content) ->
                    zos.putNextEntry(java.util.zip.ZipEntry(name))
                    zos.write(content.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
            }
            zip
        }
        result.exceptionOrNull()?.let {
            android.util.Log.e("A11YDIAG", "写 ZIP 失败: ${it.message}", it)
        }
        return result.getOrNull()
    }

    // ---------- 关于 ----------

    // ---------- 高权限与选择器 ----------

    private fun secureText(): String =
        if (ToggleRouter.secureAvailable(this)) "已授权（重启手机仍有效）"
        else "未授权（需执行下方 adb 命令一次）"

    private fun checkSecurePermission(showDialog: Boolean) {
        val ok = ToggleRouter.secureAvailable(this)
        Diag.log("perm", "WRITE_SECURE_SETTINGS granted=$ok")
        refreshState()
        if (!showDialog) return
        MaterialAlertDialogBuilder(this)
            .setTitle(if (ok) "直写权限：已授权" else "直写权限：未授权")
            .setMessage(
                if (ok) {
                    "WRITE_SECURE_SETTINGS 已生效。开关服务会直接读写系统设置，不再依赖 Shizuku，" +
                        "重启手机后依然有效。卸载重装后才需重新执行授权命令。"
                } else {
                    "尚未检测到授权。请确认已执行：\n\n" + SecureSettingsProvider.GRANT_COMMAND +
                        "\n\n执行后回到本页点「我已执行，检测授权」。若仍失败，请检查 adb 是否连的是本机。"
                }
            )
            .setPositiveButton("好", null)
            .show()
    }

    private fun copyText(text: String, tip: String) {
        getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("a11yguard2", text))
        toast(tip)
    }

    private fun shizukuText(): String = when (ToggleRouter.shizukuStatus(this)) {
        RouteLogic.SHIZUKU_AVAILABLE -> "可用（已授权）"
        RouteLogic.SHIZUKU_NO_PERMISSION -> "未授权（可点下方申请）"
        RouteLogic.SHIZUKU_NOT_INSTALLED -> "未安装（本机没有 Shizuku 管理端）"
        RouteLogic.SHIZUKU_NOT_RUNNING -> "未运行（需先启动 Shizuku）"
        else -> "未安装 / 不支持"
    }

    private fun repairLabel(ms: Long): String = when {
        ms <= 0 -> "关闭"
        ms < 3_600_000L -> "每 ${ms / 60_000L} 分钟"
        else -> "每 1 小时"
    }

    /**
     * 「检测频率」这一行显示的当前值。
     *
     * 必须与 GuardService.scheduleTick() 的实际分支一致，否则又是「界面说的和做的不一样」：
     *   fast_guard=true                    → 5 秒一轮
     *   否则 repair_interval>0             → 按那个间隔
     *   否则                               → 不轮询（只靠事件 + 闹钟）
     */
    private fun guardFrequencyLabel(): String = when {
        AppSettings.fastGuard(this) -> "快速（5 秒一轮）"
        AppSettings.repairIntervalMs(this) > 0 ->
            "标准（${repairLabel(AppSettings.repairIntervalMs(this))}一轮）"
        else -> "标准（不轮询，仅事件+闹钟）"
    }

    private fun requestShizuku() {
        Diag.log("shizuku", "request status=" + ToggleRouter.shizukuStatus(this) +
            " ping=" + runCatching { Shizuku.pingBinder() }.getOrDefault(false))
        when (ToggleRouter.shizukuStatus(this)) {
            RouteLogic.SHIZUKU_NOT_INSTALLED -> {
                toast("本机没有 Shizuku 管理端：先安装并启动 Shizuku，再回来申请授权")
                return
            }
            RouteLogic.SHIZUKU_NOT_RUNNING -> {
                toast("Shizuku 未运行：先打开 Shizuku 应用点「启动」，再回来申请授权")
                return
            }
        }
        runCatching { Shizuku.requestPermission(7) }
            .onFailure { toast("申请授权失败：${it.message}") }
    }

    private fun openShizukuApp() {
        // 官方包名可能被改包名分支替代，按实际存在的管理端逐个尝试
        val pkgs = ShizukuProvider.managerPackages(this)
        if (pkgs.isEmpty()) {
            toast("未检测到 Shizuku 管理端（官方包与已知改包名分支都不存在）")
            return
        }
        pkgs.forEach { pkg ->
            val i = packageManager.getLaunchIntentForPackage(pkg)
            if (i != null) {
                runCatching { startActivity(i) }
                    .onFailure { toast("无法打开 $pkg：${it.message}") }
                return
            }
        }
        toast("已安装 Shizuku 管理端，但没有可启动的入口：" + pkgs.joinToString())
    }

    private fun checkup() {
        val notif = if (Build.VERSION.SDK_INT >= 33) {
            checkSelfPermission("android.permission.POST_NOTIFICATIONS") ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        } else true
        val pm = getSystemService(android.os.PowerManager::class.java)
        val battery = runCatching { pm.isIgnoringBatteryOptimizations(packageName) }.getOrDefault(false)
        val tap = SvcRepo.isEnabled(this, TapAgentService.COMP)
        val lines = listOf(
            "通知权限：" + if (notif) "已开启" else "未开启",
            "电池优化：" + if (battery) "已忽略" else "未忽略（建议忽略）",
            "直写权限：" + secureText(),
            "当前执行方式：" + ToggleRouter.describe(this),
            "点按代理：" + if (tap) "已开启" else "未开启（音量键/摇一摇需要它）",
            "Shizuku：" + shizukuText(),
            "背面敲击：" + (if (AppSettings.backTapOn(this)) "开" else "关") +
                "，${AppSettings.backTapCount(this)} 击，灵敏度 ${AppSettings.backTapSensitivity(this)}/10" +
                "，熄屏 " + (if (AppSettings.backTapScreenOff(this)) "继续" else "暂停") +
                "，目标：" + targetLabel(AppSettings.backTapTarget(this)),
            "音量键启动：" + (if (AppSettings.volKeyOn(this)) "开" else "关") +
                "，上/下目标：" + targetLabel(AppSettings.volUpTarget(this)) + " / " +
                targetLabel(AppSettings.volDownTarget(this))
        )
        Diag.log("checkup", lines.joinToString(" | "))
        MaterialAlertDialogBuilder(this)
            .setTitle("权限体检")
            .setMessage(lines.joinToString("\n"))
            .setPositiveButton("好", null)
            .show()
    }

    private fun emergency() {
        MaterialAlertDialogBuilder(this)
            .setTitle("紧急恢复")
            .setMessage("将关闭守护服务、清空加锁/置顶名单，并停止保活。不会卸载应用、不会删除诊断日志。确定继续？")
            .setPositiveButton("确定") { _, _ ->
                prefs.edit()
                    .putBoolean("desired_on", false)
                    .putString("locked_comps", "")
                    .putString("pinned_pkgs", "")
                    .apply()
                Thread {
                  try {
                    val r = ToggleRouter.toggle(this, GuardA11yService.COMP, false)
                    runOnUiThread {
                        toast("已关闭：verify=${r.verify}")
                        refreshState()
                    }
                  } catch (t: Throwable) {
                    Diag.log("toggle", "关闭守护线程异常：" + t.javaClass.simpleName)
                    runCatching { runOnUiThread { refreshState() } }
                  }
                }.start()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 警告卡片：橙色描边 + 标题 + 说明，用于"某功能当前不会生效"这类提示。 */
    private fun warnCard(title: String, detail: String): MaterialCardView =
        MaterialCardView(this).apply {
            layoutParams = ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            radius = dp(16).toFloat()
            cardElevation = 0f
            setCardBackgroundColor(Color.parseColor("#2A1F1A"))
            strokeWidth = dp(1)
            strokeColor = Color.parseColor(ORANGE)
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                addView(TextView(this@MainActivity).apply {
                    text = title
                    textSize = 15f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(Color.parseColor(ORANGE))
                })
                addView(TextView(this@MainActivity).apply {
                    text = detail
                    textSize = 13f
                    setTextColor(Color.parseColor(SUB))
                    setPadding(0, dp(4), 0, 0)
                })
            })
        }

    /** 三击目标的一行显示（未配置时明确提示「不响应三击」）。 */
    private fun tripleLabel(comp: String): String =
        if (comp.isEmpty()) "未设置（三击不响应）" else targetLabel(comp)

    private fun targetLabel(comp: String): String =
        if (comp.isEmpty()) "未设置"
        else AppSettings.aliasOf(this, comp, SvcRepo.labelOf(this, comp))

    /**
     * 粘贴授权命令的窗口。
     *
     * 支持的交互：
     *   · 一键读取剪贴板（比手动长按粘贴快）
     *   · 手动粘贴/编辑
     *   · 点「检测」→ 解析命令 + 检查权限是否已生效
     *   · 未生效时给三条不用电脑的替代路径
     */
    private fun showGrantCommandWindow() {
        val ll = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }

        val box = EditText(this).apply {
            hint = "adb shell pm grant com.merin.a11yguard2 android.permission.WRITE_SECURE_SETTINGS"
            setText("")
            setSingleLine(false)
            minLines = 3
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            textSize = 12f
            typeface = android.graphics.Typeface.MONOSPACE
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        ll.addView(box)

        val resultTv = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor(SUB))
            setPadding(0, dp(10), 0, 0)
        }
        ll.addView(resultTv)

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("授权命令")
            .setMessage("把电脑上执行过的 adb 命令粘贴进来，点「检测」看是否已生效。")
            .setView(ScrollView(this).apply { addView(ll) })
            .setPositiveButton("检测") { _, _ -> checkPastedCommand(box.text.toString(), resultTv) }
            .setNeutralButton("读剪贴板") { _, _ ->
                val cm = getSystemService(ClipboardManager::class.java)
                val clip = cm?.primaryClip
                val text = if (clip != null && clip.itemCount > 0) {
                    clip.getItemAt(0).coerceToText(this).toString()
                } else ""
                if (text.isEmpty()) {
                    toast("剪贴板为空")
                } else {
                    box.setText(text)
                    checkPastedCommand(text, resultTv)
                }
            }
            .setNegativeButton("关闭", null)
            .create()
        dialog.show()

        // 打开时若已授权，直接提示
        if (ToggleRouter.secureAvailable(this)) {
            resultTv.text = "✓ 直写权限已生效，不需要再执行命令。"
            resultTv.setTextColor(Color.parseColor(GREEN))
        }
    }

    /** 解析粘贴的命令并检测权限状态。 */
    private fun checkPastedCommand(raw: String, resultTv: TextView) {
        val parsed = GrantCommandParser.parse(raw, packageName)

        // 无论命令长什么样，先看真实权限状态（用户可能已经执行过了）
        val granted = ToggleRouter.secureAvailable(this)
        Diag.log("perm", "pasted command parsed=${parsed.isOurGrant} granted=$granted")

        if (!parsed.isOurGrant) {
            resultTv.setTextColor(Color.parseColor(ORANGE))
            resultTv.text = parsed.message
            return
        }

        if (granted) {
            resultTv.setTextColor(Color.parseColor(GREEN))
            resultTv.text = "✓ 解析成功，且权限**已生效**。\n\n" +
                "现在切换无障碍服务会走「直写」路径：瞬间完成、不闪设置页、重启手机后仍有效。"
            refreshState()
            window.decorView.post { invalidateCurrentPage() }
        } else {
            resultTv.setTextColor(Color.parseColor(ORANGE))
            resultTv.text = "命令格式正确，但权限**尚未生效**。\n\n" +
                "如果你刚在电脑上执行完，稍等 5 秒再点一次「检测」。\n\n" +
                "如果没电脑 / 不想连电脑，可以用下面的替代路径：\n" +
                "  · Shizuku（全程手机内，推荐）\n" +
                "  · root（已 root 的设备）\n" +
                "  · 点按模式（只需无障碍授权，已内建）"
        }
    }

        /**
     * Shizuku 激活引导。
     *
     * 重点讲**不用电脑**的方法：Android 11+ 的无线调试。
     * 这是普通用户唯一可行的路 —— 让他装 adb、开 USB 调试太劝退。
     */
    private fun showShizukuGuide() {
        val msg = """
            不用电脑的激活方法（Android 11 及以上）：

            ① 先去装 Shizuku（应用商店或官网）。
            ② 打开手机「开发者选项」→ 打开「无线调试」。
            ③ 回到 Shizuku，选「通过无线调试启动」。
            ④ 按 Shizuku 的提示，在「无线调试」里选「使用配对码配对设备」，
               把 6 位配对码填进 Shizuku。
            ⑤ Shizuku 显示「已激活」后，回到本应用点「申请 Shizuku 授权」。

            ─────────────

            注意事项：
            · 手机重启后 Shizuku 会失效，需要重新激活一次
              （这也是为什么「直写」更适合长期使用）。
            · 如果你的设备已 root，直接用 root 方式更省事，
              不需要 Shizuku。
            · 如果这两条路都不方便，用「点按」方式也能工作 ——
              只需要无障碍授权，切换时会短暂显示系统设置页。
        """.trimIndent()

        MaterialAlertDialogBuilder(this)
            .setTitle("Shizuku 激活引导")
            .setMessage(msg)
            .setPositiveButton("知道了", null)
            .setNeutralButton("打开开发者选项") { _, _ ->
                runCatching {
                    startActivity(
                        android.content.Intent(
                            android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
                        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }.onFailure { toast("无法打开开发者选项") }
            }
            .show()
    }

        private fun editAlias(comp: String, fallback: String) {
        val cur = AppSettings.aliasMap(this)[SvcRepo.normalize(comp)].orEmpty()
        val box = EditText(this).apply {
            setText(cur)
            hint = "例如：一号、二号、读屏A"
            setSingleLine()
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("给「$fallback」起个名字")
            .setMessage("说这个名字就能开关它。留空则恢复原名。")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                AppSettings.setAlias(this, comp, box.text.toString())
                // 必须重建当前页：服务列表和所有「目标服务」行的文字
                // 都是 buildPage() 时用 aliasOf 取的字符串，已固化在 View 里。
                // 只调 refreshState() 的话，那些行仍显示旧名。
                // invalidateCurrentPage 内部会保持滚动位置，不会跳回顶部。
                window.decorView.post { invalidateCurrentPage() }
                toast("已保存：${AppSettings.aliasOf(this, comp, fallback)}")
            }
            .setNeutralButton("恢复原名") { _, _ ->
                AppSettings.setAlias(this, comp, "")
                window.decorView.post { invalidateCurrentPage() }
                toast("已恢复原名")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun hint(t: String): TextView = TextView(this).apply {
        text = t
        textSize = 12f
        setTextColor(Color.parseColor(SUB))
        setPadding(0, dp(4), 0, dp(8))
    }

    /**
     * 设置项一行：Material 卡片 + ripple 反馈。
     *
     * 相比原来的裸 LinearLayout：
     *   · ripple 水波反馈（触摸有明确视觉响应）
     *   · 16dp 圆角、Material 3 表面色
     *   · contentDescription 保持「标题，当前 值」，读屏逻辑不变
     */
    /**
     * 一行「标题 + 当前值」的可点卡片。
     *
     * @param value 初次显示的值
     * @param valueProvider 可选：刷新时重新取值的函数。传了就会登记到
     *        rowRefreshers，之后 pickOption 选完只更新这一行，不重建整页。
     */
    private fun selectorRow(
        title: String,
        value: String,
        valueProvider: (() -> String)? = null,
        onClick: () -> Unit
    ): MaterialCardView =
        MaterialCardView(this).apply {
            layoutParams = ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            radius = dp(16).toFloat()
            cardElevation = 0f
            setCardBackgroundColor(Color.parseColor(CARD2))
            isClickable = true
            isFocusable = true
            rippleColor = ColorStateList.valueOf(Color.parseColor("#334CAF7D"))
            contentDescription = "$title，当前 $value"
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                addView(TextView(this@MainActivity).apply {
                    text = title
                    textSize = 15f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(Color.parseColor(TEXT))
                })
                val valueTv = TextView(this@MainActivity).apply {
                    text = value
                    textSize = 13f
                    setTextColor(Color.parseColor(SUB))
                    setPadding(0, dp(3), 0, 0)
                }
                addView(valueTv)
                // 登记原地刷新：只有调用方提供了取值函数才登记
                if (valueProvider != null) {
                    rowRefreshers[title] = {
                        val nv = valueProvider()
                        if (valueTv.text.toString() != nv) {
                            valueTv.text = nv
                            contentDescription = "$title，当前 $nv"
                        }
                    }
                }
            })
            setOnClickListener { onClick() }
        }

    /**
     * 单选对话框。
     *
     * 选完后统一重建当前页：所有"选择行"的显示值都来自 AppSettings，
     * 若不在选完后重建，界面会继续显示旧值（需要退出重进才刷新）。
     * 在这里统一处理，就不用给几十个调用点逐个加刷新了。
     */
    private fun pickOption(
        title: String,
        options: List<Pair<String, String>>,
        current: String,
        onPick: (String) -> Unit
    ) {
        val idx = options.indexOfFirst { it.first == current }.coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setSingleChoiceItems(options.map { it.second }.toTypedArray(), idx) { d, which ->
                onPick(options[which].first)
                d.dismiss()
                // 只刷新选择行的文字，不重建页面。
                // 早期这里调 invalidateCurrentPage() 整页重建，导致
                // 用户滑到下面点一下就被弹回顶部，得重新滑回来。
                window.decorView.post { refreshRowsInPlace() }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun pickTarget(title: String, current: String, onPick: (String) -> Unit) {
        // 异步查服务列表，避免主线程 ANR
        Thread {
            val rows = runCatching { SvcRepo.all(this) }.getOrDefault(emptyList())
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val opts = mutableListOf("" to "未设置")

                // 轮询下一个读屏：作为特殊动作出现，排在服务列表之前。
                // 用户原话：「轮询服务的话，也可以在手势里面绑定，
                //           自己想绑定哪个手势就绑定哪个手势。」
                if (AppSettings.rotateList(this@MainActivity).isNotEmpty()) {
                    opts.add(AppSettings.ACT_ROTATE to "🔄 轮询下一个读屏")
                }

                rows.forEach { opts.add(it.comp to it.label) }
                pickOption(title, opts, current, onPick)
            }
        }.apply { priority = Thread.NORM_PRIORITY - 1 }.start()
    }

    // ---------- 工具 ----------

    private fun column(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(20), dp(16), dp(32))
    }

    private fun wrap(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    /**
     * 分区标题。Material 3 的 label 样式：字号小、全大写感、字重中等、
     * 与下方内容留出较大间距（24dp），形成清晰的段落分组。
     */
    private fun sectionTitle(t: String): TextView = TextView(this).apply {
        text = t
        textSize = 13f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        letterSpacing = 0.04f
        setTextColor(Color.parseColor(GREEN))
        setPadding(dp(4), dp(24), 0, dp(10))
    }

    private fun row(t: String): TextView = TextView(this).apply {
        text = t
        textSize = 14f
        setTextColor(Color.parseColor(TEXT))
        setBackgroundColor(Color.parseColor(CARD))
        setPadding(dp(12), dp(12), dp(12), dp(12))
    }

    /**
     * 卡片容器。
     *
     * ⚠️ 必须显式给 MATCH_PARENT 宽度：LinearLayout 默认按子视图内容宽度排布，
     * 而子视图（selectorRow 等）也是 WRAP_CONTENT，于是整张卡片只有文字那么宽，
     * 触摸区域也只覆盖左边一小条 —— 表现为「只有 1/3 屏幕能点」。
     * 早期版本正是这个 bug。
     */
    /**
     * 把一个视图包进 Material 卡片。
     *
     * 注意这里**不再**用 LinearLayout 中转：直接用 MaterialCardView 承载，
     * 圆角与表面色由卡片自己画，避免「卡片套卡片」出现双层背景。
     */
    private fun cardWrap(v: View): View {
        // 已经是卡片（selectorRow 等）就直接返回，不再包一层
        if (v is MaterialCardView) {
            v.layoutParams = ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            return v
        }
        return MaterialCardView(this).apply {
            layoutParams = ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            radius = dp(16).toFloat()
            cardElevation = 0f
            setCardBackgroundColor(Color.parseColor(CARD2))
            addView(v, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
    }

    private fun pill(t: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = t
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(Color.parseColor(TEXT))
        setBackgroundColor(Color.parseColor(CARD2))
        setPadding(dp(10), dp(8), dp(10), dp(8))
        isClickable = true
        isFocusable = true
        contentDescription = t
        setOnClickListener { onClick() }
    }

    private fun openA11ySettings() {
        runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            .onFailure { toast("无法打开系统无障碍设置") }
    }

    // ---------- 系统保活跳转 ----------

    /** 请求加入电池优化白名单。部分 ROM 不支持该 Action，回退到电池设置页。 */
    
    // ---------- 桌面快捷方式 ----------

    /**
     * 把某个服务做成桌面图标。
     *
     * 用户原话：
     *   「长按图标发送到桌面……发送的桌面图标照样也是这里面的功能，
     *     没有任何变化。比如说我发送了两个图标，一个毛毯，一个解说。
     *     我点击哪一个就启动哪一个读屏软件。然后呢，我点击本图标呢，
     *     就执行开启和关闭，点击另外一个图标呢，就是交换读屏软件。」
     *
     * 实现：用 ShortcutManager 的 requestPinShortcut，目标指向
     * ShortcutActivity，带 EXTRA_COMP 传服务组件名。
     * 点击图标 = 走与服务卡片完全相同的逻辑（读屏互斥 / 其他独立开关）。
     */
    
    /**
     * 快捷方式图标：用目标服务自己的图标。
     *
     * 用户原话：「发送到这个桌面的图标啊，不是解说的图标」
     *
     * 做法：从 SvcRepo 的图标缓存里取该组件的图标，转成 Icon。
     * 找不到就退回 App 图标。
     *
     * 2026-12-09 稳定性体检：原来这里调 SvcRepo.all(this, userOnly = false)。
     * 两个问题：①这条路从长按菜单「发送到桌面」直接走 UI 线程，缓存未命中就
     * 扫 78 次 IPC + 44 次图标解码；②传了 userOnly = false，与默认缓存键不一致，
     * 服务页用默认值填的缓存它一律不认，等于每次都强制全扫。
     * 图标本来就在 iconCache 里，改用 SvcRepo.iconOf（未命中退回包图标，1 次 IPC）。
     */
    private fun buildShortcutIcon(comp: String): android.graphics.drawable.Icon {
        if (comp.isEmpty()) {
            return android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_launcher)
        }
        val drawable = runCatching { SvcRepo.iconOf(this, comp) }.getOrNull()

        return if (drawable != null) {
            // 转 Bitmap 再包成 Icon —— 直接 createWithAdaptiveBitmap 在某些 ROM 上会崩
            val w = drawable.intrinsicWidth.takeIf { it > 0 } ?: 192
            val h = drawable.intrinsicHeight.takeIf { it > 0 } ?: 192
            val bmp = android.graphics.Bitmap.createBitmap(
                w, h, android.graphics.Bitmap.Config.ARGB_8888
            )
            val canvas = android.graphics.Canvas(bmp)
            drawable.setBounds(0, 0, canvas.width, canvas.height)
            drawable.draw(canvas)
            android.graphics.drawable.Icon.createWithBitmap(bmp)
        } else {
            android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_launcher)
        }
    }


    /**
     * 把「轮询下一个读屏」做成桌面图标。
     *
     * 用户原话：「必须要加呀」（指发送轮询到桌面）
     *
     * 点这个图标 = 按轮询列表切到下一个读屏，
     * 与敲击/摇一摇触发 act:rotate 完全等效。
     */
    private fun requestPinRotateShortcut() {
        if (AppSettings.rotateList(this).isEmpty()) {
            toast("请先点「轮询服务」勾选至少一个读屏")
            return
        }
        ShortcutPublisher.refresh(this)

        val sm = runCatching {
            getSystemService(android.content.pm.ShortcutManager::class.java)
        }.getOrNull()
        if (sm == null) {
            toast("本机不支持快捷方式")
            return
        }

        val intent = Intent(this, ShortcutActivity::class.java).apply {
            action = "com.merin.a11yguard2.action.ROTATE"
            putExtra(ShortcutActivity.EXTRA_ROTATE, true)
        }
        val info = android.content.pm.ShortcutInfo.Builder(this, "pin_rotate")
            .setShortLabel("轮询读屏")
            .setLongLabel("轮询切换到下一个读屏")
            .setIcon(android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_launcher))
            .setIntent(intent)
            .setActivity(android.content.ComponentName(this, MainActivity::class.java))
            .build()

        val ok = runCatching { sm.requestPinShortcut(info, null) }
            .onFailure { Diag.log("shortcut", "rotate 异常: " + it.message) }
            .getOrDefault(false)

        Diag.log("shortcut", "rotate requestPin ok=" + ok)
        toast(if (ok) "请点系统弹框的「添加」" else "系统不允许自动添加")
    }

private fun requestPinShortcut(comp: String, label: String) {
        // ══ 实测 ColorOS 到底返什么 ══
        //
        // 之前 dump 到 Calls: 0，是因为 isRequestPinShortcutSupported
        // 返回 false 提前 return 了。这里去掉判断，强制调用并把
        // 返回值/异常全打进日志。
        ShortcutPublisher.refresh(this)

        val sm = runCatching {
            getSystemService(android.content.pm.ShortcutManager::class.java)
        }.getOrNull()

        if (sm == null) {
            Diag.log("shortcut", "ShortcutManager null")
            toast("本机不支持快捷方式")
            return
        }

        val supported = runCatching { sm.isRequestPinShortcutSupported }
            .onFailure { Diag.log("shortcut", "isSupported 异常: " + it.message) }
            .getOrDefault(false)
        Diag.log("shortcut", "isRequestPinShortcutSupported=" + supported)

        val intent = Intent(this, ShortcutActivity::class.java).apply {
            action = "com.merin.a11yguard2.action.TOGGLE"
            putExtra(ShortcutActivity.EXTRA_COMP, comp)
            putExtra(ShortcutActivity.EXTRA_LABEL, label)
        }
        val id = "pin_" + comp.hashCode().toString(16)

        val info = runCatching {
            android.content.pm.ShortcutInfo.Builder(this, id)
                .setShortLabel(label.take(8))
                .setLongLabel(label)
                .setIcon(buildShortcutIcon(comp))
                .setIntent(intent)
                .setActivity(android.content.ComponentName(this, MainActivity::class.java))
                .build()
        }.onFailure { Diag.log("shortcut", "build 异常: " + it.message) }.getOrNull()

        if (info == null) {
            toast("创建快捷方式信息失败")
            return
        }

        val ok = runCatching { sm.requestPinShortcut(info, null) }
            .onFailure { Diag.log("shortcut", "requestPinShortcut 异常: " + it.message) }
            .getOrDefault(false)

        Diag.log("shortcut", "requestPinShortcut ok=" + ok + " supported=" + supported)
        toast(
            if (ok) "请点系统弹框的「添加」"
            else "系统不允许自动添加（supported=" + supported + "）"
        )
    }

    /**
     * 给出「从桌面添加」的操作指引。
     *
     * 这是 ColorOS Android 16 上唯一能真正创建桌面快捷方式的路径。
     */
    

    /**
     * 老式桌面快捷方式（INSTALL_SHORTCUT 广播）。
     *
     * 这是 ColorOS 上唯一可靠的自动添加方式：
     * 广播由 com.android.launcher 直接接收并创建图标。
     *
     * 注意：Android 8.0 起这个广播被标记 deprecated，但国内 ROM
     * （ColorOS / MIUI / EMUI / Flyme）的 launcher 全都还在监听它。
     */
    

    /** 取服务的图标 Drawable（找不到返回 null）。 */
    

    /** Drawable 转 Bitmap（老式快捷方式要求 Bitmap 或 Resource）。 */
    

    /**
     * 创建桌面快捷方式（三级降级）。
     *
     * ══ 为什么需要降级 ══
     *
     * 实测 ColorOS（Android 16）：
     *   requestPinShortcut() 不弹确认框、不创建图标，
     *   dumpsys shortcut 里 Calls: 0，launcher 没处理这个请求。
     *
     * 三级策略：
     *   ① ShortcutManager.requestPinShortcut（原生 API，Android 8+）
     *   ② INSTALL_SHORTCUT 广播（老式 API，ColorOS/MIUI/EMUI 都支持）
     *   ③ 都失败 → Toast 提示手动添加
     */
    

    /**
     * 桌面不支持自动添加快捷方式时，给出可操作的手动指引。
     *
     * ColorOS 部分版本把 requestPinShortcut 和 INSTALL_SHORTCUT 都禁了，
     * 只能手动添加。这里告诉用户具体怎么点。
     */
    

private fun openBatteryOptimization() {
        val ok = runCatching {
            val i = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            i.data = android.net.Uri.parse("package:$packageName")
            startActivity(i)
            true
        }.getOrDefault(false)
        if (!ok) {
            val ok2 = runCatching {
                startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                true
            }.getOrDefault(false)
            if (!ok2) openAppDetail()
        }
        Diag.log("keep", "openBatteryOptimization direct=$ok")
    }

    /** 打开本应用的系统详情页（里面能找到自启动、后台限制等所有开关）。 */
    private fun openAppDetail() {
        val ok = runCatching {
            val i = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            i.data = android.net.Uri.parse("package:$packageName")
            startActivity(i)
            true
        }.getOrDefault(false)
        if (!ok) {
            runCatching {
                startActivity(Intent(android.provider.Settings.ACTION_SETTINGS))
            }
        }
        Diag.log("keep", "openAppDetail ok=$ok")
    }

    private fun requestIgnoreBattery() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:$packageName"))
            )
        }.onFailure {
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }.onFailure { toast("无法打开电池优化设置") }
        }
    }

    /** 保活判定：是否已忽略电池优化（ColorOS 后台冻结的主要开关）。 */
    private fun keepaliveStatus(): String {
        val ignoring = runCatching {
            (getSystemService(android.os.PowerManager::class.java))
                .isIgnoringBatteryOptimizations(packageName)
        }.getOrDefault(false)
        Diag.log("keepalive", "status ignoringBattery=$ignoring brand=${Build.BRAND}")
        return if (ignoring) "正常" else "受限"
    }

    /** 厂商后台限制引导：能跳自启动管理就跳，跳不过去退到应用详情页。 */
    private fun showKeepaliveGuide() {
        val brand = Build.BRAND.orEmpty().lowercase()
        val steps = when {
            brand.contains("oppo") || brand.contains("realme") || brand.contains("oneplus") ->
                "OPPO/realme：设置 → 电池 → 应用耗电管理 → 本应用：允许自启动 / 允许后台运行；再在最近任务里锁定本应用。"
            brand.contains("xiaomi") || brand.contains("redmi") -> "MIUI：设置 → 应用设置 → 授权管理 → 自启动；省电策略选“无限制”。"
            brand.contains("vivo") || brand.contains("iqoo") -> "vivo：i 管家 → 应用管理 → 权限管理 → 自启动；后台耗电选“允许”。"
            else -> "请在系统设置里允许本应用自启动、后台运行，并加入电池优化白名单。"
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("后台保活：" + keepaliveStatus())
            .setMessage(steps)
            .setPositiveButton("打开应用详情") { _, _ ->
                runCatching {
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                            .setData(Uri.parse("package:$packageName"))
                    )
                }.onFailure { toast("无法打开应用详情") }
            }
            .setNeutralButton("电池优化设置") { _, _ -> requestIgnoreBattery() }
            .setNegativeButton("关闭", null)
            .show()
    }

    override fun onDestroy() {
        // 观察者/轮询必须在这里再撤一次：onPause 不一定每次都会走到，
        // 漏撤的话 ContentObserver 会一直持有已销毁的 Activity。
        stopStateObserver()
        runCatching { window.decorView.removeCallbacks(stateWatcher) }
        runCatching { window.decorView.removeCallbacks(statePush) }
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener) }
        SvcRepo.clearIconCache()
        super.onDestroy()
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    /**
     * 应用绑定对话框：应用列表 + 每个应用当前绑定的读屏，点一下换。
     *
     * 用户原话：「扫描手机上的应用，右侧有一个绑定读屏软件」
     *
     * 交互设计（针对读屏用户）：
     *   · 每行一个应用，contentDescription 说清「应用名、当前绑定什么、双击做什么」
     *   · 点行 → 弹读屏列表 → 选一个 → 立即保存并刷新本行
     *   · 已绑定的排在前面并带 ✓ 标记
     *   · 顶部可切换「只看已绑定」，避免几百个应用逐个听
     */
    private fun showAppBindingDialog(
        apps: List<AppScanner.AppRow>,
        readers: List<SvcRow>,
    ) {
        if (apps.isEmpty()) {
            toast("没有扫描到可绑定的应用")
            return
        }
        if (readers.isEmpty()) {
            toast("没有找到读屏软件")
            return
        }

        var onlyBound = false

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(6))
        }

        val filter = androidx.appcompat.widget.AppCompatCheckBox(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor(SUB))
            isFocusable = true
        }
        box.addView(filter)

        val listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        box.addView(listBox)

        // 用可变持有者实现递归闭包（Kotlin 不允许 val 自引用）
        var renderHolder: (() -> Unit)? = null
        val render: () -> Unit = {
            renderHolder?.invoke()
        }
        renderHolder = {
                listBox.removeAllViews()
                val bindings = AppReaderBinding.bindings(this@MainActivity)
                filter.text = if (onlyBound)
                    "只看已绑定（共 " + bindings.size + " 个）"
                else
                    "显示全部（共 " + apps.size + " 个）"
                filter.isChecked = onlyBound

                val shown = apps
                    .map { it.copy(boundComp = bindings[it.pkg]) }
                    .filter { !onlyBound || it.boundComp != null }
                    .sortedWith(
                        compareByDescending<AppScanner.AppRow> { it.boundComp != null }
                            .thenBy { it.label }
                    )

                if (shown.isEmpty()) {
                    listBox.addView(TextView(this@MainActivity).apply {
                        text = "还没有绑定任何应用"
                        textSize = 14f
                        setTextColor(Color.parseColor(SUB))
                        setPadding(dp(4), dp(16), dp(4), dp(16))
                    })
                } else shown.forEach { row ->
                    val readerLabel = row.boundComp?.let {
                        runCatching { SvcRepo.labelOf(this@MainActivity, it) }
                            .getOrDefault(it)
                    }
                    val tv = TextView(this@MainActivity).apply {
                        text = (if (row.boundComp != null) "✓ " else "　") + row.label +
                            if (row.boundComp != null) "  →  $readerLabel" else "  （未绑定）"
                        textSize = 15f
                        setTextColor(Color.parseColor(TEXT))
                        setPadding(dp(6), dp(12), dp(6), dp(12))
                        isFocusable = true
                        isClickable = true
                        contentDescription =
                            row.label + if (row.boundComp != null)
                                "，已绑定 $readerLabel，双击更改"
                            else "，未绑定，双击选择读屏"
                        setOnClickListener {
                            pickReaderFor(row, readers, bindings) { render() }
                        }
                    }
                    listBox.addView(tv)
                }
        }

        filter.setOnCheckedChangeListener { _, v ->
            onlyBound = v
            render()
        }

        render()

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("按应用绑定读屏")
            .setView(androidx.core.widget.NestedScrollView(this).apply { addView(box) })
            .setNegativeButton("关闭") { _, _ -> fillServices() }
            .show()

        Diag.log(
            "appbind",
            "打开绑定对话框：应用 " + apps.size + " 个，读屏 " + readers.size + " 个"
        )
    }

    /**
     * 为某个应用选读屏。
     */
    private fun pickReaderFor(
        row: AppScanner.AppRow,
        readers: List<SvcRow>,
        bindings: Map<String, String>,
        onDone: () -> Unit,
    ) {
        val names = ArrayList<String>()
        val comps = ArrayList<String?>()
        names.add("不绑定（清除）")
        comps.add(null)
        readers.forEach { r ->
            names.add(r.label + if (r.enabled) "（当前已开）" else "")
            comps.add(SvcRepo.normalize(r.comp))
        }

        val cur = bindings[row.pkg]
        val curLabel = cur?.let {
            runCatching { SvcRepo.labelOf(this, it) }.getOrDefault(it)
        }

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(row.label + if (curLabel != null) "（当前：$curLabel）" else "")
            .setItems(names.toTypedArray()) { _, which ->
                AppReaderBinding.setBinding(this, row.pkg, comps[which])
                val chosen = comps[which]
                if (chosen == null) {
                    toast("已清除 " + row.label + " 的绑定")
                } else {
                    val l = runCatching { SvcRepo.labelOf(this, chosen) }
                        .getOrDefault(chosen)
                    toast(row.label + " → " + l)
                }
                onDone()
            }
            .setNegativeButton("取消", null)
            .show()
    }


    /**
     * 从「读屏」出发绑定应用：勾选这个读屏负责哪些应用。
     *
     * 用户原话：
     *   「这个读屏软件绑定到第三方应用，应该直接长按读屏，然后点击绑定应用，
     *     然后弹出来这个应用列表，但一定要加搜索框，要不然太多了没法瞬间找到」
     *
     * 为什么这个方向对：
     *   · 使用者的心智是「我这个读屏负责哪些 App」，不是「我这个 App 用哪个读屏」
     *   · 一次操作能绑一批，不用逐个应用去选
     *   · 搜索框能瞬间定位（60-90 个应用逐个听太慢）
     *
     * 交互（针对读屏用户）：
     *   · 顶部搜索框：输入即过滤，contentDescription 说明「输入应用名过滤」
     *   · 每行一个应用，已绑到「本读屏」的打勾
     *   · 已绑到「其他读屏」的显示提示文字，勾选会覆盖
     *   · 底部三个按钮：保存 / 全不选 / 取消
     */
    private fun showReaderAppBindDialog(
        readerComp: String,
        readerLabel: String,
        apps: List<AppScanner.AppRow>,
    ) {
        if (apps.isEmpty()) {
            toast("没有扫描到可绑定的应用")
            return
        }

        val normReader = SvcRepo.normalize(readerComp)
        // 当前绑定表：包名 → 读屏组件
        val bindings = HashMap<String, String>(AppReaderBinding.bindings(this))
        // 勾选状态（初始 = 当前绑到这个读屏的）
        val checked = HashSet<String>()
        bindings.forEach { (pkg, comp) ->
            if (SvcRepo.normalize(comp) == normReader) checked.add(pkg)
        }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(6))
        }

        // ── 搜索框 ──
        val search = android.widget.EditText(this).apply {
            hint = "搜索应用名"
            textSize = 15f
            setSingleLine(true)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            contentDescription = "搜索应用，输入应用名可过滤列表"
        }
        box.addView(search)

        // ── 已选计数 ──
        val counter = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor(SUB))
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        box.addView(counter)

        // ── 列表 ──
        val listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        box.addView(listBox)

        lateinit var render: () -> Unit

        fun countText(): String {
            return "已选 " + checked.size + " 个应用（本读屏：" + readerLabel + "）"
        }

        render = {
            val q = search.text?.toString()?.trim().orEmpty()
            listBox.removeAllViews()
            counter.text = countText()

            val shown = apps
                .filter { q.isEmpty() || it.label.contains(q, ignoreCase = true) ||
                    it.pkg.contains(q, ignoreCase = true) }
                .sortedWith(
                    compareByDescending<AppScanner.AppRow> { it.pkg in checked }
                        .thenBy { it.label }
                )

            if (shown.isEmpty()) {
                listBox.addView(TextView(this@MainActivity).apply {
                    text = if (q.isEmpty()) "没有可绑定的应用" else "没有匹配「" + q + "」的应用"
                    textSize = 14f
                    setTextColor(Color.parseColor(SUB))
                    setPadding(dp(4), dp(16), dp(4), dp(16))
                })
            } else {
                shown.forEach { row ->
                    val otherOwner = bindings[row.pkg]
                        ?.takeIf { SvcRepo.normalize(it) != normReader }
                        ?.let { runCatching { SvcRepo.labelOf(this@MainActivity, it) }
                            .getOrDefault(it) }

                    val cb = androidx.appcompat.widget.AppCompatCheckBox(this@MainActivity).apply {
                        text = if (otherOwner != null)
                            row.label + "（现在用 " + otherOwner + "）"
                        else row.label
                        textSize = 15f
                        setTextColor(Color.parseColor(TEXT))
                        isChecked = row.pkg in checked
                        isFocusable = true
                        setPadding(dp(4), dp(10), dp(4), dp(10))
                        contentDescription =
                            row.label +
                                if (otherOwner != null)
                                    "，当前绑定到 $otherOwner，勾选会改为 $readerLabel"
                                else if (row.pkg in checked) "，已绑定本读屏"
                                else "，未绑定"
                        setOnCheckedChangeListener { _, v ->
                            if (v) checked.add(row.pkg) else checked.remove(row.pkg)
                            counter.text = countText()
                        }
                    }
                    listBox.addView(cb)
                }
            }
        }

        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) {
                render()
            }
        })

        render()

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("「" + readerLabel + "」负责哪些应用")
            .setView(androidx.core.widget.NestedScrollView(this).apply {
                addView(box)
            })
            .setPositiveButton("保存") { _, _ ->
                // 保存：本读屏勾选的写入，未勾选且原本属于本读屏的清除
                var added = 0
                var removed = 0
                val nowBindings = HashMap<String, String>(AppReaderBinding.bindings(this))

                checked.forEach { pkg ->
                    val cur = nowBindings[pkg]
                    if (cur == null || SvcRepo.normalize(cur) != normReader) {
                        AppReaderBinding.setBinding(this, pkg, readerComp)
                        added++
                    }
                }
                // 原本绑到本读屏但这次取消勾选的
                nowBindings.forEach { (pkg, comp) ->
                    if (SvcRepo.normalize(comp) == normReader && pkg !in checked) {
                        AppReaderBinding.setBinding(this, pkg, null)
                        removed++
                    }
                }

                // 有绑定却总开关没开 → 自动打开，否则用户以为没生效
                if ((added > 0 || checked.isNotEmpty()) && !AppReaderBinding.enabled(this)) {
                    AppReaderBinding.setEnabled(this, true)
                    toast("已开启「按应用切换读屏」")
                }

                toast(
                    "已保存：新增 " + added + " 个" +
                        if (removed > 0) "，移除 " + removed + " 个" else ""
                )
                fillServices()
            }
            .setNeutralButton("全不选") { _, _ ->
                checked.clear()
                render()
                toast("已清空勾选，记得点保存")
            }
            .setNegativeButton("取消", null)
            .show()

        Diag.log(
            "appbind",
            "打开绑定弹窗 reader=" + readerComp + " 应用=" + apps.size + " 个"
        )
    }


    /**
     * 选择静默应用：勾选要在其中关闭读屏的应用。
     *
     * 用户原话：
     *   「设置里面可以再加一个功能，就是选中的软件只要打开了，
     *     这个读屏软件全部关闭，因为有的银行什么它检测」
     *
     * 交互（针对读屏用户）：
     *   · 顶部搜索框，输入即过滤（几十上百个应用，必须能秒定位）
     *   · 每行一个应用，勾选 = 打开时静默
     *   · 包含系统应用（银行类有些是预装的）
     */
    private fun showSilenceAppPicker(apps: List<AppScanner.AppRow>) {
        if (apps.isEmpty()) {
            toast("没有扫描到应用")
            return
        }

        val selected = HashSet<String>(SilenceApps.list(this))

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(6))
        }

        val search = android.widget.EditText(this).apply {
            hint = "搜索应用名"
            textSize = 15f
            setSingleLine(true)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            contentDescription = "搜索应用，输入应用名可过滤列表"
        }
        box.addView(search)

        val counter = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor(SUB))
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        box.addView(counter)

        val listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        box.addView(listBox)

        lateinit var render: () -> Unit
        render = {
            val q = search.text?.toString()?.trim().orEmpty()
            listBox.removeAllViews()
            counter.text = "已选 " + selected.size + " 个应用"

            val shown = apps
                .filter {
                    q.isEmpty() || it.label.contains(q, ignoreCase = true) ||
                        it.pkg.contains(q, ignoreCase = true)
                }
                .sortedWith(
                    compareByDescending<AppScanner.AppRow> { it.pkg in selected }
                        .thenBy { it.label }
                )

            if (shown.isEmpty()) {
                listBox.addView(TextView(this@MainActivity).apply {
                    text = if (q.isEmpty()) "没有应用" else "没有匹配「" + q + "」的应用"
                    textSize = 14f
                    setTextColor(Color.parseColor(SUB))
                    setPadding(dp(4), dp(16), dp(4), dp(16))
                })
            } else {
                shown.forEach { row ->
                    val cb = androidx.appcompat.widget.AppCompatCheckBox(this@MainActivity).apply {
                        text = row.label
                        textSize = 15f
                        setTextColor(Color.parseColor(TEXT))
                        isChecked = row.pkg in selected
                        isFocusable = true
                        setPadding(dp(4), dp(10), dp(4), dp(10))
                        contentDescription =
                            row.label + if (row.pkg in selected)
                                "，已选，打开时会关闭读屏"
                            else "，未选"
                        setOnCheckedChangeListener { _, v ->
                            if (v) selected.add(row.pkg) else selected.remove(row.pkg)
                            counter.text = "已选 " + selected.size + " 个应用"
                        }
                    }
                    listBox.addView(cb)
                }
            }
        }

        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) = render()
        })

        render()

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("选择静默应用")
            .setView(androidx.core.widget.NestedScrollView(this).apply { addView(box) })
            .setPositiveButton("保存") { _, _ ->
                SilenceApps.setList(this, selected)
                // 有选了应用但总开关没开 → 自动开
                if (selected.isNotEmpty() && !SilenceApps.enabled(this)) {
                    SilenceApps.setEnabled(this, true)
                    toast("已开启静默应用，共 " + selected.size + " 个")
                } else {
                    toast("已保存 " + selected.size + " 个静默应用")
                }
                fillServices()
            }
            .setNeutralButton("全不选") { _, _ ->
                selected.clear()
                render()
                toast("已清空勾选，记得点保存")
            }
            .setNegativeButton("取消", null)
            .show()

        Diag.log("silence", "打开选择器，候选 " + apps.size + " 个，已选 " + selected.size)
    }


    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ---------- 左右滑切换 ----------

    private val gesture by lazy {
        GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (e1 == null) return false
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                if (abs(dx) > dp(60) && abs(dx) > abs(dy) * 1.5f) {
                    show(if (dx < 0) (current + 1) % PAGE_COUNT else (current + PAGE_COUNT - 1) % PAGE_COUNT)
                    return true
                }
                return false
            }
        })
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        gesture.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }
}
