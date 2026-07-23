package com.llmidea.completion.ast

/**
 * AST 节点模型(Phase 1:Tree-sitter AST 分析)。
 *
 * 由 [TreeSitterParser] 从源码解析后产出,供 [com.llmidea.completion.graph.GraphBuilder]
 * 构建代码知识图谱、[com.llmidea.completion.rag.CodeIndexer] 分块索引使用。
 *
 * 节点类型对应改造文档第 4.1 节:
 *  - [ClassNode]    类定义(含父类)
 *  - [MethodNode]   方法定义(含参数列表)
 *  - [FieldNode]    字段/属性定义
 *  - [CallNode]     方法调用
 *  - [ImportNode]   import / include / using 语句
 */
sealed interface AstNode {
    /** 节点在源码中的文本范围(行号,从 0 开始)。 */
    val range: SourceRange

    /**
     * 类定义节点。
     * @param name        类名(简名,不含包名)
     * @param superclass  直接父类名(可为 null)
     * @param interfaces  实现的接口名列表(可为空)
     */
    data class ClassNode(
        val name: String,
        val superclass: String?,
        val interfaces: List<String>,
        override val range: SourceRange
    ) : AstNode

    /**
     * 方法定义节点。
     * @param name       方法名
     * @param className  所属类名(可为 null,顶层函数)
     * @param params     参数类型/名列表(如 ["String name", "int count"])
     */
    data class MethodNode(
        val name: String,
        val className: String?,
        val params: List<String>,
        override val range: SourceRange
    ) : AstNode

    /**
     * 字段/属性定义节点。
     * @param name       字段名
     * @param className  所属类名(可为 null)
     * @param type       字段类型(可为 null,动态语言)
     */
    data class FieldNode(
        val name: String,
        val className: String?,
        val type: String?,
        override val range: SourceRange
    ) : AstNode

    /**
     * 方法调用节点。
     * @param callee 被调用的方法/函数名(含可能的接收者,如 "obj.method")
     */
    data class CallNode(
        val callee: String,
        override val range: SourceRange
    ) : AstNode

    /**
     * import / include / using 语句节点。
     * @param module 模块/包路径(如 "java.util.List"、"stdio.h")
     * @param alias  别名(可为 null)
     */
    data class ImportNode(
        val module: String,
        val alias: String?,
        override val range: SourceRange
    ) : AstNode
}

/**
 * 源码中的文本范围(行号,从 0 开始)。
 * 用于 [com.llmidea.completion.graph.GraphSymbol] 和 [com.llmidea.completion.rag.CodeChunk]。
 */
data class SourceRange(
    val startLine: Int,
    val endLine: Int
) {
    init {
        require(startLine >= 0) { "startLine 不能为负: $startLine" }
        require(endLine >= startLine) { "endLine($endLine) 不能小于 startLine($startLine)" }
    }
}
