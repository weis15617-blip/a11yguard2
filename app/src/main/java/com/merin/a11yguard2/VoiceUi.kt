package com.merin.a11yguard2

import android.content.Context
import android.graphics.Color
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Toast
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import java.io.File

/**
 * 语音相关界面。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么单独一个文件
 * ══════════════════════════════════════════════════════════════════
 *
 * 这些界面原来是塞在 MainActivity 里的（3200+ 行）。
 * 每次改都要在巨长的文件里做字符串替换，结果花括号嵌套被搞乱、
 * 编译报莫名其妙的 "Unresolved reference dp"，最后整文件报废。
 *
 * 现在独立成文件：
 *   · 界面逻辑与 Activity 生命周期分离
 *   · 改动范围可控，出错只影响本文件
 *   · 每个界面一个方法，写完立刻能编译验证
 *
 * ══════════════════════════════════════════════════════════════════
 * 界面清单
 * ══════════════════════════════════════════════════════════════════
 *
 *  showKeywords      语音关键词编辑（左折叠 + 右删除 + 复选框 + 加词）
 *  showAssistants    选择要监听的助手（勾选列表，显示应用名）
 *  showEditWakeWord  编辑唤醒词（点唤醒词行）
 *  showSearch        搜索本机应用，加入监听
 */
object VoiceUi {

    // ── 配色（与主界面一致）──
    private const val C_BG = "#0E1215"
    private const val C_CARD = "#161C21"
    private const val C_CARD2 = "#1C2329"
    private const val C_TEXT = "#E3E8EA"
    private const val C_SUB = "#9BAAAF"
    private const val C_GREEN = "#4CAF7D"
    private const val C_ORANGE = "#E8845C"

    private fun dp(c: Context, v: Int): Int =
        (v * c.resources.displayMetrics.density).toInt()

    // ══════════════════════════════════════════════════════════════
    // 语音关键词编辑
    // ══════════════════════════════════════════════════════════════

    /** 一条关键词。 */
    private data class Kw(val phrase: String, val comp: String, val start: Boolean)

    /**
     * 语音关键词编辑界面。
     *
     * 布局（按用户要求）：
     *
     *     ▸ 解说Max（2）                     ×
     *     ▾ 天坛读屏（3）                    ×
     *         ☑ 启动天坛  ▸启动
     *         ☑ 停止天坛  ▸停止
     *         ☐ 北京天坛  ▸启动
     *         + 加关键词
     */
    fun showKeywords(activity: android.app.Activity) {
        val c = activity

        // ══ 关键：SvcRepo.all() 必须异步 ══
        //
        // 它内部有 44 次 loadIcon()（读 PNG + 解码）+ 90 次 IPC，
        // 全程占主线程 → 打开对话框就 ANR（用户反馈"一改关键词就停止运行"）。
        //
        // 改成：先显示进度条，后台加载，完成后构建界面。
        val progress = android.app.ProgressDialog(c).apply {
            setMessage("正在读取无障碍服务…")
            setCancelable(false)
            show()
        }

        Thread {
            val svcRows = runCatching {
                // 预热图标缓存（这一步最慢，放后台）
                SvcRepo.all(c)
            }.getOrDefault(emptyList())

            c.runOnUiThread {
                runCatching { progress.dismiss() }
                buildKeywordsDialog(c, svcRows)
            }
        }.start()
    }

