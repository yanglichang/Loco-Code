package com.llmidea.completion.config

import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.llmidea.completion.conn.ConnectionState
import com.llmidea.completion.conn.LlamaConnectionService
import kotlinx.coroutines.runBlocking
import java.awt.FlowLayout
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.ScrollPaneConstants

/**
 * Settings → Tools → LLM Idea Completion。
 *
 * 普通页面只展示用户目标；连接细节放在高级设置，生成预算和 RAG/Graph/Embedding
 * 等实现参数只在开发者参数中展示。底层仍使用原有字段，兼容已有配置文件。
 */
class CompletionConfigurable : Configurable {

    private val settings get() = CompletionSettings.instance

    // 常用设置。
    private lateinit var enabledCheck: JBCheckBox
    private lateinit var backendCombo: ComboBox<String>
    private lateinit var apiKeyField: JPasswordField
    private lateinit var autoTriggerCheck: JBCheckBox
    private lateinit var responseProfileCombo: ComboBox<String>
    private lateinit var projectContextCheck: JBCheckBox
    private lateinit var projectContextHint: JBLabel
    private lateinit var projectCacheButton: JButton
    private lateinit var projectCacheStatusLabel: JBLabel
    private lateinit var testConnectionButton: JButton
    private lateinit var testStatusLabel: JBLabel

    // 高级连接设置。
    private lateinit var serverUrlField: JBTextField
    private lateinit var apiBaseUrlField: JBTextField
    private lateinit var apiModelField: JBTextField
    private lateinit var startScriptField: JBTextField
    private lateinit var stopScriptField: JBTextField
    private lateinit var disabledLanguagesField: JBTextField

    // 开发者参数。默认不可见。
    private lateinit var temperatureField: JBTextField
    private lateinit var nPredictField: JBTextField
    private lateinit var debounceField: JBTextField
    private lateinit var prefixField: JBTextField
    private lateinit var suffixField: JBTextField
    private lateinit var contextCharsField: JBTextField
    private lateinit var maxFileCharsField: JBTextField
    private lateinit var maxNewLinesField: JBTextField
    private lateinit var completionStrategyCombo: ComboBox<String>
    private lateinit var includeMetadataCheck: JBCheckBox
    private lateinit var cachePromptCheck: JBCheckBox
    private lateinit var streamingCheck: JBCheckBox
    private lateinit var crossFileContextCombo: ComboBox<String>
    private lateinit var crossFileMaxCharsField: JBTextField
    private lateinit var ragMaxCharsField: JBTextField
    private lateinit var graphMaxCharsField: JBTextField
    private lateinit var embeddingModelField: JBTextField
    private lateinit var embeddingPortField: JBTextField

    // 分层容器。
    private lateinit var localBasicPanel: JPanel
    private lateinit var apiKeyPanel: JPanel
    private lateinit var localAdvancedPanel: JPanel
    private lateinit var apiAdvancedPanel: JPanel
    private lateinit var advancedPanel: JPanel
    private lateinit var developerPanel: JPanel
    private lateinit var diagnosticsPanel: JPanel

    override fun getDisplayName(): String = "LLM 补全"

