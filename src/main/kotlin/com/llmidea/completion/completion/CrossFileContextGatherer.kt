package com.llmidea.completion.completion

import com.intellij.openapi.application.ReadAction
import com.intellij.psi.PsiFile
import com.llmidea.completion.config.CompletionSettings

/**
 * 跨文件上下文收集器(第四阶段)。
 *
 * 在 [com.llmidea.completion.completion.LlamaCompletionProvider] 中被调用:
 * 仅收集当前文件 import 文本。旧版 SYMBOLS 模式曾在补全线程中调用 PSI
 * resolve，现在已合并进持久化 Code Graph 查询，避免每次输入都同步跳转定义。
 *
 * 预算约束:总长度上限由 [maxChars] 控制;从总上下文预算中优先扣除。
 * 隐私:跨文件代码会发送到 Server URL,非本地 server 时需用户知晓。
 *
 * 设计:
 *  - PSI 依赖的入口 [gather] 简薄,只负责取数据;
 *  - 纯函数式提取逻辑 [formatImports] / [formatSymbols] 不依赖
 *    平台 API(参数是字符串列表/快照),便于单测;
 */
object CrossFileContextGatherer {

    /**
     * 收集跨文件上下文。
     *
     * @param psiFile      光标所在文件,可为 null(则返回空)
     * @param offset       旧接口兼容参数，Graph 查询由调用方独立完成
     * @param mode         [CompletionSettings.NONE_CROSS_FILE_MODE] /
     *                     [CompletionSettings.IMPORTS_CROSS_FILE_MODE]
     * @param maxChars     跨文件上下文最大字符数(已扣过预算)
     * 调用方不需要持有读锁;本方法只在访问 PSI 时短暂获取读锁。
     *
     * @return 格式化的跨文件上下文文本;mode=NONE 或无可用内容时返回空串
     */
    fun gather(
        psiFile: PsiFile?,
        @Suppress("UNUSED_PARAMETER") offset: Int,
        mode: String,
        maxChars: Int
    ): String {
        if (psiFile == null || maxChars <= 0) return ""
        return ReadAction.compute<String, RuntimeException> {
            if (!psiFile.isValid) return@compute ""
            when (mode) {
                CompletionSettings.IMPORTS_CROSS_FILE_MODE,
                CompletionSettings.SYMBOLS_CROSS_FILE_MODE -> gatherImports(psiFile, maxChars)
                else -> ""
            }
        }
    }

    /**
     * IMPORTS 模式:收集当前文件的 import 语句文本。
     *
     * 遍历 PSI 第一层子节点,识别 import 语句并提取源文本。
     * 不做跨文件跳转,是最轻量的模式。
     */
    private fun gatherImports(psiFile: PsiFile, maxChars: Int): String {
        val imports = mutableListOf<String>()
        for (child in psiFile.children) {
            val text = child.text ?: continue
            // 跨语言的 import 识别:节点类型名包含 "IMPORT",或文本以 import/package 前缀
            val typeName = child.node?.elementType?.toString().orEmpty()
            val isImport = typeName.contains("IMPORT") || isImportLike(text)
            if (!isImport) continue
            val trimmed = text.trim()
            if (trimmed.isNotEmpty()) imports.add(trimmed)
        }
        return formatImports(imports, maxChars)
    }

    /** 纯函数:把 import 语句列表格式化为紧凑文本,按 [maxChars] 截断。 */
    internal fun formatImports(imports: List<String>, maxChars: Int): String {
        if (imports.isEmpty() || maxChars <= 0) return ""
        val header = "// imports:\n"
        if (header.length > maxChars) return ""
        val sb = StringBuilder(header)
        for (imp in imports) {
            if (sb.length + imp.length + 1 > maxChars) break
            sb.append(imp).append('\n')
        }
        return sb.toString().trimEnd()
    }

    /**
     * 启发式:判断一行文本是否像 import 语句(跨语言通用)。
     * 匹配 `import `, `package `, `#include`, `using ` 等前缀。
     */
    private fun isImportLike(text: String): Boolean {
        val t = text.trimStart()
        return t.startsWith("import ") ||
            t.startsWith("package ") ||
            t.startsWith("#include") ||
            t.startsWith("using ") ||
            t.startsWith("require ") ||
            t.startsWith("from ") ||
            t.startsWith("export ") && t.contains(" from ")
    }

}