    /**
     * 构建关键词对话框（在服务列表已就绪后调用）。
     */
    private fun buildKeywordsDialog(
        c: android.content.Context,
        svcRows: List<SvcRow>
    ) {
        val svcByComp = svcRows.associateBy { SvcRepo.normalize(it.comp) }

        fun parseAction(action: String): Pair<String, Boolean>? = when {
            action == "master" -> "master" to false
            action == "ensure:master" -> "master" to true
            action.startsWith("ensure:") -> action.removePrefix("ensure:") to true
            action.startsWith("off:") -> action.removePrefix("off:") to false
            action.contains('/') -> action to false
            else -> null
        }

        // 读现有配置
        val items = ArrayList<Kw>()
        AppSettings.voiceKeywords(c).forEach { (phrase, action) ->
            parseAction(action)?.let { items.add(Kw(phrase, it.first, it.second)) }
        }
        // 没配置过 → 给已启用的服务生成默认两条
        if (items.isEmpty()) {
            svcRows.filter { it.enabled }.forEach { row ->
                val comp = SvcRepo.normalize(row.comp)
                val short = row.label.take(2)
                items.add(Kw("启动$short", comp, true))
                items.add(Kw("停止$short", comp, false))
            }
        }

        // 限制同时展开的组数：44 个服务全展开会创建 200+ 个 View，
        // 主线程卡顿。只允许同时展开 3 个。
        val expanded = object : LinkedHashSet<String>() {
            override fun add(element: String): Boolean {
                if (size >= 3) {
                    // 超限时移除最早的一个
                    val first = firstOrNull()
                    if (first != null) remove(first)
                }
                return super.add(element)
            }
        }
        val container = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(c, 12), dp(c, 6), dp(c, 12), dp(c, 6))
        }

        // 用户自定义的别名（在「选择要监听的语音助手」里改的）
        fun aliasesNow(): Map<String, String> =
            runCatching { AppSettings.assistantAliases(c) }.getOrDefault(emptyMap())

        fun displayName(comp: String): String = when {
            comp == "master" -> "守护服务"
            else -> {
                // ① 优先用用户改过的别名
                //    直接用 comp 的包名（comp 形如 "pkg/cls"），
                //    不依赖 svcByComp —— 缓存/时序问题会导致查不到
                val pkg = comp.substringBefore('/')
                val alias = runCatching { AppSettings.assistantAliases(c)[pkg] }.getOrNull()
                if (!alias.isNullOrBlank()) {
                    alias
                } else {
                    // ② 系统应用名
                    svcByComp[comp]?.label?.takeIf { it.isNotBlank() }
                        // ③ 服务类名
                        ?: comp.substringAfterLast('/')
                }
            }
        }

        // rebuild 需要能自引用，用 lateinit var
        lateinit var rebuild: () -> Unit

        rebuild = {
            container.removeAllViews()

            container.addView(TextView(c).apply {
                text = "点服务名展开收起。勾选要用的关键词，× 删除该服务的全部关键词。"
                textSize = 12f
                setTextColor(Color.parseColor(C_SUB))
                setPadding(0, dp(c, 4), 0, dp(c, 10))
            })

            // 按服务聚合
            val grouped = LinkedHashMap<String, MutableList<Kw>>()
            items.forEach { grouped.getOrPut(it.comp) { ArrayList() }.add(it) }

            // 显示范围：有词的 + 本机已启用的 + 守护
            val shown = LinkedHashSet<String>()
            shown.addAll(grouped.keys)
            svcRows.filter { it.enabled }.forEach { shown.add(SvcRepo.normalize(it.comp)) }
            shown.add("master")

            shown.forEach { comp ->
                val list = grouped[comp] ?: ArrayList()
                val isOpen = comp in expanded

                // ── 标题行 ──
                val head = LinearLayout(c).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }

                val title = TextView(c).apply {
                    text = "${if (isOpen) "▾" else "▸"} ${displayName(comp)}（${list.size}）"
                    textSize = 15f
                    setTextColor(Color.parseColor(C_TEXT))
                    setPadding(dp(c, 4), dp(c, 11), dp(c, 8), dp(c, 11))
                    isClickable = true
                    isFocusable = true
                    contentDescription =
                        "${displayName(comp)}，${list.size} 个关键词。点按${if (isOpen) "收起" else "展开"}"
                    setOnClickListener {
                        if (isOpen) expanded.remove(comp) else expanded.add(comp)
                        rebuild()
                    }
                    // 长按 → 改这个服务的显示名
                    setOnLongClickListener {
                        val pkg = svcByComp[comp]?.pkg ?: comp.substringBefore('/')
                        val curAlias = aliasesNow()[pkg].orEmpty()
                        val eb = EditText(c).apply {
                            setText(curAlias.ifEmpty { displayName(comp) })
                            hint = "想叫什么就写什么，比如「毛毯」"
                            textSize = 16f
                            setSingleLine(true)
                        }
                        AlertDialog.Builder(c)
                            .setTitle("改服务名")
                            .setMessage(
                                "只改这里显示的名字，不影响实际服务。\n" +
                                    "留空 = 恢复系统应用名。\n\n" +
                                    "只改显示名，不影响实际服务。"
                            )
                            .setView(eb)
                            .setPositiveButton("保存") { _, _ ->
                                val name = eb.text.toString().trim()
                                AppSettings.setAssistantAlias(c, pkg, name)
                                AssistantBridge.invalidatePkgCache()
                                // 立即更新标题：直接用输入的名字，不经过 displayName
                                // （displayName 可能因缓存读到旧值）
                                val shown = if (name.isBlank()) {
                                    svcByComp[comp]?.label?.takeIf { it.isNotBlank() }
                                        ?: comp.substringAfterLast('/')
                                } else {
                                    name
                                }
                                val arrow = if (isOpen) "\u25BE" else "\u25B8"
                                text = "$arrow $shown（${list.size}）"
                                contentDescription = "$shown，${list.size} 个关键词"
                                toast(c, "已改名为「$shown」")
                            }
                            .setNegativeButton("取消", null)
                            .show()
                        true
                    }
                }
                head.addView(title, LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ))

                // ── 改名按钮（✎）──
                // 长按有时不灵，给一个明确的按钮
                val renameBtn = TextView(c).apply {
                    text = "\u270E"
                    textSize = 17f
                    setTextColor(Color.parseColor(C_GREEN))
                    setPadding(dp(c, 12), dp(c, 8), dp(c, 12), dp(c, 8))
                    isClickable = true
                    isFocusable = true
                    contentDescription = "改${displayName(comp)}的名字"
                    setOnClickListener {
                        val pkg = comp.substringBefore('/')
                        val eb = EditText(c).apply {
                            setText(AppSettings.assistantAliases(c)[pkg] ?: displayName(comp))
                            hint = "想叫什么就写什么，比如「毛毯」"
                            textSize = 16f
                            setSingleLine(true)
                        }
                        AlertDialog.Builder(c)
                            .setTitle("改服务名")
                            .setMessage(
                                "只改这里显示的名字，不影响实际服务。\n" +
                                    "留空 = 恢复系统应用名。"
                            )
                            .setView(eb)
                            .setPositiveButton("保存") { _, _ ->
                                val name = eb.text.toString().trim()
                                AppSettings.setAssistantAlias(c, pkg, name)
                                AssistantBridge.invalidatePkgCache()
                                val shown = if (name.isBlank()) {
                                    svcByComp[comp]?.label?.takeIf { it.isNotBlank() }
                                        ?: comp.substringAfterLast('/')
                                } else name
                                val arrow = if (isOpen) "\u25BE" else "\u25B8"
                                title.text = "$arrow $shown（${list.size}）"
                                title.contentDescription = "$shown，${list.size} 个关键词"
                                toast(c, "已改名为「$shown」")
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                }
                head.addView(renameBtn, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ))

                val del = TextView(c).apply {
                    text = "×"
                    textSize = 19f
                    setTextColor(Color.parseColor(C_ORANGE))
                    setPadding(dp(c, 14), dp(c, 8), dp(c, 10), dp(c, 8))
                    isClickable = true
                    isFocusable = true
                    contentDescription = "删除${displayName(comp)}的全部关键词"
                    setOnClickListener {
                        if (list.isEmpty()) {
                            toast(c, "${displayName(comp)} 还没有关键词")
                        } else {
                            AlertDialog.Builder(c)
                                .setTitle("删除 ${displayName(comp)}？")
                                .setMessage("会删掉它的 ${list.size} 个关键词。")
                                .setPositiveButton("删除") { _, _ ->
                                    items.removeAll(list.toMutableList())
                                    rebuild()
                                }
                                .setNegativeButton("取消", null)
                                .show()
                        }
                    }
                }
                head.addView(del)
                container.addView(head)

                // 分隔线只在展开时加（折叠时省一个 View，18 组省 18 个）
                if (!isOpen) return@forEach

                container.addView(View(c).apply {
                    setBackgroundColor(Color.parseColor(C_CARD2))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 1)
                    )
                })

                // ── 展开：关键词行 ──
                list.forEach { kw ->
                    var phraseTv: TextView? = null

                    val row = LinearLayout(c).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(c, 22), dp(c, 2), 0, dp(c, 2))
                    }

                    val cb = CheckBox(c).apply {
                        isChecked = AppSettings.isPhraseEnabled(c, kw.phrase)
                        contentDescription = "启用关键词「${kw.phrase}」"
                        setOnCheckedChangeListener { _, checked ->
                            AppSettings.setPhraseEnabled(c, kw.phrase, checked)
                            AppSettings.invalidateKeywordCache()
                            phraseTv?.alpha = if (checked) 1f else 0.4f
                        }
                    }

                    val tv = TextView(c).apply {
                        text = "${kw.phrase}   ${if (kw.start) "启动" else "停止"}"
                        textSize = 14f
                        setTextColor(Color.parseColor(if (kw.start) C_GREEN else C_ORANGE))
                        alpha = if (cb.isChecked) 1f else 0.4f
                        setPadding(dp(c, 4), dp(c, 10), dp(c, 8), dp(c, 10))
                        isClickable = true
                        isFocusable = true
                        contentDescription = "关键词「${kw.phrase}」。点按修改。"
                        setOnClickListener {
                            val eb = EditText(c).apply {
                                setText(kw.phrase)
                                hint = "随便写，比如「大黄启动解说」"
                                textSize = 16f
                                setSingleLine(true)
                            }
                            AlertDialog.Builder(c)
                                .setTitle("改关键词")
                                .setView(eb)
                                .setPositiveButton("确定") { _, _ ->
                                    val v = eb.text.toString().trim()
                                    if (v.isNotEmpty()) {
                                        val idx = items.indexOf(kw)
                                        if (idx >= 0) {
                                            items[idx] = kw.copy(phrase = v)
                                            // ⚠️ 不调 rebuild()！
                                            // 只更新这一个 TextView，避免重建整棵树
                                            // （44 服务 × 5 View = 220+ View，重建会 ANR）
                                            text = "$v   ${if (kw.start) "启动" else "停止"}"
                                            AppSettings.setPhraseEnabled(c, kw.phrase, cb.isChecked)
                                        }
                                    }
                                }
                                .setNegativeButton("取消", null)
                                .show()
                        }
                    }
                    phraseTv = tv

                    row.addView(cb)
                    row.addView(tv, LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    ))
                    container.addView(row)
                }

                // ── 加关键词 ──
                container.addView(TextView(c).apply {
                    text = "   + 加关键词"
                    textSize = 14f
                    setTextColor(Color.parseColor(C_GREEN))
                    setPadding(dp(c, 22), dp(c, 9), 0, dp(c, 13))
                    isClickable = true
                    isFocusable = true
                    contentDescription = "给${displayName(comp)}加关键词"
                    setOnClickListener {
                        addKeywordDialog(c, displayName(comp)) { phrase, start ->
                            items.add(Kw(phrase, comp, start))
                            expanded.add(comp)
                            rebuild()
                        }
                    }
                })
            }
        }

        rebuild()

        val scroll = ScrollView(c).apply {
            addView(container)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 470)
            )
        }

        AlertDialog.Builder(c)
            .setTitle("语音关键词")
            .setView(scroll)
            .setPositiveButton("保存") { _, _ ->
                // 保存时**没有任何 UI 重建**，只是写存储
                val raw = items.joinToString("\n") { kw ->
                    when {
                        kw.comp == "master" && kw.start -> "${kw.phrase}|ensure:master"
                        kw.comp == "master" -> "${kw.phrase}|master"
                        // ⚠️ 用裸组件名 = toggle（开着就关，关着就开）
                        else -> "${kw.phrase}|${kw.comp}"
                    }
                }
                AppSettings.setVoiceKeywordsRaw(c, raw)
                AppSettings.invalidateKeywordCache()
                toast(c, "已保存 ${items.size} 个关键词")
            }
            .setNegativeButton("恢复默认") { _, _ ->
                AppSettings.setVoiceKeywordsRaw(c, "")
                AppSettings.enableAllPhrases(c)
                AppSettings.invalidateKeywordCache()
                toast(c, "已恢复默认")
            }
            .show()
    }

    /** 给某个服务加一条关键词。 */
    private fun addKeywordDialog(
        c: Context,
        svcName: String,
        onAdd: (phrase: String, start: Boolean) -> Unit
    ) {
        val eb = EditText(c).apply {
            hint = "想说什么都行，比如「大黄启动解说」"
            textSize = 16f
            setSingleLine(true)
        }
        AlertDialog.Builder(c)
            .setTitle("给「$svcName」加关键词")
            .setMessage("说完这个词就执行。")
            .setView(eb)
            .setPositiveButton("下一步") { _, _ ->
                val phrase = eb.text.toString().trim()
                if (phrase.isEmpty()) return@setPositiveButton
                AlertDialog.Builder(c)
                    .setTitle("「$phrase」要做什么")
                    .setItems(arrayOf("启动 $svcName", "停止 $svcName")) { _, which ->
                        onAdd(phrase, which == 0)
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ══════════════════════════════════════════════════════════════
    // 选择要监听的助手
    // ══════════════════════════════════════════════════════════════

    fun showSearch(activity: android.app.Activity) {
        val c = activity
        val eb = EditText(c).apply {
            hint = "输入应用名或包名的一部分"
            textSize = 15f
            setSingleLine(true)
        }
        AlertDialog.Builder(c)
            .setTitle("搜索应用")
            .setMessage("从本机所有应用里找，找到后点一下加入监听。")
            .setView(eb)
            .setPositiveButton("搜索") { _, _ ->
                val q = eb.text.toString().trim()
                if (q.isEmpty()) return@setPositiveButton
                val found = runCatching {
                    AssistantBridge.searchAssistants(c, q)
                }.getOrDefault(emptyList())
                if (found.isEmpty()) {
                    toast(c, "没找到包含「$q」的应用")
                    return@setPositiveButton
                }
                val names = found.map { "${it.label}\n${it.pkg}" }.toTypedArray()
                AlertDialog.Builder(c)
                    .setTitle("找到 ${found.size} 个")
                    .setItems(names) { _, which ->
                        val e = found[which]
                        val cur = AppSettings.assistantPkgs(c)
                            .map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
                        if (!cur.contains(e.pkg)) {
                            cur.add(e.pkg)
                            AppSettings.setAssistantPkgsRaw(c, cur.joinToString("\n"))
                            AssistantBridge.invalidatePkgCache()
                            toast(c, "已加入：${e.label}")
                        } else {
                            toast(c, "${e.label} 已在列表里")
                        }
                    }
                    .setNegativeButton("关闭", null)
                    .show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ══════════════════════════════════════════════════════════════
    // 唤醒词
    // ══════════════════════════════════════════════════════════════

    /** 唤醒词设置界面。 */
    /**
     * 语音设置主界面。
     *
     * 内容：
     *   · 唤醒词（点一下改，每个词可配服务）
     *   · 开始 / 停止监听
     *   · 持续聆听
     *   · 手势启动
     */
    fun showVoiceControl(activity: android.app.Activity) {
        val c = activity

        // 录音权限
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                c, android.Manifest.permission.RECORD_AUDIO
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            androidx.core.app.ActivityCompat.requestPermissions(
                c, arrayOf(android.Manifest.permission.RECORD_AUDIO), 0x9A20
            )
            toast(c, "请允许录音权限")
            return
        }

        val alwaysListen = AppSettings.voiceAlwaysListen(c)
        val gesture = AppSettings.voiceGesture(c)

        val ll = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(c, 18), dp(c, 8), dp(c, 18), dp(c, 8))
        }

        // ── 关键词（点一下编辑）──
        val kwList = runCatching { SherpaKws.readKeywords(c) }.getOrDefault(emptyList())
        val kwCount = kwList.size

        val kwBtn = TextView(c).apply {
            text = if (kwCount == 0) "关键词：未设置" else "关键词（$kwCount 个）"
            textSize = 15f
            setTextColor(Color.parseColor(C_GREEN))
            setBackgroundColor(Color.parseColor(C_CARD2))
            setPadding(dp(c, 14), dp(c, 14), dp(c, 14), dp(c, 14))
            isClickable = true
            isFocusable = true
            contentDescription =
                if (kwCount == 0) "关键词未设置，双击新建"
                else "关键词 $kwCount 个，双击编辑"
            setOnClickListener { showEditWakeWord(c as android.app.Activity) }
        }
        ll.addView(kwBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(c, 8) })

        // ── 开始 / 停止 按钮 ──
        val actionBtn = TextView(c).apply {
            text = if (VoiceEngine.isListening()) "停止监听" else "开始监听"
            textSize = 16f
            setTextColor(Color.WHITE)
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(c, 10).toFloat()
                setColor(Color.parseColor(if (VoiceEngine.isListening()) C_ORANGE else C_GREEN))
            }
            gravity = Gravity.CENTER
            setPadding(dp(c, 14), dp(c, 16), dp(c, 14), dp(c, 16))
            isClickable = true
            isFocusable = true
            contentDescription = text
            setOnClickListener {
                if (VoiceEngine.isListening()) {
                    VoiceEngine.stop()
                    text = "开始监听"
                    (background as? android.graphics.drawable.GradientDrawable)?.setColor(
                        Color.parseColor(C_GREEN)
                    )
                    toast(c, "已停止")
                } else {
                    text = "启动中…"
                    Thread {
                        val started = VoiceEngine.start(c)
                        c.runOnUiThread {
                            if (started) {
                                text = "停止监听"
                                (background as? android.graphics.drawable.GradientDrawable)?.setColor(
                                    Color.parseColor(C_ORANGE)
                                )
                                toast(c, "已开始，说唤醒词试试")
                            } else {
                                text = "开始监听"
                                toast(c, "启动失败，请检查录音权限")
                            }
                        }
                    }.start()
                }
            }
        }
        ll.addView(actionBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(c, 8) })

        // ── 持续聆听 ──
        val alwaysCb = CheckBox(c).apply {
            text = "持续聆听（不按键，随时说）"
            textSize = 15f
            isChecked = alwaysListen
            isFocusable = true
            setTextColor(Color.parseColor(C_TEXT))
            setOnCheckedChangeListener { _, checked ->
                AppSettings.setVoiceAlwaysListen(c, checked)
                if (checked) {
                    VoiceEngine.start(c)
                    toast(c, "已开启持续聆听")
                } else {
                    VoiceEngine.stop()
                    toast(c, "已关闭，改用手势启动")
                }
            }
        }
        ll.addView(alwaysCb)

        // ── 手势启动 ──
        val gestureRow = TextView(c).apply {
            val gLabel = if (gesture.isEmpty()) "不使用" else gesture
            text = "手势启动：" + if (gesture.isEmpty()) "不使用" else gesture
            textSize = 15f
            setTextColor(Color.parseColor(C_TEXT))
            setBackgroundColor(Color.parseColor(C_CARD2))
            setPadding(dp(c, 14), dp(c, 14), dp(c, 14), dp(c, 14))
            isClickable = true
            isFocusable = true
            contentDescription = "手势启动 $gLabel，双击选择"
            setOnClickListener {
                val opts = arrayOf("不使用", "摇一摇", "背面双击", "双击上键", "双击下键")
                val keys = arrayOf("", "shake", "backtap", "volup", "voldown")
                val cur = AppSettings.voiceGesture(c)
                val idx = keys.indexOf(cur).coerceAtLeast(0)
                AlertDialog.Builder(c)
                    .setTitle("选择唤醒手势")
                    .setSingleChoiceItems(opts, idx) { d, which ->
                        AppSettings.setVoiceGesture(c, keys[which])
                        text = "手势启动：" + opts[which]
                        toast(c, "已设为${opts[which]}")
                        d.dismiss()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
        ll.addView(gestureRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(c, 8) })

        AlertDialog.Builder(c)
            .setTitle("语音设置")
            .setView(ScrollView(c).apply { addView(ll) })
            .setPositiveButton("关闭", null)
            .show()
    }
    /**
     * 应用屏蔽：勾选的应用里不启动语音识别。
     *
     * 用户想法："勾选微信，在微信里语音识别的麦克风就自动关闭。"
     *
     * 界面：
     *   搜索框 [          ]
     *   ☐ 微信
     *   ☑ 抖音
     *   ☐ 设置
     *   ...
     *   [取消] [保存]
     */
    fun showAppBlock(activity: android.app.Activity) {
        val c = activity

        // 暂停识别（编辑时别误触）
        val wasListening = VoiceEngine.isListening()
        if (wasListening) runCatching { VoiceEngine.stop() }

        val blocked = AppSettings.voiceBlockPkgs(c).toMutableSet()

        // ══ 扫描应用列表 ══
        //
        // 方案：全部第三方应用 + 有桌面图标的系统应用
        //
        // 为什么这样：
        //   · 第三方应用有些没桌面图标（插件、后台工具），但用户可能仍要屏蔽
        //   · 系统应用有 390 个，大部分是内部组件（com.android.xxx），
        //     用户永远不会"在里面"，全列出来只是噪音
        //
        // 排序：第三方在前，系统在后，各自按名称排。
        val apps = runCatching {
            val pm = c.packageManager
            val selfPkg = c.packageName

            // ① 有桌面图标的包（用于筛选系统应用）
            val launcherPkgs = runCatching {
                val intent = android.content.Intent(android.content.Intent.ACTION_MAIN)
                    .addCategory(android.content.Intent.CATEGORY_LAUNCHER)
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, android.content.pm.PackageManager.MATCH_ALL)
                    .mapNotNull { it.activityInfo?.packageName }
                    .toSet()
            }.getOrDefault(emptySet())

            data class Item(val pkg: String, val label: String, val third: Boolean)

            @Suppress("DEPRECATION")
            pm.getInstalledApplications(android.content.pm.PackageManager.GET_META_DATA)
                .asSequence()
                .filter { it.packageName != selfPkg }
                .mapNotNull { ai ->
                    val pkg = ai.packageName
                    val isThird = (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0
                    // 第三方全要；系统应用只要有桌面图标
                    if (!isThird && pkg !in launcherPkgs) return@mapNotNull null

                    val label = runCatching {
                        pm.getApplicationLabel(ai)?.toString()
                    }.getOrNull()?.takeIf { it.isNotBlank() } ?: pkg

                    Item(pkg, label, isThird)
                }
                .distinctBy { it.pkg }
                .sortedWith(
                    compareByDescending<Item> { it.third }
                        .thenBy { it.label }
                )
                .toList()
        }.getOrDefault(emptyList())

        val thirdCount = apps.count { it.third }
        val sysCount = apps.size - thirdCount
        Diag.log("appblock", "应用列表：第三方 $thirdCount，系统 $sysCount，共 ${apps.size}")

        val container = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(c, 16), dp(c, 8), dp(c, 16), dp(c, 8))
        }

        // 搜索框
        val search = EditText(c).apply {
            hint = "搜索应用名"
            textSize = 15f
            setSingleLine(true)
        }
        container.addView(search)

        val listWrap = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(c, 8), 0, 0)
        }
        container.addView(listWrap)

        var checks = ArrayList<Pair<String, CheckBox>>()

        fun rebuild(filter: String) {
            listWrap.removeAllViews()
            checks = ArrayList()
            val f = filter.trim()
            val shown = if (f.isEmpty()) {
                apps
            } else {
                apps.filter {
                    it.label.contains(f, true) || it.pkg.contains(f, true)
                }
            }
            if (shown.isEmpty()) {
                listWrap.addView(TextView(c).apply {
                    text = "没有匹配的应用"
                    textSize = 14f
                    setTextColor(Color.parseColor(C_SUB))
                    setPadding(0, dp(c, 12), 0, 0)
                })
                return
            }
            shown.forEach { item ->
                val pkg = item.pkg
                val label = if (item.third) item.label else "${item.label}（系统）"
                val cb = CheckBox(c).apply {
                    text = label
                    textSize = 15f
                    isChecked = pkg in blocked
                    isFocusable = true
                    setTextColor(Color.parseColor(C_TEXT))
                    setPadding(0, dp(c, 6), 0, dp(c, 6))
                    contentDescription = buildString {
                        append(label)
                        append("。")
                        append(if (pkg in AppSettings.voiceBlockPkgs(c)) "已屏蔽" else "未屏蔽")
                    }
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) blocked.add(pkg) else blocked.remove(pkg)
                    }
                }
                checks.add(pkg to cb)
                listWrap.addView(cb)
            }
        }

        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, cc: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, cc: Int) {
                rebuild(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })

        rebuild("")

        container.addView(TextView(c).apply {
            text = "\n勾选的应用里不会启动语音识别。\n" +
                "不勾选的（比如桌面）正常识别。\n" +
                "第三方 $thirdCount 个 · 系统 $sysCount 个。"
            textSize = 12f
            setTextColor(Color.parseColor(C_SUB))
            setPadding(0, dp(c, 10), 0, 0)
        })

        val dlg = AlertDialog.Builder(c)
            .setTitle("应用屏蔽")
            .setView(ScrollView(c).apply { addView(container) })
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
            .create()

        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                AppSettings.setVoiceBlockPkgs(c, blocked)
                toast(c, "已保存，屏蔽 ${blocked.size} 个应用")
                Diag.log("voicegate", "屏蔽列表：${blocked.joinToString(",")}")
                dlg.dismiss()
            }
        }

        dlg.setOnDismissListener {
            if (wasListening && AppSettings.voiceAlwaysListen(c)) {
                runCatching { VoiceEngine.start(c) }
            }
        }

        dlg.show()
    }

        /**
     * 关键词编辑：可改、可开关、可绑服务。
     *
     * 新建流程：
     *   ① 点「+ 新建关键词」
     *   ② 选服务
     *   ③ 弹出编辑框，预填服务名，可删改
     *   ④ 确定 → 加进列表
     *   ⑤ 点「保存」写入配置
     */
    fun showEditWakeWord(activity: android.app.Activity) {
        val c = activity

        // ══ 关键：编辑时暂停语音识别 ══
        //
        // 用户反馈："在编辑的时候这个关键词被读取到了，
        // 被识别到了，它就这个启动了，应该停止麦克风识别。"
        //
        // 因为编辑时要念出关键词内容，KWS 会误触发。
        val wasListening = VoiceEngine.isListening()
        if (wasListening) {
            VoiceEngine.stop()
            Diag.log("kwui", "编辑界面打开 → 已暂停识别")
        }

        val items = AppSettings.wakeWordItems(c)
        val services = runCatching {
            SvcRepo.all(c).map { it.comp to it.label }
        }.getOrDefault(emptyList())

        val container = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(c, 16), dp(c, 8), dp(c, 16), dp(c, 8))
        }

        data class Row(
            val wrap: LinearLayout,
            val cb: CheckBox,
            val edit: EditText,
            val btn: TextView,
            var comp: String,
        )

        val rows = ArrayList<Row>()

        fun labelOf(comp: String): String =
            services.firstOrNull { it.first == comp }?.second ?: "选服务"

        fun addRow(word: String, comp: String, enabled: Boolean) {
            val wrap = LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(c, 4), 0, dp(c, 4))
            }

            val cb = CheckBox(c).apply {
                isChecked = enabled
                isFocusable = true
                contentDescription = if (enabled) "已启用" else "已关闭"
            }

            val edit = EditText(c).apply {
                setText(word)
                hint = "关键词"
                textSize = 15f
                setSingleLine(true)
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            }

            val btn = TextView(c).apply {
                text = labelOf(comp)
                textSize = 12f
                setTextColor(Color.parseColor(C_GREEN))
                setBackgroundColor(Color.parseColor(C_CARD2))
                setPadding(dp(c, 6), dp(c, 10), dp(c, 6), dp(c, 10))
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(c, 2) }
            }

            val del = TextView(c).apply {
                text = "×"
                textSize = 18f
                setTextColor(Color.parseColor(C_ORANGE))
                setPadding(dp(c, 6), dp(c, 4), dp(c, 6), dp(c, 4))
                isClickable = true
                isFocusable = true
                contentDescription = "删除"
            }

            val r = Row(wrap, cb, edit, btn, comp)

            btn.setOnClickListener {
                if (services.isEmpty()) {
                    toast(c, "没有可用的无障碍服务")
                    return@setOnClickListener
                }
                val names = services.map { it.second }.toTypedArray()
                val keys = services.map { it.first }
                val idx = keys.indexOf(r.comp).coerceAtLeast(0)
                AlertDialog.Builder(c)
                    .setTitle("选择服务")
                    .setSingleChoiceItems(names, idx) { d, which ->
                        // 只换服务，不动关键词文字
                        // （用户改过的词不能被覆盖）
                        r.comp = keys[which]
                        btn.text = names[which]
                        d.dismiss()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }

            del.setOnClickListener {
                container.removeView(wrap)
                rows.remove(r)
            }

            wrap.addView(cb)
            wrap.addView(edit)
            wrap.addView(btn)
            wrap.addView(del)
            container.addView(wrap)
            rows.add(r)
            Diag.log("kwui", "addRow [$word] -> ${rows.size} 行")
        }

        if (items.isNotEmpty()) {
            items.forEach { addRow(it.word, it.comp, it.enabled) }
        }

        val addBtn = TextView(c).apply {
            text = "+ 新建关键词"
            textSize = 15f
            setTextColor(Color.parseColor(C_GREEN))
            setPadding(dp(c, 8), dp(c, 14), dp(c, 8), dp(c, 14))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (services.isEmpty()) {
                    toast(c, "没有可用的无障碍服务")
                    return@setOnClickListener
                }
                val names = services.map { it.second }.toTypedArray()
                val keys = services.map { it.first }

                // 第一步：选服务
                AlertDialog.Builder(c)
                    .setTitle("第一步：选择服务")
                    .setItems(names) { _, which ->
                        val label = names[which]
                        val comp = keys[which]

                        // 第二步：预填服务名
                        val et = EditText(c).apply {
                            setText(label)
                            hint = "关键词（可删改）"
                            textSize = 17f
                            setSingleLine(true)
                            setSelection(label.length)
                        }

                        AlertDialog.Builder(c)
                            .setTitle("第二步：确认关键词")
                            .setMessage("服务名是「$label」，\n可删掉多余的字，或改成你想说的词。")
                            .setView(et)
                            .setPositiveButton("确定") { d2, _ ->
                                val w = et.text.toString().trim()
                                if (w.isEmpty()) {
                                    toast(c, "不能为空")
                                } else {
                                    addRow(w, comp, true)
                                    toast(c, "已添加「$w」")
                                }
                                d2.dismiss()
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
        container.addView(addBtn)

        container.addView(TextView(c).apply {
            text = "\n· 勾选框 = 启用/关闭\n" +
                "· 关键词文字可改，拼音自动生成\n" +
                "· 同一服务可用多个关键词"
            textSize = 12f
            setTextColor(Color.parseColor(C_SUB))
            setPadding(0, dp(c, 10), 0, 0)
        })

        // ══ 用 create() + show()，避免嵌套对话框的焦点问题 ══
        val dlg = AlertDialog.Builder(c)
            .setTitle("关键词")
            .setView(ScrollView(c).apply { addView(container) })
            .setPositiveButton("保存", null)   // 先用 null，再手动设监听
            .setNegativeButton("取消", null)
            .create()

        // ══ 关闭时恢复识别 ══
        dlg.setOnDismissListener {
            if (wasListening && AppSettings.voiceAlwaysListen(c)) {
                runCatching {
                    VoiceEngine.start(c)
                    Diag.log("kwui", "编辑界面关闭 → 已恢复识别")
                }
            }
        }

        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val allItems = ArrayList<AppSettings.KwItem>()
                val enabledWords = ArrayList<String>()
                Diag.log("kwui", "保存检测：${rows.size} 行")
                for (r in rows) {
                    val w = r.edit.text.toString().trim()
                    if (w.isEmpty()) continue
                    if (r.comp.isEmpty()) {
                        toast(c, "「$w」还没选服务")
                        return@setOnClickListener
                    }
                    allItems.add(AppSettings.KwItem(w, r.comp, r.cb.isChecked))
                    if (r.cb.isChecked) enabledWords.add(w)
                }
                if (allItems.isEmpty()) {
                    toast(c, "至少加一个")
                    return@setOnClickListener
                }
                // 检查重复
                val dup = allItems.groupBy { it.word }.filter { it.value.size > 1 }.keys
                if (dup.isNotEmpty()) {
                    toast(c, "关键词重复：${dup.joinToString("/")}")
                    return@setOnClickListener
                }
                if (enabledWords.isEmpty()) {
                    toast(c, "至少启用一个")
                    return@setOnClickListener
                }
                val err = SherpaKws.saveKeywords(c, enabledWords)
                if (err != null) {
                    toast(c, err)
                    return@setOnClickListener
                }
                AppSettings.setWakeWordItems(c, allItems)
                val off = allItems.count { !it.enabled }
                toast(
                    c,
                    "已保存 ${allItems.size} 个" + if (off > 0) "（$off 关闭）" else ""
                )
                dlg.dismiss()
                (c as? MainActivity)?.runOnUiThread {
                    (c as? MainActivity)?.invalidateCurrentPage()
                }
            }
        }

        dlg.show()
    }









    /**
     * 语音诊断页。
     *
     * 显示最近 30 次捕获：来源、文字、是否命中、原因。
     * 用户测很多关键词时，一眼能看出哪个不行、为什么不行。
     */
    fun showDiagnostics(activity: android.app.Activity) {
        val c = activity
        val traces = AssistantBridge.recentTraces()

        val container = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(c, 14), dp(c, 8), dp(c, 14), dp(c, 8))
        }

        if (traces.isEmpty()) {
            container.addView(TextView(c).apply {
                text = "还没有捕获记录。\n\n" +
                    "用法：\n" +
                    "1. 说一个唤醒词，比如「小护」\n" +
                    "2. 回这里看结果\n\n" +
                    "会显示：识别的原文、是否命中、没命中的原因。"
                textSize = 14f
                setTextColor(Color.parseColor(C_SUB))
                setPadding(0, dp(c, 12), 0, dp(c, 12))
            })
        } else {
            val fmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
            traces.forEach { tr ->
                val card = LinearLayout(c).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, dp(c, 8), 0, dp(c, 10))
                }

                val ok = tr.matched.isNotEmpty()

                card.addView(TextView(c).apply {
                    text = "${fmt.format(java.util.Date(tr.time))}   ${tr.pkg.substringAfterLast('.')}"
                    textSize = 12f
                    setTextColor(Color.parseColor(C_SUB))
                })

                card.addView(TextView(c).apply {
                    text = "文字：${if (tr.text.isEmpty()) "(空)" else tr.text}"
                    textSize = 14f
                    setTextColor(Color.parseColor(C_TEXT))
                    setPadding(0, dp(c, 3), 0, dp(c, 3))
                })

                card.addView(TextView(c).apply {
                    text = if (ok) {
                        "✓ 命中「${tr.matched}」→ 已执行"
                    } else {
                        "✗ ${tr.reason}"
                    }
                    textSize = 13f
                    setTextColor(Color.parseColor(if (ok) C_GREEN else C_ORANGE))
                })

                // 分隔线
                card.addView(View(c).apply {
                    setBackgroundColor(Color.parseColor(C_CARD2))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 1)
                    )
                })

                container.addView(card)
            }
        }

        val scroll = ScrollView(c).apply {
            addView(container)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 480)
            )
        }

        AlertDialog.Builder(c)
            .setTitle("语音诊断（最近 ${traces.size} 次）")
            .setView(scroll)
            .setPositiveButton("关闭", null)
            .setNeutralButton("节点ID") { _, _ ->
                val svc = TapAgentService.instance
                if (svc == null) {
                    AlertDialog.Builder(c)
                        .setTitle("点按代理未运行")
                        .setMessage("请先开启「点按代理」无障碍服务")
                        .setPositiveButton("知道了", null)
                        .show()
                    return@setNeutralButton
                }
                val ids = runCatching { svc.dumpViewIds() }.getOrDefault("(出错)")
                AlertDialog.Builder(c)
                    .setTitle("当前界面的节点 ID")
                    .setMessage(ids)
                    .setPositiveButton("关闭", null)
                    .show()
            }
            .setNeutralButton("读屏测试") { _, _ ->
                // 让用户看「现在屏幕上能读到什么」—— 这是判断桥接能否工作的关键
                val svc = TapAgentService.instance
                if (svc == null) {
                    AlertDialog.Builder(c)
                        .setTitle("点按代理未运行")
                        .setMessage("读屏靠「点按代理」无障碍服务。\\n请先到设置里打开它。")
                        .setPositiveButton("知道了", null)
                        .show()
                    return@setNeutralButton
                }
                val dump = runCatching { svc.dumpScreenText() }.getOrDefault("（出错）")
                AlertDialog.Builder(c)
                    .setTitle("现在能读到的文字")
                    .setMessage(dump)
                    .setPositiveButton("关闭", null)
                    .show()
            }
            .show()
    }

        // ══════════════════════════════════════════════════════════════

    private fun toast(c: Context, msg: String) {
        android.widget.Toast.makeText(c, msg, android.widget.Toast.LENGTH_SHORT).show()
    }
}
