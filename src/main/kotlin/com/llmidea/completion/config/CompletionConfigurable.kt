package com.llmidea.completion.config

import com.intellij.openapi.options.Configurable
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileChooser.FileChooserDialog
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.FormBuilder
import com.llmidea.completion.conn.LlamaConnectionService
import kotlinx.coroutines.runBlocking
import java.awt.FlowLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JOptionPane

/**
 * Settings → Tools → LLM Idea Completion 配置页。
 *
 * Configurable.isModified / apply 的职责:把 UI 字段值写回 CompletionSettings 单例,
 * 由 PersistentStateComponent 在项目关闭时持久化。
 */
class CompletionConfigurable : Configurable {

    private val settings get() = CompletionSettings.instance

    private lateinit var serverUrlField: JBTextField
    private lateinit var modelAliasField: JBTextField
    private lateinit var modelVariantCombo: ComboBox<String>
    private lateinit var temperatureField: JBTextField
    private lateinit var nPredictField: JBTextField
    private lateinit var debounceField: JBTextField
    private lateinit var autoTriggerCheck: JBCheckBox
    private lateinit var prefixField: JBTextField
    private lateinit var suffixField: JBTextField
    private lateinit var enabledCheck: JBCheckBox
    private lateinit var contextCharsField: JBTextField
    private lateinit var maxFileCharsField: JBTextField
    private lateinit var disabledLanguagesField: JBTextField
    private lateinit var completionModeCombo: ComboBox<String>
    private lateinit var maxNewLinesField: JBTextField
    private lateinit var includeMetadataCheck: JBCheckBox
    private lateinit var cachePromptCheck: JBCheckBox
    private lateinit var streamingCheck: JBCheckBox
    private lateinit var crossFileContextCombo: ComboBox<String>
    private lateinit var crossFileMaxCharsField: JBTextField
    private lateinit var startScriptField: JBTextField
    private lateinit var stopScriptField: JBTextField
    private lateinit var testConnectionButton: JButton
    private lateinit var testStatusLabel: JBLabel
    // 第五阶段:DeepSeek API 后端配置。
    private lateinit var backendCombo: ComboBox<String>
    private lateinit var apiKeyField: JPasswordField
    private lateinit var apiBaseUrlField: JBTextField
    private lateinit var apiModelField: JBTextField
    // Phase 1:RAG / Code Graph 配置。
    private lateinit var ragEnabledCheck: JBCheckBox
    private lateinit var ragMaxCharsField: JBTextField
    private lateinit var graphEnabledCheck: JBCheckBox
    private lateinit var graphMaxCharsField: JBTextField
    private lateinit var embeddingModelField: JBTextField
    private lateinit var autoIndexCheck: JBCheckBox
    private lateinit var reindexButton: JButton
    // Phase 1:Embedding server 配置。
    private lateinit var embeddingPortField: JBTextField
    private lateinit var autoStartEmbeddingCheck: JBCheckBox
    // Phase 2:多候选 + Ranker 配置。
    private lateinit var multiCandidateCheck: JBCheckBox
    private lateinit var numCandidatesField: JBTextField
    private lateinit var rankerCheck: JBCheckBox
    private lateinit var rankerByLogprobsCheck: JBCheckBox

    override fun getDisplayName(): String = "LLM 补全"

