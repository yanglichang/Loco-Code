package com.llmidea.completion.config

import com.intellij.openapi.options.Configurable
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.FormBuilder
import com.llmidea.completion.conn.LlamaConnectionService
import kotlinx.coroutines.runBlocking
import java.awt.Dimension
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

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
    private lateinit var testConnectionButton: JButton
    private lateinit var testStatusLabel: JBLabel

    override fun getDisplayName(): String = "LLM Idea Completion"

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

        testStatusLabel = JBLabel(" ")
        testConnectionButton = JButton("测试连接").apply {
            addActionListener { runTestConnection() }
        }

        val panel: JPanel = FormBuilder.createFormBuilder()
            .addComponent(enabledCheck)
            .addComponent(JBLabel("连接 llama.cpp server"))
            .addLabeledComponent("Server URL", serverUrlField)
            .addLabeledComponent("Model alias", modelAliasField)
            .addLabeledComponent("Model variant", modelVariantCombo)
            .addLabeledComponent("", testConnectionButton)
            .addComponent(testStatusLabel)
            .addComponent(JBLabel("生成参数(temperature/n_predict)"))
            .addLabeledComponent("Temperature", temperatureField)
            .addLabeledComponent("n_predict", nPredictField)
            .addComponent(JBLabel("触发行为"))
            .addLabeledComponent("Debounce (ms)", debounceField)
            .addComponent(autoTriggerCheck)
            .addComponent(JBLabel("Context 预算(按字符计,非 token)"))
            .addLabeledComponent("Prefix chars", prefixField)
            .addLabeledComponent("Suffix chars", suffixField)
            .addLabeledComponent("Context chars (n_ctx)", contextCharsField)
            .addComponent(JBLabel("范围"))
            .addLabeledComponent("Max file chars", maxFileCharsField)
            .addLabeledComponent("Disabled languages", disabledLanguagesField)
            .panel

        panel.preferredSize = Dimension(560, 560)
        return panel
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
                disabledLanguages = disabledLanguagesField.text
            )
        } catch (e: com.intellij.openapi.options.ConfigurationException) {
            testStatusLabel.text = "配置非法:${e.message}"
            return
        }

        testConnectionButton.isEnabled = false
        testStatusLabel.text = "正在测试连接 ${validated.serverUrl} …"

        val service = LlamaConnectionService.instance
        // 配置变更应解除熔断并重新探活。
        service.resetCircuit()

        object : Task.Backgroundable(null, "测试 llama.cpp 连接", true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                indicator.text = "正在连接 ${validated.serverUrl}"
                val status = runBlocking { service.probe() }
                val label = when (status.state) {
                    com.llmidea.completion.conn.ConnectionState.READY -> "已连接:${validated.serverUrl}"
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
                disabledLanguagesField.text.trim() != settings.disabledLanguages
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
            disabledLanguages = disabledLanguagesField.text
        )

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

        settings.autoTrigger = autoTriggerCheck.isSelected
        settings.enabled = enabledCheck.isSelected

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
    }
}
