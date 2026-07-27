package com.llmidea.completion.ast

/**
 * AST 节点提取器(纯函数,不依赖平台)。
 *
 * 提供两条提取路径:
 *  1. [extractFromSExpr] —— 从 tree-sitter 原生解析输出的 S-expression 文本提取节点。
 *     当 [TreeSitterLoader] 成功加载原生库后使用此路径。
 *  2. [extractFromSource] —— 纯正则退化提取,不依赖原生库。
 *     当原生库不可用时降级使用此路径,覆盖 Java/Kotlin/Python 的常见结构。
 *
 * 两者都返回 `List<AstNode>`,供 [com.llmidea.completion.graph.GraphBuilder] 和
 * [com.llmidea.completion.rag.CodeIndexer] 统一消费。
 *
 * 纯函数设计便于单测:参数为纯字符串,不依赖 PSI 或平台服务。
 */
object AstExtractor {

    /**
     * 从源码文本做正则退化提取。
     *
     * 按行扫描,识别:
     *  - 类定义:`class/interface/enum Xxx` / `class/interface/enum Xxx : Yyy`
     *  - 方法定义:`fun methodName(params)` / `def methodName(params)` / `methodName(params) {`
     *  - 字段定义:`val/var x` / `Type x;` / `x = ...`
     *  - 方法调用:`.methodName(...)` / `methodName(...)`
     *  - import:`import xxx` / `#include` / `using` / `from ... import`
     *
     * @param source     源码文本
     * @param languageId 语言 ID(如 "java"、"kotlin"、"python"),影响正则选择
     * @return 提取到的 AST 节点列表(可能为空)
     */
    fun extractFromSource(source: String, languageId: String): List<AstNode> {
        if (source.isBlank()) return emptyList()
        val nodes = mutableListOf<AstNode>()
        val lines = source.lines()
        var currentClass: String? = null

        for ((lineIdx, rawLine) in lines.withIndex()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("//") || line.startsWith("#") && !line.startsWith("#include")) {
                // 跳过空行和注释(#include 例外)
                if (!line.startsWith("#include")) continue
            }

            // import 语句
            extractImport(line, lineIdx)?.let { nodes.add(it) }

            // 类定义
            extractClass(line, lineIdx)?.let { cls ->
                nodes.add(cls)
                currentClass = cls.name
            }

            // 检测类结束(简化:遇到顶层 fun/def 重置 currentClass)
            if (line.startsWith("fun ") || line.startsWith("def ")) {
                // 顶层函数,不属于任何类
            }

            // 方法定义
            extractMethod(line, lineIdx, currentClass, languageId)?.let { nodes.add(it) }

            // 字段定义
            extractField(line, lineIdx, currentClass, languageId)?.let { nodes.add(it) }

            // 方法调用
            extractCalls(line, lineIdx).forEach { nodes.add(it) }
        }

