package com.llmidea.completion.graph

import com.llmidea.completion.ast.AstNode
import com.llmidea.completion.ast.SourceRange

/**
 * Code Graph 构建器(纯函数,不依赖平台)。
 *
 * 从 [AstNode] 列表构建 [CodeGraph]:
 *  - [AstNode.ClassNode]  → [GraphSymbol](kind="class") + INHERIT 边
 *  - [AstNode.MethodNode] → [GraphSymbol](kind="method") + CALL 边(方法体中的调用)
 *  - [AstNode.FieldNode]  → [GraphSymbol](kind="field")
 *  - [AstNode.CallNode]   → CALL 边(方法 → 被调用方法)
 *  - [AstNode.ImportNode] → 不直接入图,但用于构建符号全限定名
 *
 * 符号全限定名规则:`{className}.{memberName}`,顶层方法为 `{memberName}`。
 *
 * 纯函数设计便于单测:参数为纯列表,不依赖 PSI 或平台服务。
 */
object GraphBuilder {

    /**
     * 从 AST 节点列表构建 Code Graph。
     *
     * @param nodes    一个文件解析出的全部 AST 节点
     * @param filePath 文件路径(用于 [GraphSymbol.file])
     * @return 该文件的 Code Graph(可与其他文件的图合并)
     */
    fun build(nodes: List<AstNode>, filePath: String): CodeGraph {
        if (nodes.isEmpty()) return CodeGraph()

        val symbols = mutableMapOf<String, GraphSymbol>()
        val edges = mutableListOf<GraphEdge>()

        // 第一遍:收集所有符号(类、方法、字段)
        for (node in nodes) {
            when (node) {
                is AstNode.ClassNode -> {
                    val fqName = node.name
                    symbols[fqName] = GraphSymbol(fqName, "class", filePath, node.range)
                }
                is AstNode.MethodNode -> {
                    val fqName = if (node.className != null) "${node.className}.${node.name}" else node.name
                    symbols[fqName] = GraphSymbol(fqName, "method", filePath, node.range)
                }
                is AstNode.FieldNode -> {
                    val fqName = if (node.className != null) "${node.className}.${node.name}" else node.name
                    symbols[fqName] = GraphSymbol(fqName, "field", filePath, node.range)
                }
                is AstNode.CallNode, is AstNode.ImportNode -> {
                    // 调用和 import 在第二遍处理
                }
            }
        }

        // 第二遍:构建边
        // 记录每个方法范围,用于判断 CallNode 属于哪个方法
        val methodsByRange = nodes.filterIsInstance<AstNode.MethodNode>()
            .sortedBy { it.range.startLine }

        for (node in nodes) {
            when (node) {
                is AstNode.ClassNode -> {
                    // 继承边:子类 → 父类
                    val from = node.name
                    if (node.superclass != null) {
                        edges.add(GraphEdge(from, node.superclass, EdgeKind.INHERIT))
                    }
                    for (iface in node.interfaces) {
                        edges.add(GraphEdge(from, iface, EdgeKind.INHERIT))
                    }
                }
                is AstNode.CallNode -> {
                    // 找到包含此调用的方法
                    val containingMethod = methodsByRange.lastOrNull { it.range.startLine <= node.range.startLine }
                    val from = if (containingMethod != null) {
                        if (containingMethod.className != null) {
                            "${containingMethod.className}.${containingMethod.name}"
                        } else {
                            containingMethod.name
                        }
                    } else continue

                    val callee = node.callee.substringAfter('.') // 取方法名部分
                    edges.add(GraphEdge(from, callee, EdgeKind.CALL))
                }
                is AstNode.ImportNode, is AstNode.FieldNode, is AstNode.MethodNode -> {
                    // 已在第一遍处理,或无需建边
                }
            }
        }

        return CodeGraph(symbols = symbols, edges = edges)
    }

    /**
     * 合并多个文件的 Code Graph 为一个全局图。
     *
     * 同名符号后者覆盖(不同文件的同名类极少,接受覆盖)。
     * 边列表直接拼接。
     */
    fun merge(graphs: List<CodeGraph>): CodeGraph {
        if (graphs.isEmpty()) return CodeGraph()
        val symbols = mutableMapOf<String, GraphSymbol>()
        val edges = mutableListOf<GraphEdge>()
        for (g in graphs) {
            symbols.putAll(g.symbols)
            edges.addAll(g.edges)
        }
        return CodeGraph(symbols = symbols, edges = edges)
    }

    /**
     * 把相关符号列表格式化为 prompt 片段。
     *
     * 格式:
     * ```
     * // symbol graph:
     * // Player.attack (method) @ Player.java:10-20
     * // DamageCalculator.calculate (method) @ DamageCalculator.java:5-15
     * ```
     *
     * @param symbols  相关符号列表
     * @param maxChars 最大字符数(超出截断)
     * @return 格式化的文本;无符号时返回空串
     */
    fun formatSymbols(symbols: List<GraphSymbol>, maxChars: Int): String {
        if (symbols.isEmpty() || maxChars <= 0) return ""
        val title = "// symbol graph:\n"
        if (title.length > maxChars) return ""
        val sb = StringBuilder(title)
        for (sym in symbols) {
            val line = "// ${sym.name} (${sym.kind}) @ ${sym.file}:${sym.range.startLine + 1}-${sym.range.endLine + 1}\n"
            if (sb.length + line.length > maxChars) break
            sb.append(line)
        }
        return sb.toString().trimEnd()
    }
}