    override fun createComponent(): JComponent {
        initializeFields()

        val startPanel = scriptPickerPanel("选择启动脚本", startScriptField)
        val stopPanel = scriptPickerPanel("选择停止脚本", stopScriptField)

        localBasicPanel = FormBuilder.createFormBuilder()
            .addComponent(JBLabel("本地补全服务将自动连接；自定义地址和启停方式在高级设置中。"))
            .panel
        apiKeyPanel = FormBuilder.createFormBuilder()
            .addLabeledComponent("API Key", apiKeyField, true)
            .panel

        val basicPanel = FormBuilder.createFormBuilder()
            .addComponent(enabledCheck)
            .addComponent(JBLabel("常用设置"))
            .addLabeledComponent("补全来源", backendCombo)
            .addComponent(localBasicPanel)
            .addComponent(apiKeyPanel)
            .addLabeledComponent("", testConnectionButton)
            .addComponent(testStatusLabel)
            .addComponent(autoTriggerCheck)
            .addLabeledComponent("响应偏好", responseProfileCombo)
            .addComponent(projectContextCheck)
            .addComponent(projectContextHint)
            .addLabeledComponent("", projectCacheButton)
            .addComponent(projectCacheStatusLabel)
            .panel

        localAdvancedPanel = FormBuilder.createFormBuilder()
            .addComponent(JBLabel("自定义本地服务"))
            .addLabeledComponent("服务地址", serverUrlField, true)
            .addLabeledComponent("启动脚本", startPanel, true)
            .addLabeledComponent("停止脚本", stopPanel, true)
            .panel
        apiAdvancedPanel = FormBuilder.createFormBuilder()
            .addComponent(JBLabel("自定义 API 端点"))
            .addLabeledComponent("API Base URL", apiBaseUrlField, true)
            .addLabeledComponent("API 模型", apiModelField, true)
            .panel

        developerPanel = buildDeveloperPanel().apply { isVisible = false }
        val developerToggle = JBCheckBox("显示开发者参数", false).apply {
            toolTipText = "生成预算、上下文和项目索引底层参数"
            addActionListener {
                developerPanel.isVisible = isSelected
                refreshLayout(developerPanel)
            }
        }

        advancedPanel = FormBuilder.createFormBuilder()
            .addComponent(localAdvancedPanel)
            .addComponent(apiAdvancedPanel)
            .addLabeledComponent("禁用语言", disabledLanguagesField, true)
            .addComponent(developerToggle)
            .addComponent(developerPanel)
            .panel
            .apply { isVisible = false }

        val advancedToggle = JBCheckBox("显示高级设置", false).apply {
            addActionListener {
                advancedPanel.isVisible = isSelected
                refreshLayout(advancedPanel)
            }
        }

        diagnosticsPanel = FormBuilder.createFormBuilder()
            .addComponent(JBLabel("补全调用详情记录在 IDE 日志中，不包含代码正文和 API Key。"))
            .panel
            .apply { isVisible = false }
        val diagnosticsToggle = JBCheckBox("诊断与修复", false).apply {
            addActionListener {
                diagnosticsPanel.isVisible = isSelected
                refreshLayout(diagnosticsPanel)
            }
        }

        val root = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(basicPanel)
            add(advancedToggle)
            add(advancedPanel)
            add(diagnosticsToggle)
            add(diagnosticsPanel)
        }

        backendCombo.addActionListener { updateBackendVisibility() }
        responseProfileCombo.addActionListener { applySelectedResponseProfile() }
        updateBackendVisibility()