    override fun createComponent(): JComponent {
        serverUrlField = JBTextField(settings.serverUrl, 30)
        modelAliasField = JBTextField(settings.modelAlias, 20)
        modelVariantCombo = ComboBox(arrayOf("base", "instruct"))
        temperatureField = JBTextField(settings.temperature.toString(), 6)
        nPredictField = JBTextField(settings.nPredict.toString(), 6)
        debounceField = JBTextField(settings.debounceMs.toString(), 6)
        autoTriggerCheck = JBCheckBox("打字时自动触发补全", settings.autoTrigger)
        prefixField = JBTextField(settings.prefixChars.toString(), 6)
        suffixField = JBTextField(settings.suffixChars.toString(), 6)
        enabledCheck = JBCheckBox("启用 LLM 补全(总开关)", settings.enabled)
        contextCharsField = JBTextField(settings.contextChars.toString(), 8)
        maxFileCharsField = JBTextField(settings.maxFileChars.toString(), 10)
        disabledLanguagesField = JBTextField(settings.disabledLanguages, 20)
        completionModeCombo = ComboBox(arrayOf(
            CompletionSettings.SINGLE_LINE_MODE,
            CompletionSettings.MULTI_LINE_MODE
        )).apply {
            selectedItem = settings.completionMode
        }
        maxNewLinesField = JBTextField(settings.maxNewLines.toString(), 6)
        includeMetadataCheck = JBCheckBox("在 prompt 中加入文件元信息(文件名/语言)", settings.includeMetadata)
        cachePromptCheck = JBCheckBox(
            "启用 llama.cpp prompt 缓存(连续相似请求更快;多文件场景命中率低)",
            settings.cachePrompt
        )
        streamingCheck = JBCheckBox(
            "流式补全(逐 token 渐进展示,降低首字延迟;需重启触发生效)",
            settings.streaming
        )
        crossFileContextCombo = ComboBox(arrayOf(
            CompletionSettings.NONE_CROSS_FILE_MODE,
            CompletionSettings.IMPORTS_CROSS_FILE_MODE,
            CompletionSettings.SYMBOLS_CROSS_FILE_MODE
        )).apply {
            selectedItem = settings.crossFileContext
        }
        crossFileMaxCharsField = JBTextField(settings.crossFileMaxChars.toString(), 6)

        // 启停脚本:文件选择按钮
        startScriptField = JBTextField(settings.startScriptPath, 36)
        stopScriptField = JBTextField(settings.stopScriptPath, 36)
        val startBrowseButton = JButton("浏览…").apply {
            addActionListener { chooseScriptFile("选择启动脚本", startScriptField) }
        }
        val stopBrowseButton = JButton("浏览…").apply {
            addActionListener { chooseScriptFile("选择停止脚本", stopScriptField) }
        }
        val startPanel = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
            add(startScriptField)
            add(startBrowseButton)
        }
        val stopPanel = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
            add(stopScriptField)
            add(stopBrowseButton)
        }

        testStatusLabel = JBLabel(" ")
        testConnectionButton = JButton("测试连接").apply {
            addActionListener { runTestConnection() }
        }

        // 第五阶段:DeepSeek API 后端配置。
        backendCombo = ComboBox(arrayOf(
            CompletionSettings.LLAMA_CPP_BACKEND,
            CompletionSettings.DEEPSEEK_API_BACKEND
        )).apply {
            selectedItem = settings.backend
        }
        apiKeyField = JPasswordField(ApiKeyStore.instance.load() ?: "")
        apiBaseUrlField = JBTextField(settings.apiBaseUrl)
        apiModelField = JBTextField(settings.apiModel)

        // Phase 1:RAG / Code Graph 配置。
        ragEnabledCheck = JBCheckBox(
            "启用 RAG 代码索引(检索相关代码片段插入 prompt;需本地 llama.cpp embedding 模型)",
            settings.ragEnabled
        )
        ragMaxCharsField = JBTextField(settings.ragMaxChars.toString(), 6)
        graphEnabledCheck = JBCheckBox(
            "启用 Code Graph 代码知识图谱(AST 符号调用图;原生库未就绪时走正则退化)",
            settings.graphEnabled
        )
        graphMaxCharsField = JBTextField(settings.graphMaxChars.toString(), 6)
        embeddingModelField = JBTextField(settings.embeddingModel, 20)
        autoIndexCheck = JBCheckBox("项目打开时自动索引(后台遍历源文件生成 embedding)", settings.autoIndex)
        reindexButton = JButton("重建索引").apply {
            addActionListener { runReindex() }
        }
        embeddingPortField = JBTextField(settings.embeddingPort.toString(), 6)
        autoStartEmbeddingCheck = JBCheckBox(
            "自动启动内置 embedding server(插件内置 bge-small 模型,需系统 PATH 中有 llama-server)",
            settings.autoStartEmbedding
        )

        // Phase 2:多候选 + Ranker 配置。
        multiCandidateCheck = JBCheckBox(
            "启用多候选生成(每次补全生成 N 个候选,排序后取最优;自动关闭流式)",
            settings.multiCandidateEnabled
        )
        numCandidatesField = JBTextField(settings.numCandidates.toString(), 4)
        rankerCheck = JBCheckBox(
            "启用 Ranker 排序(对多候选用主模型 logprobs 或启发式评分排序)",
            settings.rankerEnabled
        )
        rankerByLogprobsCheck = JBCheckBox(
            "用 logprobs 评分(关闭则用启发式:suffix 重叠 + 长度 + 退化检测)",
            settings.rankerByLogprobs
        )

        val panel: JPanel = FormBuilder.createFormBuilder()
            .addComponent(enabledCheck)
            .addComponent(JBLabel("补全后端"))
            .addLabeledComponent("后端", backendCombo)
            // fill=true 让字段水平填满,不限于列数宽度,长 URL/key 可完整显示
            .addLabeledComponent("API Key", apiKeyField, true)
            .addLabeledComponent("API Base URL", apiBaseUrlField, true)
            .addLabeledComponent("API 模型", apiModelField, true)
            .addComponent(JBLabel("连接 llama.cpp server"))
            .addLabeledComponent("服务器地址", serverUrlField, true)
            .addLabeledComponent("模型别名", modelAliasField, true)
            .addLabeledComponent("模型变体", modelVariantCombo)
            .addLabeledComponent("", testConnectionButton)
            .addComponent(testStatusLabel)
            .addComponent(JBLabel("大模型启停脚本(可从状态栏一键启停)"))
            .addLabeledComponent("启动脚本", startPanel, true)
            .addLabeledComponent("停止脚本", stopPanel, true)
            .addComponent(JBLabel("生成参数(temperature / n_predict)"))
            .addLabeledComponent("温度", temperatureField, true)
            .addLabeledComponent("最大 token 数", nPredictField, true)
            .addComponent(JBLabel("触发行为"))
            .addLabeledComponent("防抖(毫秒)", debounceField, true)
            .addComponent(autoTriggerCheck)
            .addComponent(JBLabel("上下文预算(按字符计,非 token)"))
            .addLabeledComponent("前缀字符数", prefixField, true)
            .addLabeledComponent("后缀字符数", suffixField, true)
            .addLabeledComponent("上下文窗口(n_ctx)", contextCharsField, true)
            .addComponent(JBLabel("范围"))
            .addLabeledComponent("最大文件字符数", maxFileCharsField, true)
            .addLabeledComponent("禁用语言", disabledLanguagesField, true)
            .addComponent(JBLabel("补全模式"))
            .addLabeledComponent("补全模式", completionModeCombo)
            .addLabeledComponent("最大行数", maxNewLinesField, true)
            .addComponent(includeMetadataCheck)
            .addComponent(cachePromptCheck)
            .addComponent(streamingCheck)
            .addComponent(JBLabel("跨文件上下文(非本地 Server 会发送相关代码到服务端)"))
            .addLabeledComponent("跨文件模式", crossFileContextCombo)
            .addLabeledComponent("跨文件最大字符数", crossFileMaxCharsField, true)
            .addComponent(JBLabel("代码 RAG 索引(Phase 1)"))
            .addComponent(ragEnabledCheck)
            .addLabeledComponent("RAG 最大字符数", ragMaxCharsField, true)
            .addLabeledComponent("Embedding 模型名", embeddingModelField, true)
            .addComponent(autoStartEmbeddingCheck)
            .addLabeledComponent("Embedding 端口", embeddingPortField, true)
            .addComponent(autoIndexCheck)
            .addLabeledComponent("", reindexButton)
            .addComponent(JBLabel("代码知识图谱(Phase 1)"))
            .addComponent(graphEnabledCheck)
            .addLabeledComponent("Graph 最大字符数", graphMaxCharsField, true)
            .addComponent(JBLabel("多候选 + Ranker(Phase 2)"))
            .addComponent(multiCandidateCheck)
            .addLabeledComponent("候选数量(2-5)", numCandidatesField, true)
            .addComponent(rankerCheck)
            .addComponent(rankerByLogprobsCheck)
            .panel

        // 用 JScrollPane 包裹,让 Settings 对话框自动提供垂直滚动条。
        // 不写死高度,面板按内容自然展开。
        val scroll = JBScrollPane(panel)
        scroll.border = null
        scroll.verticalScrollBarPolicy = javax.swing.ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
        scroll.horizontalScrollBarPolicy = javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        return scroll
    }

    /**
     * 异步测试连接:不阻塞 EDT。先校验当前 URL,通过后再探活;
     * 期间按钮禁用,结果写入状态 label。失败区分"配置非法"和"服务器不可用"。
     */
    private fun runTestConnection() {
        val validated = try {
            CompletionSettingsValidator.validate(
                serverUrl = serverUrlField.text,
                temperature = temperatureField.text,
                nPredict = nPredictField.text,
                debounceMs = debounceField.text,
                prefixChars = prefixField.text,
                suffixChars = suffixField.text,
                contextChars = contextCharsField.text,
                maxFileChars = maxFileCharsField.text,
                disabledLanguages = disabledLanguagesField.text,
                completionMode = completionModeCombo.selectedItem as String,
                maxNewLines = maxNewLinesField.text,
                crossFileContext = crossFileContextCombo.selectedItem as String,
                crossFileMaxChars = crossFileMaxCharsField.text,
                startScriptPath = startScriptField.text,
                stopScriptPath = stopScriptField.text,
                backend = backendCombo.selectedItem as String,
                apiKey = String(apiKeyField.password),
                apiBaseUrl = apiBaseUrlField.text,
                apiModel = apiModelField.text,
                ragEnabled = ragEnabledCheck.isSelected,
                ragMaxChars = ragMaxCharsField.text,
                graphEnabled = graphEnabledCheck.isSelected,
                graphMaxChars = graphMaxCharsField.text,
                embeddingModel = embeddingModelField.text,
                autoIndex = autoIndexCheck.isSelected,
                embeddingPort = embeddingPortField.text,
                autoStartEmbedding = autoStartEmbeddingCheck.isSelected,
                multiCandidateEnabled = multiCandidateCheck.isSelected,
                numCandidates = numCandidatesField.text,
                rankerEnabled = rankerCheck.isSelected,
                rankerByLogprobs = rankerByLogprobsCheck.isSelected
            )
        } catch (e: com.intellij.openapi.options.ConfigurationException) {
            testStatusLabel.text = "配置非法:${e.message}"
            return
        }

        val testedUrl = if (validated.backend == CompletionSettings.DEEPSEEK_API_BACKEND) {
            validated.apiBaseUrl
        } else {
            validated.serverUrl
        }
        testConnectionButton.isEnabled = false
        testStatusLabel.text = "正在测试连接 $testedUrl …"

        val service = LlamaConnectionService.instance

        object : Task.Backgroundable(null, "测试 LLM 连接", true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                indicator.text = "正在连接 $testedUrl"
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
                    com.llmidea.completion.conn.ConnectionState.READY -> "已连接:$testedUrl"
                    com.llmidea.completion.conn.ConnectionState.OFFLINE ->
                        "无法连接:${status.lastReason}(服务器是否启动?)"
                    com.llmidea.completion.conn.ConnectionState.ERROR ->
                        "连接异常:${status.lastReason}"
                    else -> "未知状态:${status.lastReason}"
                }
                com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
                    testStatusLabel.text = label
                    testConnectionButton.isEnabled = true
                }
            }
        }.queue()
    }

    /**
     * 重建 RAG 索引:后台遍历项目源文件,生成 embedding 存入 SQLite。
     * 按钮触发,可取消,带进度指示。
     */
    private fun runReindex() {
        // 获取用户实际打开的项目(非 defaultProject,后者无真实源文件)
        val openProjects = com.intellij.openapi.project.ProjectManager.getInstance().openProjects
        if (openProjects.isEmpty()) {
            testStatusLabel.text = "没有打开的项目,无法索引"
            return
        }
        val project = if (openProjects.size == 1) {
            openProjects[0]
        } else {
            val choices = openProjects.map { "${it.name}  (${it.basePath ?: it.locationHash})" }
            val selected = JOptionPane.showInputDialog(
                null,
                "选择要重建索引的项目",
                "重建 RAG 代码索引",
                JOptionPane.QUESTION_MESSAGE,
                null,
                choices.toTypedArray(),
                choices.first()
            ) as? String ?: return
            openProjects[choices.indexOf(selected)]
        }
        val embeddingClient = com.llmidea.completion.rag.EmbeddingClient()
        val store = com.llmidea.completion.rag.EmbeddingStore.getInstance(project)

        reindexButton.isEnabled = false
        testStatusLabel.text = "正在索引 ${project.name} ..."
        var indexed = false
        object : Task.Backgroundable(project, "重建 RAG 代码索引", true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = false
                if (!LlamaConnectionService.instance.ensureEmbeddingServer()) return
                indexed = kotlinx.coroutines.runBlocking {
                    com.llmidea.completion.rag.CodeIndexer.indexProject(
                        project, indicator, embeddingClient, store
                    )
                }
            }

            override fun onFinished() {
                com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
                    reindexButton.isEnabled = true
                    testStatusLabel.text = if (indexed) {
                        "索引完成 (${project.name})"
                    } else {
                        "索引未执行:embedding 服务不可用或任务已取消"
                    }
                }
            }
        }.queue()
    }

    /**
     * 文件选择:把选中的脚本文件路径填入指定文本框。
     */
    private fun chooseScriptFile(title: String, field: JBTextField) {
        val descriptor = FileChooserDescriptorFactory.createSingleFileDescriptor()
            .withTitle(title)
            .withDescription("支持 .bat / .sh / .ps1")
        val result = com.intellij.openapi.fileChooser.FileChooser.chooseFile(descriptor, null, null)
        if (result != null) {
            val path = result.path
            if (path != null) {
                field.text = path
            }
        }
    }

    override fun isModified(): Boolean {
        return serverUrlField.text != settings.serverUrl ||
                modelAliasField.text != settings.modelAlias ||
                modelVariantCombo.selectedItem != settings.modelVariant ||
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
                completionModeCombo.selectedItem != settings.completionMode ||
                maxNewLinesField.text.toIntOrNull() != settings.maxNewLines ||
                includeMetadataCheck.isSelected != settings.includeMetadata ||
                cachePromptCheck.isSelected != settings.cachePrompt ||
                streamingCheck.isSelected != settings.streaming ||
                crossFileContextCombo.selectedItem != settings.crossFileContext ||
                crossFileMaxCharsField.text.toIntOrNull() != settings.crossFileMaxChars ||
                startScriptField.text.trim() != settings.startScriptPath ||
                stopScriptField.text.trim() != settings.stopScriptPath ||
                backendCombo.selectedItem != settings.backend ||
                String(apiKeyField.password) != (ApiKeyStore.instance.load() ?: "") ||
                apiBaseUrlField.text.trim() != settings.apiBaseUrl ||
                apiModelField.text.trim() != settings.apiModel ||
                ragEnabledCheck.isSelected != settings.ragEnabled ||
                ragMaxCharsField.text.toIntOrNull() != settings.ragMaxChars ||
                graphEnabledCheck.isSelected != settings.graphEnabled ||
                graphMaxCharsField.text.toIntOrNull() != settings.graphMaxChars ||
                embeddingModelField.text.trim() != settings.embeddingModel ||
                autoIndexCheck.isSelected != settings.autoIndex ||
                embeddingPortField.text.toIntOrNull() != settings.embeddingPort ||
                autoStartEmbeddingCheck.isSelected != settings.autoStartEmbedding ||
                multiCandidateCheck.isSelected != settings.multiCandidateEnabled ||
                numCandidatesField.text.toIntOrNull() != settings.numCandidates ||
                rankerCheck.isSelected != settings.rankerEnabled ||
                rankerByLogprobsCheck.isSelected != settings.rankerByLogprobs
    }

    override fun apply() {
        // 先全部解析 + 校验,通过后再统一写回,避免非法输入导致半提交状态。
        val validated = CompletionSettingsValidator.validate(
            serverUrl = serverUrlField.text,
            temperature = temperatureField.text,
            nPredict = nPredictField.text,
            debounceMs = debounceField.text,
            prefixChars = prefixField.text,
            suffixChars = suffixField.text,
            contextChars = contextCharsField.text,
            maxFileChars = maxFileCharsField.text,
            disabledLanguages = disabledLanguagesField.text,
            completionMode = completionModeCombo.selectedItem as String,
            maxNewLines = maxNewLinesField.text,
            crossFileContext = crossFileContextCombo.selectedItem as String,
            crossFileMaxChars = crossFileMaxCharsField.text,
            startScriptPath = startScriptField.text,
            stopScriptPath = stopScriptField.text,
            backend = backendCombo.selectedItem as String,
            apiKey = String(apiKeyField.password),
            apiBaseUrl = apiBaseUrlField.text,
            apiModel = apiModelField.text,
            ragEnabled = ragEnabledCheck.isSelected,
            ragMaxChars = ragMaxCharsField.text,
            graphEnabled = graphEnabledCheck.isSelected,
            graphMaxChars = graphMaxCharsField.text,
            embeddingModel = embeddingModelField.text,
            autoIndex = autoIndexCheck.isSelected,
            embeddingPort = embeddingPortField.text,
            autoStartEmbedding = autoStartEmbeddingCheck.isSelected,
            multiCandidateEnabled = multiCandidateCheck.isSelected,
            numCandidates = numCandidatesField.text,
            rankerEnabled = rankerCheck.isSelected,
            rankerByLogprobs = rankerByLogprobsCheck.isSelected
        )

        // PasswordSafe 写入可能失败，必须在修改普通设置前完成。
        ApiKeyStore.instance.save(validated.apiKey)
        val previousEmbeddingPort = settings.embeddingPort

        // modelAlias / modelVariant 仅用于显示,trim 后直接写回。
        settings.modelAlias = modelAliasField.text.trim()
        settings.modelVariant = modelVariantCombo.selectedItem as String

        settings.serverUrl = validated.serverUrl
        settings.temperature = validated.temperature
        settings.nPredict = validated.nPredict
        settings.debounceMs = validated.debounceMs
        settings.prefixChars = validated.prefixChars
        settings.suffixChars = validated.suffixChars
        settings.contextChars = validated.contextChars
        settings.maxFileChars = validated.maxFileChars
        settings.disabledLanguages = validated.disabledLanguages
        settings.completionMode = validated.completionMode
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

        // 第五阶段:后端配置。API key 走 PasswordSafe(不进 XML)。
        settings.backend = validated.backend
        settings.apiBaseUrl = validated.apiBaseUrl
        settings.apiModel = validated.apiModel

        // Phase 1:RAG / Graph 配置。
        settings.ragEnabled = validated.ragEnabled
        settings.ragMaxChars = validated.ragMaxChars
        settings.graphEnabled = validated.graphEnabled
        settings.graphMaxChars = validated.graphMaxChars
        settings.embeddingModel = validated.embeddingModel
        settings.autoIndex = validated.autoIndex
        settings.embeddingPort = validated.embeddingPort
        settings.autoStartEmbedding = validated.autoStartEmbedding
        if (previousEmbeddingPort != validated.embeddingPort) {
            com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread {
                com.llmidea.completion.rag.EmbeddingServerRunner.instance.stop()
            }
        }

        // Phase 2:多候选 + Ranker 配置。
        settings.multiCandidateEnabled = validated.multiCandidateEnabled
        settings.numCandidates = validated.numCandidates
        settings.rankerEnabled = validated.rankerEnabled
        settings.rankerByLogprobs = validated.rankerByLogprobs

        // 配置变更(Server URL 等)后,旧连接状态与熔断可能已失效:重置并在后台重试探活。
        val service = LlamaConnectionService.instance
        service.resetCircuit()
        object : Task.Backgroundable(null, "刷新 llama.cpp 连接", true) {
            override fun run(indicator: ProgressIndicator) {
                runBlocking { service.probe() }
            }
        }.queue()
    }

    override fun reset() {
        serverUrlField.text = settings.serverUrl
        modelAliasField.text = settings.modelAlias
        modelVariantCombo.selectedItem = settings.modelVariant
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
        completionModeCombo.selectedItem = settings.completionMode
        maxNewLinesField.text = settings.maxNewLines.toString()
        includeMetadataCheck.isSelected = settings.includeMetadata
        cachePromptCheck.isSelected = settings.cachePrompt
        streamingCheck.isSelected = settings.streaming
        crossFileContextCombo.selectedItem = settings.crossFileContext
        crossFileMaxCharsField.text = settings.crossFileMaxChars.toString()
        startScriptField.text = settings.startScriptPath
        stopScriptField.text = settings.stopScriptPath
        backendCombo.selectedItem = settings.backend
        apiKeyField.text = ApiKeyStore.instance.load() ?: ""
        apiBaseUrlField.text = settings.apiBaseUrl
        apiModelField.text = settings.apiModel
        ragEnabledCheck.isSelected = settings.ragEnabled
        ragMaxCharsField.text = settings.ragMaxChars.toString()
        graphEnabledCheck.isSelected = settings.graphEnabled
        graphMaxCharsField.text = settings.graphMaxChars.toString()
        embeddingModelField.text = settings.embeddingModel
        autoIndexCheck.isSelected = settings.autoIndex
        embeddingPortField.text = settings.embeddingPort.toString()
        autoStartEmbeddingCheck.isSelected = settings.autoStartEmbedding
        multiCandidateCheck.isSelected = settings.multiCandidateEnabled
        numCandidatesField.text = settings.numCandidates.toString()
        rankerCheck.isSelected = settings.rankerEnabled
        rankerByLogprobsCheck.isSelected = settings.rankerByLogprobs
    }
}
