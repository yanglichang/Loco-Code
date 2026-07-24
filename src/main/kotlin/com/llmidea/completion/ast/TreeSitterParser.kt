package com.llmidea.completion.ast

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.diagnostic.logger
import com.intellij.psi.PsiFile

/**
 * AST 解析入口(Phase 1)。
 *
 * PSI 薄入口:在读锁内获取文件文本,调用提取器产出 [AstNode] 列表。
 *
 * 两条路径:
 *  1. 如果 [TreeSitterLoader] 已加载原生库 → 调用 tree-sitter 原生解析(后续实现 JNI 遍历);
 *  2. 否则降级到 [AstExtractor.extractFromSource] 正则退化提取。
 *
 * 未支持的语言返回空列表(降级,不影响补全)。
 *
 * PSI 依赖的入口在此,不写 JUnit 测试(通过 runIde 验证);
 * 纯函数逻辑在 [AstExtractor] 中,便于单测。
 */
object TreeSitterParser {

    private val log = logger<TreeSitterParser>()

    /**
     * 已支持 tree-sitter 解析的语言 ID 集合。
     * 当原生库可用时,这些语言走原生解析;否则走正则退化提取。
     */
    /**
     * 已支持 tree-sitter 解析的语言名集合(C 侧 get_language 接受的名字)。
     */
    private val SUPPORTED_LANGUAGES = setOf(
        "agda", "bash", "c", "c_sharp", "cpp", "css", "go", "haskell",
        "html", "java", "javascript", "json", "julia", "kotlin",
        "ocaml", "ocaml_interface", "php", "python", "ql", "regex",
        "ruby", "rust", "scala", "swift", "toml", "tsx", "typescript", "verilog"
    )

    /**
     * IntelliJ 语言 ID → tree-sitter 语言名映射。
     * C 侧 get_language 也做了部分别名处理,这里确保 IntelliJ 的语言 ID 被正确转换。
     */
    fun mapLanguageId(intellijLangId: String): String {
        return when (intellijLangId.lowercase()) {
            "java" -> "java"
            "kotlin" -> "kotlin"
            "python" -> "python"
            "javascript" -> "javascript"
            "typescript" -> "typescript"
            "csharp" -> "c_sharp"
            "c#" -> "c_sharp"
            "c++" -> "cpp"
            "cpp" -> "cpp"
            "c" -> "c"
            "objective-c" -> "c"
            "go" -> "go"
            "golang" -> "go"
            "rust" -> "rust"
            "ruby" -> "ruby"
            "php" -> "php"
            "swift" -> "swift"
            "scala" -> "scala"
            "haskell" -> "haskell"
            "bash" -> "bash"
            "shell script" -> "bash"
            "sh" -> "bash"
            "html" -> "html"
            "css" -> "css"
            "json" -> "json"
            "json5" -> "json"
            "toml" -> "toml"
            "yaml" -> "yaml" // tree-sitter-yaml 不在官方列表,会降级
            "sql" -> "sql"  // 同上
            "regex" -> "regex"
            "julia" -> "julia"
            "ocaml" -> "ocaml"
            "verilog" -> "verilog"
            "actionscript" -> "javascript"
            "ecmascript 6" -> "javascript"
            else -> intellijLangId.lowercase()
        }
    }

    /**
     * 解析 PSI 文件,返回 AST 节点列表。
     *
     * @param psiFile     要解析的文件,可为 null(返回空列表)
     * @param languageId  语言 ID(如 "java" / "kotlin" / "python")
     * @return AST 节点列表;原生库不可用或语言不支持时走退化提取
     */
    fun parse(psiFile: PsiFile?, languageId: String): List<AstNode> {
        if (psiFile == null) return emptyList()

        // 只在复制 PSI 文本时持有读锁,解析在锁外进行。
        val source = try {
            ReadAction.compute<String, Throwable> { psiFile.text }
        } catch (e: Exception) {
            log.warn("TreeSitterParser: 读取文件文本失败: ${e.message}")
            return emptyList()
        }

        // 将 IntelliJ 语言 ID 转换为 tree-sitter 语言名
        val tsLang = mapLanguageId(languageId)
        return parseSource(source, tsLang)
    }

    /**
     * 纯函数入口:直接从源码文本解析,不依赖 PSI。
     * 便于在没有 PSI 的场景(如 RAG 索引批量处理)中复用。
     */
    fun parseSource(source: String, languageId: String): List<AstNode> {
        if (source.isBlank()) return emptyList()

        // 尝试加载原生库(幂等,首次调用时加载)
        TreeSitterLoader.load()

        // 优先走 JNI 桥接(tree-sitter 原生解析)
        if (TreeSitterLoader.isAvailable() && languageId in SUPPORTED_LANGUAGES) {
            val bridgeResult = tryJniParse(source, languageId)
            if (bridgeResult.isNotEmpty()) return bridgeResult
        }

        // 降级:正则提取
        return AstExtractor.extractFromSource(source, languageId)
    }

    /**
     * 通过 JNI 桥接调用 tree-sitter 原生解析。
     * 返回从 TsNode 树提取的 AstNode 列表;失败返回空列表(降级到正则)。
     */
    private fun tryJniParse(source: String, languageId: String): List<AstNode> {
        val json = TreeSitterBridge.parse(source, languageId) ?: return emptyList()
        val root = TreeSitterBridge.parseJson(json) ?: return emptyList()
        val nodes = mutableListOf<AstNode>()
        extractNodes(root, languageId, nodes, currentClass = null)
        return nodes.distinct()
    }

