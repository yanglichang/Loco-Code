package com.llmidea.completion.completion

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiReference
import com.llmidea.completion.config.CompletionSettings

/**
 * 跨文件上下文收集器(第四阶段)。
 *
 * 在 [com.llmidea.completion.completion.LlamaCompletionProvider] 中被调用:
 * 根据当前文件的 import 语句或光标位置的符号引用,从其他文件
 * 提取相关代码片段,插入到 FIM prompt 的 metadata 之后、prefix 之前,
 * 帮助模型理解当前文件之外的类型/函数定义。
 *
 * 预算约束:总长度上限由 [maxChars] 控制;从总上下文预算中优先扣除。
 * 隐私:跨文件代码会发送到 Server URL,非本地 server 时需用户知晓。
 *
 * 设计:
 *  - PSI 依赖的入口 [gather] 简薄,只负责取数据;
 *  - 纯函数式提取逻辑 [formatImports] / [formatSymbols] 不依赖
 *    平台 API(参数是字符串列表/快照),便于单测;
 *  - SYMBOLS 模式只查一层引用解析,不做递归,避免预算膨胀和性能问题。
 */
object CrossFileContextGatherer {

    /**
     * 收集跨文件上下文。
     *
     * @param psiFile      光标所在文件,可为 null(则返回空)
     * @param offset       光标在文件中的偏移
     * @param mode         [CompletionSettings.NONE_CROSS_FILE_MODE] /
     *                     [CompletionSettings.IMPORTS_CROSS_FILE_MODE] /
     *                     [CompletionSettings.SYMBOLS_CROSS_FILE_MODE]
     * @param maxChars     跨文件上下文最大字符数(已扣过预算)
     * 调用方不需要持有读锁;本方法只在访问 PSI 时短暂获取读锁。
     *
     * @return 格式化的跨文件上下文文本;mode=NONE 或无可用内容时返回空串
     */
    fun gather(
        psiFile: PsiFile?,
        offset: Int,
        mode: String,
        maxChars: Int
    ): String {
        if (psiFile == null || maxChars <= 0) return ""
        return ReadAction.compute<String, RuntimeException> {
            if (!psiFile.isValid) return@compute ""
            when (mode) {
                CompletionSettings.IMPORTS_CROSS_FILE_MODE -> gatherImports(psiFile, maxChars)
                CompletionSettings.SYMBOLS_CROSS_FILE_MODE -> gatherSymbols(psiFile, offset, maxChars)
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

    /**
     * SYMBOLS 模式:从光标位置的符号引用解析定义,提取签名文本。
     *
     * 只查一层:取光标附近元素的 references,逐个 resolve(),
     * 跳到定义所在文件,提取定义元素前几行(签名)。
     * 不做递归,避免预算膨胀。
     */
    private fun gatherSymbols(psiFile: PsiFile, offset: Int, maxChars: Int): String {
        val element = psiFile.findElementAt(offset) ?: return ""
        // 向上查找带 reference 的元素(叶子节点本身通常没有 reference)
        var current: PsiElement? = element
        var refs: Array<PsiReference>? = null
        var depth = 0
        while (current != null && depth < 5) {
            val r = current.references
            if (r.isNotEmpty()) {
                refs = r
                break
            }
            current = current.parent
            depth++
        }
        if (refs == null) return ""

        val signatures = mutableListOf<Pair<String, String>>() // (fileName, signatureText)
        val seenFiles = mutableSetOf<String>()
        for (ref in refs) {
            val resolved = ref.resolve() ?: continue
            val defFile = resolved.containingFile ?: continue
            val defFileName = defFile.name
            // 同文件定义不算跨文件;同名文件去重
            if (defFile == psiFile) continue
            if (!seenFiles.add(defFileName)) continue
            val sig = extractSignature(resolved, defFile, maxChars)
            if (sig.isNotEmpty()) signatures.add(defFileName to sig)
            if (signatures.sumOf { it.second.length + it.first.length + 12 } >= maxChars) break
        }
        return formatSymbols(signatures, maxChars)
    }

    /** 纯函数:把 (文件名,签名文本) 列表格式化为紧凑文本,按 [maxChars] 截断。 */
    internal fun formatSymbols(signatures: List<Pair<String, String>>, maxChars: Int): String {
        if (signatures.isEmpty() || maxChars <= 0) return ""
        val title = "// related symbols:\n"
        if (title.length > maxChars) return ""
        val sb = StringBuilder(title)
        for ((name, sig) in signatures) {
            val header = "// from $name:\n"
            if (sb.length + header.length + sig.length + 1 > maxChars) break
            sb.append(header).append(sig).append('\n')
        }
        return sb.toString().trimEnd()
    }

    /**
     * 提取定义元素的"签名"文本:定义元素所在行 + 后续 2 行。
     * 最多 maxLen 字符。
     */
    private fun extractSignature(element: PsiElement, file: PsiFile, maxLen: Int): String {
        val doc = file.viewProvider.document ?: return ""
        val range: TextRange = element.textRange ?: return ""
        val startLine = doc.getLineNumber(range.startOffset)
        val endLine = minOf(startLine + 3, doc.lineCount - 1)
        val startOff = doc.getLineStartOffset(startLine)
        val endOff = doc.getLineEndOffset(endLine)
        val text = doc.charsSequence.subSequence(startOff, endOff).toString()
        return if (text.length <= maxLen) text else text.substring(0, maxLen)
    }
}
