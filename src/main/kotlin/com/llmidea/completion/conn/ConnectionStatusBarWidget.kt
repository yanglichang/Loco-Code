package com.llmidea.completion.conn

import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.PopupStep
import com.intellij.openapi.ui.popup.util.BaseListPopupStep
import com.intellij.util.Consumer
import com.intellij.ui.awt.RelativePoint
import com.llmidea.completion.config.CompletionSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.awt.Point
import java.awt.event.MouseEvent

/**
 * 状态栏工厂:注册 "Llama" 连接状态指示器。
 * 通过 plugin.xml 的 com.intellij.statusBarWidgetFactory 扩展点注册。
 */
class ConnectionStatusBarWidgetFactory : StatusBarWidgetFactory {
    override fun getId(): String = "LlmIdea.ConnectionWidget"
    override fun getDisplayName(): String = "LLM Connection"
    override fun isAvailable(project: Project): Boolean = true
    override fun isEnabledByDefault(): Boolean = true
    override fun isConfigurable(): Boolean = true
    override fun canBeEnabledOn(statusBar: StatusBar): Boolean = true

    override fun createWidget(project: Project): StatusBarWidget =
        ConnectionStatusBarWidget(project)

    override fun createWidget(project: Project, scope: CoroutineScope): StatusBarWidget {
        // 2023.3 推荐使用带协程作用域的版本:widget 用该 scope 订阅状态。
        return ConnectionStatusBarWidget(project, scope)
    }

    override fun disposeWidget(widget: StatusBarWidget) {
        widget.dispose()
    }
}

/**
 * 连接状态 widget。文本反映当前状态。
 *
 * 普通用户只看到重试与设置；仅本地后端且配置了对应脚本时，
 * 才显示启动/停止本地服务。
 */
class ConnectionStatusBarWidget(
    private val project: Project?,
    private val scope: CoroutineScope? = null
) : StatusBarWidget, StatusBarWidget.TextPresentation {

    private var statusBar: StatusBar? = null
    @Volatile private var text: String = "Llama …"
    @Volatile private var tooltip: String = "LLM 补全:初始化中(点击启动/停止/设置)"
    private var collectorJob: Job? = null

    override fun ID(): String = "LlmIdea.ConnectionWidget"

    override fun install(statusBar: StatusBar) {
        this.statusBar = statusBar
        val cs = scope
        if (cs != null) {
            collectorJob = cs.launch {
                LlamaConnectionService.instance.status.collectLatest { update(it) }
            }
        } else {
            // 无协程作用域时,回退为直接读取当前快照(尽量保持可见)。
            update(LlamaConnectionService.instance.status.value)
        }
    }

    override fun getPresentation(): StatusBarWidget.WidgetPresentation = this
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun getPresentation(type: StatusBarWidget.PlatformType): StatusBarWidget.WidgetPresentation = this

    override fun getText(): String = text
    override fun getTooltipText(): String = tooltip
    override fun getAlignment(): Float = java.awt.Component.CENTER_ALIGNMENT

    /**
     * 点击时显示弹窗菜单:启动 / 停止 / 重试 / 设置。
     */
    override fun getClickConsumer(): Consumer<MouseEvent> = Consumer { e ->
        showPopup(e)
    }

    private fun showPopup(e: MouseEvent) {
        val service = LlamaConnectionService.instance
        val st = service.status.value
        val items = mutableListOf<String>()
        val actions = mutableMapOf<String, () -> Unit>()

        val settings = CompletionSettings.instance
        val isLocalBackend = settings.backend == CompletionSettings.LLAMA_CPP_BACKEND

        if (isLocalBackend && settings.startScriptPath.isNotBlank()) {
            items.add("启动本地服务")
            actions["启动本地服务"] = {
                runBackground {
                    val msg = service.startModel()
                    notify(msg)
                }
            }
        }

        if (isLocalBackend && settings.stopScriptPath.isNotBlank()) {
            items.add("停止本地服务")
            actions["停止本地服务"] = {
                runBackground {
                    val msg = service.stopModel()
                    notify(msg)
                }
            }
        }

        if (st.state == ConnectionState.OFFLINE || st.state == ConnectionState.ERROR) {
            items.add("重试连接")
            actions["重试连接"] = {
                service.resetCircuit()
                runBackground {
                    service.probe()
                }
            }
        }

        items.add("打开设置…")
        actions["打开设置…"] = {
            if (project != null) {
                com.intellij.openapi.options.ShowSettingsUtil.getInstance()
                    .showSettingsDialog(project, com.llmidea.completion.config.CompletionConfigurable::class.java)
            }
        }

        val step = object : BaseListPopupStep<String>("LLM 补全", items) {
            override fun onChosen(selectedValue: String?, finalChoice: Boolean): PopupStep<String>? {
                val action = selectedValue?.let(actions::get) ?: return null
                @Suppress("UNCHECKED_CAST")
                return doFinalStep { action() } as PopupStep<String>?
            }
        }

        val popup = JBPopupFactory.getInstance().createListPopup(step)
        val component = e.component ?: return
        // popup 在显示前 size 为 null,用固定偏移上移到点击位置上方
        val height = popup.size?.height ?: 100
        val point = Point(0, -height)
        popup.show(RelativePoint(component, point))
    }

    /**
     * 在后台协程中执行 [block];无 scope 时跳过(理论上不会发生)。
     */
    private fun runBackground(block: suspend () -> Unit) {
        val cs = scope ?: return
        cs.launch { block() }
    }

    /**
     * 通知:把 [msg] 写入 IDE 通知组,供用户看到脚本执行结果。
     */
    private fun notify(msg: String) {
        com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
            com.intellij.notification.NotificationGroupManager.getInstance()
                .getNotificationGroup("LlmIdea")
                .createNotification("LLM 补全", msg, com.intellij.notification.NotificationType.INFORMATION)
                .notify(project)
        }
    }

    override fun dispose() {
        collectorJob?.cancel()
        statusBar = null
    }

    private fun update(st: ConnectionStatus) {
        val (t, tip) = ConnectionStatusText.describe(st)
        text = t
        tooltip = tip
        statusBar?.updateWidget(ID())
    }
}
