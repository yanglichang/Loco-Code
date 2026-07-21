package com.llmidea.completion.conn

import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.util.Consumer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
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
 * 连接状态 widget。文本反映当前状态,点击:
 *  - 离线/错误/熔断 → 重置熔断并重试探活;
 *  - 其它 → 打开设置页。
 */
class ConnectionStatusBarWidget(
    private val project: Project?,
    private val scope: CoroutineScope? = null
) : StatusBarWidget, StatusBarWidget.TextPresentation {

    private var statusBar: StatusBar? = null
    @Volatile private var text: String = "Llama …"
    @Volatile private var tooltip: String = "LLM 补全:初始化中"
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
    override fun getPresentation(type: StatusBarWidget.PlatformType): StatusBarWidget.WidgetPresentation = this

    override fun getText(): String = text
    override fun getTooltipText(): String = tooltip
    override fun getAlignment(): Float = java.awt.Component.CENTER_ALIGNMENT

    override fun getClickConsumer(): Consumer<MouseEvent> = Consumer { e ->
        if (project == null) return@Consumer
        val st = LlamaConnectionService.instance.status.value
        when (st.state) {
            ConnectionState.OFFLINE, ConnectionState.ERROR -> {
                // 重置熔断并立即重试探活。
                LlamaConnectionService.instance.resetCircuit()
                val cs = scope
                if (cs != null) cs.launch { LlamaConnectionService.instance.probe() }
            }
            else -> openSettings(project, e)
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

    companion object {
        internal fun openSettings(project: Project, e: MouseEvent) {
            com.intellij.openapi.options.ShowSettingsUtil.getInstance()
                .showSettingsDialog(project, com.llmidea.completion.config.CompletionConfigurable::class.java)
        }
    }
}