        return JBScrollPane(root).apply {
            border = null
            verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        }
    }

    private fun initializeFields() {
        enabledCheck = JBCheckBox("启用代码补全", settings.enabled)
        backendCombo = ComboBox(arrayOf(SettingsUiLabels.LOCAL_BACKEND, SettingsUiLabels.DEEPSEEK_BACKEND)).apply {
            selectedItem = SettingsUiLabels.backendLabel(settings.backend)
        }
        apiKeyField = JPasswordField(ApiKeyStore.instance.load() ?: "")
        autoTriggerCheck = JBCheckBox("打字时自动补全", settings.autoTrigger)
        responseProfileCombo = ComboBox(ResponseProfile.entries.map { it.displayName }.toTypedArray()).apply {
            selectedItem = ResponseProfile.infer(settings).displayName
        }
        projectContextCheck = JBCheckBox("使用项目上下文（推荐）", currentProjectContextEnabled())
        projectContextHint = JBLabel("自动理解当前项目中的相关代码。")
        projectCacheStatusLabel = JBLabel("构建后将自动增量更新。")
        projectCacheButton = JButton("构建项目缓存").apply {
            addActionListener { runBuildProjectCache(this) }
        }

        serverUrlField = JBTextField(settings.serverUrl, 30)
        apiBaseUrlField = JBTextField(settings.apiBaseUrl)
        apiModelField = JBTextField(settings.apiModel)
        startScriptField = JBTextField(settings.startScriptPath, 36)
        stopScriptField = JBTextField(settings.stopScriptPath, 36)
        disabledLanguagesField = JBTextField(settings.disabledLanguages, 20)

        temperatureField = JBTextField(settings.temperature.toString(), 6)
        nPredictField = JBTextField(settings.nPredict.toString(), 6)
        debounceField = JBTextField(settings.debounceMs.toString(), 6)
        prefixField = JBTextField(settings.prefixChars.toString(), 6)
        suffixField = JBTextField(settings.suffixChars.toString(), 6)
        contextCharsField = JBTextField(settings.contextChars.toString(), 8)
        maxFileCharsField = JBTextField(settings.maxFileChars.toString(), 10)
        maxNewLinesField = JBTextField(settings.maxNewLines.toString(), 6)
        completionStrategyCombo = ComboBox(
            arrayOf(
                SettingsUiLabels.SMART_STRATEGY,
                SettingsUiLabels.FORCE_SINGLE_LINE,
                SettingsUiLabels.FORCE_MULTI_LINE
            )
        ).apply {
            selectedItem = SettingsUiLabels.completionStrategyLabel(settings.completionStrategy)
        }
        includeMetadataCheck = JBCheckBox("加入文件名和语言信息", settings.includeMetadata)
        cachePromptCheck = JBCheckBox("加速连续补全（推荐）", settings.cachePrompt).apply {
            toolTipText = "本地模型复用已经处理过的相似代码上下文，降低连续补全的首字延迟"
        }
        streamingCheck = JBCheckBox("启用流式输出", settings.streaming)
        crossFileContextCombo = ComboBox(
            arrayOf(
                CompletionSettings.NONE_CROSS_FILE_MODE,
                CompletionSettings.IMPORTS_CROSS_FILE_MODE
            )
        ).apply {
            selectedItem = settings.crossFileContext
        }
        crossFileMaxCharsField = JBTextField(settings.crossFileMaxChars.toString(), 6)
        ragMaxCharsField = JBTextField(settings.ragMaxChars.toString(), 6)
        graphMaxCharsField = JBTextField(settings.graphMaxChars.toString(), 6)
        embeddingModelField = JBTextField(settings.embeddingModel, 20)
        embeddingPortField = JBTextField(settings.embeddingPort.toString(), 6)

        testStatusLabel = JBLabel(" ")
        testConnectionButton = JButton("测试连接").apply {
            addActionListener { runTestConnection() }
        }
    }

    private fun buildDeveloperPanel(): JPanel =
        FormBuilder.createFormBuilder()
            .addComponent(JBLabel("生成参数"))
            .addLabeledComponent("补全范围策略", completionStrategyCombo)
            .addLabeledComponent("Temperature", temperatureField, true)
            .addLabeledComponent("最大 Token 数", nPredictField, true)
            .addLabeledComponent("防抖（毫秒）", debounceField, true)
            .addComponent(JBLabel("上下文预算"))
            .addLabeledComponent("Prefix 字符数", prefixField, true)
            .addLabeledComponent("Suffix 字符数", suffixField, true)
            .addLabeledComponent("上下文窗口", contextCharsField, true)
            .addLabeledComponent("最大文件字符数", maxFileCharsField, true)
            .addLabeledComponent("最大补全行数", maxNewLinesField, true)
            .addComponent(includeMetadataCheck)
            .addComponent(cachePromptCheck)
            .addComponent(streamingCheck)
            .addComponent(JBLabel("跨文件上下文"))
            .addLabeledComponent("模式", crossFileContextCombo)
            .addLabeledComponent("最大字符数", crossFileMaxCharsField, true)
            .addComponent(JBLabel("项目理解内部参数"))
            .addLabeledComponent("RAG 最大字符数", ragMaxCharsField, true)
            .addLabeledComponent("Graph 最大字符数", graphMaxCharsField, true)
            .addLabeledComponent("Embedding 模型", embeddingModelField, true)
            .addLabeledComponent("Embedding 端口", embeddingPortField, true)
            .panel

    private fun scriptPickerPanel(title: String, field: JBTextField): JPanel {
        val browseButton = JButton("浏览…").apply {
            addActionListener { chooseScriptFile(title, field) }
        }
        return JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
            add(field)
            add(browseButton)
        }
    }

    private fun updateBackendVisibility() {
        if (!::localBasicPanel.isInitialized) return
        val local = selectedBackend() == CompletionSettings.LLAMA_CPP_BACKEND
        localBasicPanel.isVisible = local
        apiKeyPanel.isVisible = !local
        localAdvancedPanel.isVisible = local
        apiAdvancedPanel.isVisible = !local
        cachePromptCheck.isEnabled = local
        projectContextCheck.text = if (local) {
            "使用项目上下文（推荐）"
        } else {
            "使用项目上下文（会向远程服务发送相关代码片段）"
        }
        projectContextHint.text = if (local) {
            "自动理解当前项目中的相关代码。"
        } else {
            "关闭后只发送当前文件光标附近的代码。"
        }
        refreshLayout(localBasicPanel)
    }

    private fun applySelectedResponseProfile() {
        if (!::temperatureField.isInitialized) return
        val profile = ResponseProfile.fromDisplayName(responseProfileCombo.selectedItem as? String)
        if (profile == ResponseProfile.CUSTOM) return
        temperatureField.text = profile.temperature.toString()
        nPredictField.text = profile.nPredict.toString()
        debounceField.text = profile.debounceMs.toString()
        prefixField.text = profile.prefixChars.toString()
        suffixField.text = profile.suffixChars.toString()
        contextCharsField.text = profile.contextChars.toString()
        maxNewLinesField.text = profile.maxNewLines.toString()
    }

    private fun refreshLayout(component: JComponent) {
        component.revalidate()
        component.repaint()
        component.parent?.revalidate()
    }

    private fun selectedBackend(): String =
        SettingsUiLabels.backendValue(backendCombo.selectedItem as? String)

    private fun selectedCompletionStrategy(): String =
        SettingsUiLabels.completionStrategyValue(completionStrategyCombo.selectedItem as? String)

    private fun currentProjectContextEnabled(): Boolean =
        settings.ragEnabled || settings.graphEnabled

    /**
     * 只有用户实际切换“项目上下文”时才合并旧版细分开关，避免只是修改连接地址
     * 就覆盖已有的专家配置。
     */
    private fun effectiveProjectContext(): EffectiveProjectContext {
        val enabled = projectContextCheck.isSelected
        if (enabled == currentProjectContextEnabled()) {
            return EffectiveProjectContext(
                settings.ragEnabled,
                settings.graphEnabled,
                settings.autoIndex,
                settings.autoStartEmbedding,
                crossFileContextCombo.selectedItem as String
            )
        }
        val profile = projectContextProfile(enabled)
        return EffectiveProjectContext(
            profile.ragEnabled,
            profile.graphEnabled,
            profile.autoIndex,
            profile.autoStartEmbedding,
            profile.crossFileContext
        )
    }

    private fun validateCurrentUi(): ValidatedSettings {
        val projectContext = effectiveProjectContext()
        return CompletionSettingsValidator.validate(
            serverUrl = serverUrlField.text,
            temperature = temperatureField.text,
            nPredict = nPredictField.text,
            debounceMs = debounceField.text,
            prefixChars = prefixField.text,
            suffixChars = suffixField.text,
            contextChars = contextCharsField.text,
            maxFileChars = maxFileCharsField.text,
            disabledLanguages = disabledLanguagesField.text,
            completionStrategy = selectedCompletionStrategy(),
            maxNewLines = maxNewLinesField.text,
            crossFileContext = projectContext.crossFileContext,
            crossFileMaxChars = crossFileMaxCharsField.text,
            startScriptPath = startScriptField.text,
            stopScriptPath = stopScriptField.text,
            backend = selectedBackend(),
            apiKey = String(apiKeyField.password),
            apiBaseUrl = apiBaseUrlField.text,
            apiModel = apiModelField.text,
            ragEnabled = projectContext.ragEnabled,
            ragMaxChars = ragMaxCharsField.text,
            graphEnabled = projectContext.graphEnabled,
            graphMaxChars = graphMaxCharsField.text,
            embeddingModel = embeddingModelField.text,
            autoIndex = projectContext.autoIndex,
            embeddingPort = embeddingPortField.text,
            autoStartEmbedding = projectContext.autoStartEmbedding
        )
    }

    private fun runTestConnection() {
        val validated = try {
            validateCurrentUi()
        } catch (e: ConfigurationException) {
            testStatusLabel.text = "配置有误：${e.localizedMessage ?: "未知错误"}"
            return
        }

        testConnectionButton.isEnabled = false
        testStatusLabel.text = "正在测试连接…"
        val service = LlamaConnectionService.instance
        object : Task.Backgroundable(null, "测试 LLM 连接", true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                val status = runBlocking {
                    service.probe(
                        backend = validated.backend,
                        serverUrl = validated.serverUrl,
                        apiKey = validated.apiKey,
                        apiBaseUrl = validated.apiBaseUrl,
                        updateStatus = false
                    )
                }
                val label = when (status.state) {
                    ConnectionState.READY -> "连接正常"
                    ConnectionState.OFFLINE -> "无法连接：${status.lastReason}"
                    ConnectionState.ERROR -> "连接异常：${status.lastReason}"
                    else -> "暂时无法确认连接状态"
                }
                com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
                    testStatusLabel.text = label
                    testConnectionButton.isEnabled = true
                }
            }
        }.queue()
    }

    private fun runBuildProjectCache(button: JButton) {
        val openProjects = com.intellij.openapi.project.ProjectManager.getInstance().openProjects
        if (openProjects.isEmpty()) {
            projectCacheStatusLabel.text = "没有打开的项目"
            return
        }
        val project = if (openProjects.size == 1) {
            openProjects[0]
        } else {
            val choices = openProjects.map { "${it.name}  (${it.basePath ?: it.locationHash})" }
            val selected = JOptionPane.showInputDialog(
                null,
                "选择需要构建缓存的项目",
                "构建项目缓存",
                JOptionPane.QUESTION_MESSAGE,
                null,
                choices.toTypedArray(),
                choices.first()
            ) as? String ?: return
            openProjects[choices.indexOf(selected)]
        }

        button.isEnabled = false
        projectCacheStatusLabel.text = "正在构建 ${project.name} 的项目缓存…"
        var indexed = false
        object : Task.Backgroundable(project, "构建项目缓存", true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = false
                indexed = runBlocking {
                    com.llmidea.completion.rag.RagProjectIndexService
                        .getInstance(project)
                        .rebuildNow(includeEmbeddings = true)
                }
            }

            override fun onFinished() {
                com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
                    button.isEnabled = true
                    val status = com.llmidea.completion.rag.RagProjectIndexService
                        .getInstance(project).status.value
                    projectCacheStatusLabel.text = if (indexed) {
                        "缓存完成：${status.graphFileCount} 个文件，${status.chunkCount} 个代码块，" +
                            "${status.symbolCount} 个符号，${status.edgeCount} 条关系"
                    } else {
                        "部分完成：${status.graphFileCount} 个图谱文件；语义缓存可稍后重试"
                    }
                    button.text = "重建项目缓存"
                }
            }
        }.queue()
    }

    private fun chooseScriptFile(title: String, field: JBTextField) {
        val descriptor = FileChooserDescriptorFactory.createSingleFileDescriptor()
            .withTitle(title)
            .withDescription("支持 .bat / .cmd / .sh / .ps1")
        val result = com.intellij.openapi.fileChooser.FileChooser.chooseFile(descriptor, null, null)
        if (result != null) {
            field.text = result.path
        }
    }

    override fun isModified(): Boolean {
        return serverUrlField.text != settings.serverUrl ||
            temperatureField.text.toDoubleOrNull() != settings.temperature ||
            nPredictField.text.toIntOrNull() != settings.nPredict ||
            debounceField.text.toIntOrNull() != settings.debounceMs ||
            autoTriggerCheck.isSelected != settings.autoTrigger ||
            enabledCheck.isSelected != settings.enabled ||
            prefixField.text.toIntOrNull() != settings.prefixChars ||
            suffixField.text.toIntOrNull() != settings.suffixChars ||
            contextCharsField.text.toIntOrNull() != settings.contextChars ||
            maxFileCharsField.text.toIntOrNull() != settings.maxFileChars ||
            disabledLanguagesField.text.trim() != settings.disabledLanguages ||
            selectedCompletionStrategy() != settings.completionStrategy ||
            maxNewLinesField.text.toIntOrNull() != settings.maxNewLines ||
            includeMetadataCheck.isSelected != settings.includeMetadata ||
            cachePromptCheck.isSelected != settings.cachePrompt ||
            streamingCheck.isSelected != settings.streaming ||
            crossFileContextCombo.selectedItem != settings.crossFileContext ||
            crossFileMaxCharsField.text.toIntOrNull() != settings.crossFileMaxChars ||
            startScriptField.text.trim() != settings.startScriptPath ||
            stopScriptField.text.trim() != settings.stopScriptPath ||
            selectedBackend() != settings.backend ||
            String(apiKeyField.password) != (ApiKeyStore.instance.load() ?: "") ||
            apiBaseUrlField.text.trim() != settings.apiBaseUrl ||
            apiModelField.text.trim() != settings.apiModel ||
            projectContextCheck.isSelected != currentProjectContextEnabled() ||
            ragMaxCharsField.text.toIntOrNull() != settings.ragMaxChars ||
            graphMaxCharsField.text.toIntOrNull() != settings.graphMaxChars ||
            embeddingModelField.text.trim() != settings.embeddingModel ||
            embeddingPortField.text.toIntOrNull() != settings.embeddingPort
    }

    override fun apply() {
        val validated = validateCurrentUi()
        ApiKeyStore.instance.save(validated.apiKey)
        val previousEmbeddingPort = settings.embeddingPort

        settings.serverUrl = validated.serverUrl
        settings.temperature = validated.temperature
        settings.nPredict = validated.nPredict
        settings.debounceMs = validated.debounceMs
        settings.prefixChars = validated.prefixChars
        settings.suffixChars = validated.suffixChars
        settings.contextChars = validated.contextChars
        settings.maxFileChars = validated.maxFileChars
        settings.disabledLanguages = validated.disabledLanguages
        settings.completionStrategy = validated.completionStrategy
        settings.maxNewLines = validated.maxNewLines
        settings.startScriptPath = validated.startScriptPath
        settings.stopScriptPath = validated.stopScriptPath
        settings.autoTrigger = autoTriggerCheck.isSelected
        settings.enabled = enabledCheck.isSelected
        settings.includeMetadata = includeMetadataCheck.isSelected
        settings.cachePrompt = cachePromptCheck.isSelected
        settings.streaming = streamingCheck.isSelected
        settings.crossFileContext = validated.crossFileContext
        settings.crossFileMaxChars = validated.crossFileMaxChars
        settings.backend = validated.backend
        settings.apiBaseUrl = validated.apiBaseUrl
        settings.apiModel = validated.apiModel
        settings.ragEnabled = validated.ragEnabled
        settings.ragMaxChars = validated.ragMaxChars
        settings.graphEnabled = validated.graphEnabled
        settings.graphMaxChars = validated.graphMaxChars
        settings.embeddingModel = validated.embeddingModel
        settings.autoIndex = validated.autoIndex
        settings.embeddingPort = validated.embeddingPort
        settings.autoStartEmbedding = validated.autoStartEmbedding

        reset()

        if (previousEmbeddingPort != validated.embeddingPort) {
            com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread {
                com.llmidea.completion.rag.EmbeddingServerRunner.instance.stop()
            }
        }
        if (settings.ragEnabled || settings.graphEnabled) {
            com.intellij.openapi.project.ProjectManager.getInstance().openProjects.forEach { project ->
                com.llmidea.completion.rag.RagProjectIndexService.getInstance(project).refreshSettings()
            }
        }

        val service = LlamaConnectionService.instance
        service.resetCircuit()
        object : Task.Backgroundable(null, "刷新补全服务连接", true) {
            override fun run(indicator: ProgressIndicator) {
                runBlocking { service.probe() }
            }
        }.queue()
    }

    override fun reset() {
        serverUrlField.text = settings.serverUrl
        temperatureField.text = settings.temperature.toString()
        nPredictField.text = settings.nPredict.toString()
        debounceField.text = settings.debounceMs.toString()
        autoTriggerCheck.isSelected = settings.autoTrigger
        enabledCheck.isSelected = settings.enabled
        prefixField.text = settings.prefixChars.toString()
        suffixField.text = settings.suffixChars.toString()
        contextCharsField.text = settings.contextChars.toString()
        maxFileCharsField.text = settings.maxFileChars.toString()
        disabledLanguagesField.text = settings.disabledLanguages
        completionStrategyCombo.selectedItem =
            SettingsUiLabels.completionStrategyLabel(settings.completionStrategy)
        maxNewLinesField.text = settings.maxNewLines.toString()
        includeMetadataCheck.isSelected = settings.includeMetadata
        cachePromptCheck.isSelected = settings.cachePrompt
        streamingCheck.isSelected = settings.streaming
        crossFileContextCombo.selectedItem = settings.crossFileContext
        crossFileMaxCharsField.text = settings.crossFileMaxChars.toString()
        startScriptField.text = settings.startScriptPath
        stopScriptField.text = settings.stopScriptPath
        backendCombo.selectedItem = SettingsUiLabels.backendLabel(settings.backend)
        apiKeyField.text = ApiKeyStore.instance.load() ?: ""
        apiBaseUrlField.text = settings.apiBaseUrl
        apiModelField.text = settings.apiModel
        projectContextCheck.isSelected = currentProjectContextEnabled()
        ragMaxCharsField.text = settings.ragMaxChars.toString()
        graphMaxCharsField.text = settings.graphMaxChars.toString()
        embeddingModelField.text = settings.embeddingModel
        embeddingPortField.text = settings.embeddingPort.toString()
        responseProfileCombo.selectedItem = ResponseProfile.infer(settings).displayName
        updateBackendVisibility()
    }

    private data class EffectiveProjectContext(
        val ragEnabled: Boolean,
        val graphEnabled: Boolean,
        val autoIndex: Boolean,
        val autoStartEmbedding: Boolean,
        val crossFileContext: String
    )
}