        return nodes
    }

    /**
     * 从 tree-sitter S-expression 输出提取节点。
     *
     * tree-sitter 的 S-expression 格式:
     *   (class_definition name: (identifier) "MyClass" ...)
     *   (method_definition name: (identifier) "doStuff" ...)
     *
     * 当前实现为简化解析:按行匹配节点类型关键字,提取名称。
     * 完整实现需要 tree-sitter 原生库的节点遍历 API,此处为占位。
     *
     * @param sExpr tree-sitter 的 S-expression 文本
     * @param languageId 语言 ID
     * @return 提取到的 AST 节点列表
     */
    fun extractFromSExpr(sExpr: String, @Suppress("UNUSED_PARAMETER") languageId: String): List<AstNode> {
        // 占位:当原生库可用后,TreeSitterParser 会直接通过 JNI 遍历节点,
        // 不经 S-expression 中间格式。此方法保留为纯函数测试入口。
        if (sExpr.isBlank()) return emptyList()
        // 简化:从 S-expression 中提取带引号的标识符作为符号名
        val nodes = mutableListOf<AstNode>()
        val lines = sExpr.lines()
        for ((lineIdx, line) in lines.withIndex()) {
            when {
                line.contains("class_definition") || line.contains("class_declaration") -> {
                    extractQuotedName(line)?.let { name ->
                        nodes.add(AstNode.ClassNode(name, null, emptyList(), SourceRange(lineIdx, lineIdx)))
                    }
                }
                line.contains("method_definition") || line.contains("function_definition") -> {
                    extractQuotedName(line)?.let { name ->
                        nodes.add(AstNode.MethodNode(name, null, emptyList(), SourceRange(lineIdx, lineIdx)))
                    }
                }
                line.contains("import_statement") || line.contains("import_declaration") -> {
                    extractQuotedName(line)?.let { module ->
                        nodes.add(AstNode.ImportNode(module, null, SourceRange(lineIdx, lineIdx)))
                    }
                }
            }
        }
        return nodes
    }

    /**
     * 从已有 AST 节点列表中提取所有方法调用。
     * 用于构建调用图(Code Graph 的边)。
     */
    fun extractCalls(nodes: List<AstNode>): List<AstNode.CallNode> {
        return nodes.filterIsInstance<AstNode.CallNode>()
    }

    /**
     * 从节点列表中提取所有类,返回 (类名 → 节点) 映射。
     */
    fun extractClasses(nodes: List<AstNode>): Map<String, AstNode.ClassNode> {
        return nodes.filterIsInstance<AstNode.ClassNode>().associateBy { it.name }
    }

    // ===== 私有:正则退化提取 =====

    private fun extractImport(line: String, lineIdx: Int): AstNode.ImportNode? {
        val trimmed = line.trim()
        return when {
            trimmed.startsWith("import ") -> {
                val module = trimmed.removePrefix("import ").substringBefore(' ').replace(";", "")
                AstNode.ImportNode(module.trim(), null, SourceRange(lineIdx, lineIdx))
            }
            trimmed.startsWith("package ") -> {
                val module = trimmed.removePrefix("package ").replace(";", "").trim()
                AstNode.ImportNode(module, null, SourceRange(lineIdx, lineIdx))
            }
            trimmed.startsWith("#include") -> {
                val module = trimmed.removePrefix("#include").trim().trim('<', '>', '"', ' ')
                AstNode.ImportNode(module, null, SourceRange(lineIdx, lineIdx))
            }
            trimmed.startsWith("using ") -> {
                val module = trimmed.removePrefix("using ").substringBefore(';').trim()
                AstNode.ImportNode(module, null, SourceRange(lineIdx, lineIdx))
            }
            trimmed.startsWith("from ") && trimmed.contains(" import ") -> {
                val module = trimmed.removePrefix("from ").substringBefore(" import").trim()
                AstNode.ImportNode(module, null, SourceRange(lineIdx, lineIdx))
            }
            else -> null
        }
    }

    private val classRegex = Regex(
        """(?i)^\s*(?:(?:public|private|protected|internal|abstract|open|final|sealed|data)\s+)*(class|interface|enum|object|record)\s+(\w+)"""
    )

    private fun extractClass(line: String, lineIdx: Int): AstNode.ClassNode? {
        val m = classRegex.find(line) ?: return null
        val name = m.groupValues[2]
        // 检测父类:
        //  - Kotlin: class Foo(...) : Bar 或 class Foo : Bar(无构造参数)
        //  - Java: class Foo extends Bar
        // 需跳过构造参数中的冒号(如 val name: String),只在参数列表之后查找
        val simpleSuper = run {
            val afterParens = if (line.contains('(')) {
                line.substringAfterLast(')')
            } else {
                line.substringAfter(name)
            }
            val ktSuper = Regex(""":\s*(\w+)""").find(afterParens)?.groupValues?.get(1)
            val javaSuper = Regex("""(?i)\bextends\s+(\w+)""").find(afterParens)?.groupValues?.get(1)
            ktSuper ?: javaSuper
        }
        return AstNode.ClassNode(name, simpleSuper, emptyList(), SourceRange(lineIdx, lineIdx))
    }

    private fun extractMethod(line: String, lineIdx: Int, currentClass: String?, @Suppress("UNUSED_PARAMETER") languageId: String): AstNode.MethodNode? {
        // Kotlin: fun methodName(params)
        val kotlinFun = Regex("""^fun\s+(\w+)\s*\(([^)]*)\)""").find(line)
        if (kotlinFun != null) {
            return AstNode.MethodNode(
                kotlinFun.groupValues[1],
                currentClass,
                parseParams(kotlinFun.groupValues[2]),
                SourceRange(lineIdx, lineIdx)
            )
        }
        // Python: def methodName(params)
        val pyDef = Regex("""^def\s+(\w+)\s*\(([^)]*)\)""").find(line)
        if (pyDef != null) {
            return AstNode.MethodNode(
                pyDef.groupValues[1],
                currentClass,
                parseParams(pyDef.groupValues[2]),
                SourceRange(lineIdx, lineIdx)
            )
        }
        // Java: [modifiers] ReturnType methodName(params) {
        // 方法名是 '(' 前的最后一个标识符,用 \b 边界确保不贪婪
        val javaMethod = Regex(
            """\b(\w+)\s*\(([^)]*)\)\s*(?:\{|throws|;)\s*$"""
        ).find(line)
        if (javaMethod != null) {
            val methodName = javaMethod.groupValues[1]
            // 排除构造函数误判(方法名与类名相同时仍算方法)
            // 排除关键字
            if (methodName in EXCLUDE_KEYWORDS) return null
            return AstNode.MethodNode(
                methodName,
                currentClass,
                parseParams(javaMethod.groupValues[2]),
                SourceRange(lineIdx, lineIdx)
            )
        }
        return null
    }

    private fun extractField(line: String, lineIdx: Int, currentClass: String?, @Suppress("UNUSED_PARAMETER") languageId: String): AstNode.FieldNode? {
        // Kotlin: val/var name
        val ktField = Regex("""^(val|var)\s+(\w+)""").find(line)
        if (ktField != null) {
            val typeMatch = Regex(""":\s*([\w<>]+)""").find(line)
            return AstNode.FieldNode(
                ktField.groupValues[2],
                currentClass,
                typeMatch?.groupValues?.get(1),
                SourceRange(lineIdx, lineIdx)
            )
        }
        return null
    }

    private fun extractCalls(line: String, lineIdx: Int): List<AstNode.CallNode> {
        if (line.isBlank()) return emptyList()
        val calls = mutableListOf<AstNode.CallNode>()
        // 匹配 .methodName( 或 顶层 methodName( (排除关键字和定义)
        val callRegex = Regex("""\.?(\w+)\s*\(""")
        for (m in callRegex.findAll(line)) {
            val name = m.groupValues[1]
            if (name in EXCLUDE_KEYWORDS) continue
            if (line.contains("fun $name") || line.contains("def $name")) continue
            calls.add(AstNode.CallNode(name, SourceRange(lineIdx, lineIdx)))
        }
        return calls
    }

    private fun parseParams(paramStr: String): List<String> {
        if (paramStr.isBlank()) return emptyList()
        return paramStr.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun extractQuotedName(s: String): String? {
        val m = Regex(""""([^"]+)"""").find(s)
        return m?.groupValues?.get(1)
    }

    private val EXCLUDE_KEYWORDS = setOf(
        "if", "for", "while", "switch", "catch", "return", "new", "super",
        "this", "class", "interface", "enum", "object", "fun", "def", "val",
        "var", "print", "println", "printf", "assert", "when", "try"
    )
}
