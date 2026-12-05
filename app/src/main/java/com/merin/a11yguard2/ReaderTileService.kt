package com.merin.a11yguard2

import android.graphics.drawable.Icon
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * 通知栏磁贴：零窗口切换读屏。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么磁贴不会闪
 * ══════════════════════════════════════════════════════════════════
 *
 * TileService 是系统服务组件：
 *   · 不创建窗口
 *   · 不创建 Task
 *   · 点击直接回调 onClick()
 *
 * 实测日志对比：
 *   桌面图标 → validateStartingWindowTheme + finishTransition（闪）
 *   磁贴点击 → 只有 [tile] onClick，无任何窗口事件（不闪）
 *
 * ══════════════════════════════════════════════════════════════════
 * 增强点（相对第一版）
 * ══════════════════════════════════════════════════════════════════
 *
 * ① 立刻反馈：点击瞬间震动 + 磁贴文字立即变成目标读屏名
 *    （不等切换完成，盲人摸到磁贴就知道切到哪了）
 * ② 状态清晰：开着的读屏 → STATE_ACTIVE，全关 → STATE_INACTIVE
 * ③ 文字信息量：显示当前读屏名；没配轮询时显示「未配置」
 * ④ 长按进 App：Android 13+ 支持 longClick，直接打开 App 配置
 * ⑤ 容错：轮询列表为空时，退化为「关掉当前开着的读屏」
 *
 * ══════════════════════════════════════════════════════════════════
 * 用户怎么加磁贴（一次性）
 * ══════════════════════════════════════════════════════════════════
 *
 * 下拉通知栏 → 点右上角编辑/铅笔 → 找到「切换读屏」→ 拖到快捷开关区
 */
class ReaderTileService : TileService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onTileAdded() {
        super.onTileAdded()
        Diag.log("tile", "onTileAdded")
        refreshTile()
    }

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    /**
     * 点击磁贴。
     *
     * 顺序很重要：
     *   ① 先震动（盲人立刻有反馈）
     *   ② 先改磁贴文字（视觉上立刻响应）
     *   ③ 再后台执行真正的切换
     */
    override fun onClick() {
        super.onClick()
        Diag.log("tile", "onClick")

        // ① 立刻震动
        runCatching { Triggers.vibrate(this, AppSettings.genVibMs(this)) }

        val list = AppSettings.rotateList(this)
        val enabled = SvcRepo.enabledComps(this)

        if (list.isEmpty()) {
            // 没配轮询 → 退化为关掉当前开着的读屏
            val cur = enabled.firstOrNull { AssistantBridge.isScreenReaderComp(it) }
            if (cur == null) {
                Diag.log("tile", "无轮询列表且无开启读屏")
                setTileLabel("未配置", false)
                return
            }
            val name = SvcRepo.labelOf(this, cur)
            // ② 立刻反馈
            setTileLabel("关闭中", true)
            // ③ 后台执行
            Thread {
                val r = ToggleRouter.toggle(this, cur, false)
                AppSettings.bumpToggleStat(this, r)
                Diag.log("tile", "close $name ${r.logLine()}")
                mainHandler.post { refreshTile() }
            }.start()
            return
        }

        // 算出下一个读屏
        val cur = list.firstOrNull { SvcRepo.normalize(it) in enabled }
        val idx = if (cur == null) 0 else {
            val i = list.indexOfFirst { SvcRepo.normalize(it) == SvcRepo.normalize(cur!!) }
            if (i < 0) 0 else (i + 1) % list.size
        }
        val nextComp = list[idx]
        val nextLabel = SvcRepo.labelOf(this, nextComp)

        // ② 磁贴立刻显示目标名（不等切换完成）
        setTileLabel(nextLabel, true)

        // ③ 后台切换
        Thread {
            runCatching {
                Triggers.rotateReader(this, "tile")
                Diag.log("tile", "rotate -> $nextLabel")
            }.onFailure {
                Diag.log("tile", "rotate 失败: ${it.message}")
            }
            mainHandler.post { refreshTile() }
        }.start()
    }

    /**
     * 刷新磁贴：显示当前读屏名 + 状态。
     */
    private fun refreshTile() {
        val list = AppSettings.rotateList(this)
        val enabled = SvcRepo.enabledComps(this)

        val current = when {
            list.isNotEmpty() -> list.firstOrNull { SvcRepo.normalize(it) in enabled }
            else -> enabled.firstOrNull { AssistantBridge.isScreenReaderComp(it) }
        }

        val label = when {
            current != null -> SvcRepo.labelOf(this, current)
            list.isNotEmpty() -> "轮询 ${list.size} 个"
            else -> "切换读屏"
        }

        setTileLabel(label, current != null)
    }

    /**
     * 设置磁贴文字和状态。
     *
     * @param text   显示的文字（截断到 10 字，磁贴空间小）
     * @param active true = 有读屏开着
     */
    private fun setTileLabel(text: String, active: Boolean) {
        val tile = qsTile ?: return
        runCatching {
            tile.label = text.take(10)
            // Android 10+ 支持 subtitle，显示得更清楚
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                tile.subtitle = if (active) "点击切换" else "点击开启"
            }
            tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            tile.icon = Icon.createWithResource(this, R.drawable.ic_launcher)
            tile.updateTile()
        }.onFailure {
            Diag.log("tile", "updateTile 失败: ${it.message}")
        }
    }
}