    /**
     * 从 TsNode 树递归提取 AstNode。
     * 映射 tree-sitter 节点类型 → AstNode 类型(跨语言通用)。
     */
    private fun extractNodes(
        node: TreeSitterBridge.TsNode,
        languageId: String,
        out: MutableList<AstNode>,
        currentClass: String?
    ) {
        val type = node.type ?: return
        val range = SourceRange(node.startRow, node.endRow)
        var childClass = currentClass

        // 类定义
        if (type.contains("class") && type.contains("declaration") ||
            type.contains("class") && type.contains("definition") ||
            type == "class_definition" || type == "class_declaration" ||
            type == "interface_declaration" || type == "object_declaration" ||
            type == "enum_declaration" || type == "record_declaration"
        ) {
            val name = extractNodeName(node, languageId)
            val superclass = extractSuperclass(node, languageId)
            if (name.isNotBlank()) {
                out.add(AstNode.ClassNode(name, superclass, emptyList(), range))
                childClass = name
            }
        }
        // 方法定义
        else if (type.contains("method") && (type.contains("declaration") || type.contains("definition")) ||
            type == "method_definition" || type == "method_declaration" ||
            type == "function_definition" || type == "function_declaration" ||
            type.contains("constructor") && type.contains("declaration")
        ) {
            val name = extractNodeName(node, languageId)
            val params = extractParams(node)
            if (name.isNotBlank()) {
                out.add(AstNode.MethodNode(name, currentClass, params, range))
            }
        }
        // 字段定义
        else if (type.contains("field") && (type.contains("declaration") || type.contains("definition")) ||
            type == "field_declaration" || type == "property_declaration" ||
            type.contains("variable") && type.contains("declaration")
        ) {
            val name = extractNodeName(node, languageId)
            if (name.isNotBlank()) {
                out.add(AstNode.FieldNode(name, currentClass, null, range))
            }
        }
        // 方法/函数调用。保留接收者文本时，GraphBuilder 会取最后一段方法名。
        else if (isCallNode(type)) {
            extractCallName(node)?.let { callee ->
                out.add(AstNode.CallNode(callee, range))
            }
        }
        // import 语句
        else if (type.contains("import") || type.contains("include") || type.contains("using")) {
            val module = node.text?.trim()?.substringAfter(' ')?.trim() ?: ""
            if (module.isNotEmpty()) {
                out.add(AstNode.ImportNode(module, null, range))
            }
        }

        // 递归子节点
        node.children?.forEach { extractNodes(it, languageId, out, childClass) }
    }

    private fun isCallNode(type: String): Boolean {
        return type == "call_expression" ||
            type == "call" ||
            type == "method_invocation" ||
            type == "invocation_expression" ||
            type == "function_call_expression"
    }

    private fun extractCallName(node: TreeSitterBridge.TsNode): String? {
        val directIdentifier = node.children.orEmpty()
            .asSequence()
            .filter { child ->
                val type = child.type.orEmpty()
                type == "identifier" ||
                    type == "field_identifier" ||
                    type == "simple_identifier" ||
                    type == "attribute"
            }
            .mapNotNull { it.text?.trim() }
            .lastOrNull { it.isNotBlank() }
        if (directIdentifier != null) return directIdentifier.substringAfterLast('.')

        val prefix = node.text
            ?.substringBefore('(')
            ?.trim()
            ?.substringAfterLast(' ')
            ?.substringAfterLast('.')
            ?.takeIf { it.matches(Regex("""[A-Za-z_]\w*""")) }
        return prefix
    }

    /**
     * 从节点中提取标识符名称。
     * tree-sitter 的标识符通常在名为 "name" 或 "identifier" 的子节点中。
     */
    private fun extractNodeName(node: TreeSitterBridge.TsNode, languageId: String): String {
        // 优先找 type 含 "name" 或 "identifier" 的子节点
        node.children?.forEach { child ->
            val ct = child.type ?: return@forEach
            if (ct.endsWith("identifier") || ct.contains("name")) {
                return child.text?.trim() ?: ""
            }
        }
        return node.text?.lines()?.firstOrNull()?.trim()?.split(' ')?.lastOrNull() ?: ""
    }

    /**
     * 从类节点提取父类名。
     */
    private fun extractSuperclass(node: TreeSitterBridge.TsNode, languageId: String): String? {
        // 找 super_interfaces / superclass / inheritance 子树
        node.children?.forEach { child ->
            val ct = child.type ?: return@forEach
            if (ct.contains("super") || ct.contains("inherit") || ct.contains("implements") || ct.contains("extends")) {
                // 在继承子树中找 type_identifier
                child.children?.forEach { grandchild ->
                    val gt = grandchild.type ?: return@forEach
                    if (gt == "type_identifier" || gt == "identifier") {
                        return grandchild.text?.trim()
                    }
                }
            }
        }
        return null
    }

    /**
     * 从方法节点提取参数列表。
     */
    private fun extractParams(node: TreeSitterBridge.TsNode): List<String> {
        val params = mutableListOf<String>()
        node.children?.forEach { child ->
            val ct = child.type ?: return@forEach
            if (ct.contains("parameter") && ct.contains("list")) {
                child.children?.forEach { param ->
                    val pt = param.type ?: return@forEach
                    if (pt.contains("parameter") && !pt.contains("list")) {
                        param.text?.trim()?.let { if (it.isNotEmpty()) params.add(it) }
                    }
                }
            }
        }
        return params
    }
}
