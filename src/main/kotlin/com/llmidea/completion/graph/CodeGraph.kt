package com.llmidea.completion.graph

import com.llmidea.completion.ast.SourceRange

/**
 * 代码知识图谱数据模型(Phase 1)。
 *
 * 维护项目中符号(类/方法/字段)及其关系(调用/引用/继承),
 * 供 [com.llmidea.completion.completion.LlamaCompletionProvider] 在补全时
 * 查询当前符号的相关上下文,插入到 FIM prompt。
 *
 * 对应改造文档第 5 节。
 *
 * @param symbols 符号表,key = 全限定符号名(如 "Player.attack")
 * @param edges   关系边列表
 */
data class CodeGraph(
    val symbols: Map<String, GraphSymbol> = emptyMap(),
    val edges: List<GraphEdge> = emptyList()
) {
    /**
     * 边端点解析和双向邻接表只构建一次。项目图加载/更新时在后台预热，
     * 补全热路径只遍历实际命中的局部子图。
     */
    private val traversalIndex: TraversalIndex by lazy(LazyThreadSafetyMode.PUBLICATION) {
        buildTraversalIndex()
    }

    /**
     * 从某个符号出发,扩展相关符号(调用链/引用链)。
     *
     * @param symbol   起始符号名(全限定)
     * @param maxDepth 最大扩展深度(1=直接关系,2=两跳,以此类推)
     * @param maxResults 最多返回的符号数
     * @return 相关符号列表(不含起始符号本身),按相关度排序
     */
    fun expandFrom(symbol: String, maxDepth: Int = 1, maxResults: Int = 10): List<GraphSymbol> {
        if (maxDepth <= 0 || symbols.isEmpty()) return emptyList()
        val index = traversalIndex

        val visited = mutableSetOf<String>()
        val result = mutableListOf<GraphSymbol>()
        val queue: ArrayDeque<Pair<String, Int>> = ArrayDeque()

        // 起始:先尝试精确匹配,再尝试后缀匹配
        val startKey = index.resolve(symbol) ?: return emptyList()

        queue.addLast(Pair(startKey, 0))
        visited.add(startKey)

        while (queue.isNotEmpty() && result.size < maxResults) {
            val (current, depth) = queue.removeFirst()
            if (depth > 0) {
                // 起始符号本身不加入结果
                symbols[current]?.let { result.add(it) }
            }
            if (depth >= maxDepth) continue

            for (neighbor in index.adjacency[current].orEmpty()) {
                if (visited.add(neighbor)) queue.addLast(neighbor to depth + 1)
            }
        }

        return result.take(maxResults)
    }

    /**
     * 图是否为空(无符号)。
     */
    fun isEmpty(): Boolean = symbols.isEmpty()

    /** 在后台构图阶段主动触发索引构建，避免第一次补全承担全图初始化。 */
    internal fun prepareTraversal() {
        traversalIndex
    }

    private fun buildTraversalIndex(): TraversalIndex {
        val keysByShortName = LinkedHashMap<String, MutableList<String>>()
        for (key in symbols.keys) {
            keysByShortName.getOrPut(key.substringAfterLast('.'), ::ArrayList).add(key)
        }
        val resolver = SymbolResolver(symbols.keys, keysByShortName)
        val adjacencySets = LinkedHashMap<String, LinkedHashSet<String>>()
        for (edge in edges) {
            val from = resolver.resolve(edge.from) ?: continue
            val to = resolver.resolve(edge.to) ?: continue
            if (from == to) continue
            adjacencySets.getOrPut(from, ::LinkedHashSet).add(to)
            adjacencySets.getOrPut(to, ::LinkedHashSet).add(from)
        }
        return TraversalIndex(
            resolver = resolver,
            adjacency = adjacencySets.mapValues { it.value.toList() }
        )
    }

    private data class TraversalIndex(
        val resolver: SymbolResolver,
        val adjacency: Map<String, List<String>>
    ) {
        fun resolve(raw: String): String? = resolver.resolve(raw)
    }

    private class SymbolResolver(
        symbolKeys: Set<String>,
        private val keysByShortName: Map<String, List<String>>
    ) {
        private val exactKeys = symbolKeys.toHashSet()

        fun resolve(raw: String): String? {
            if (raw in exactKeys) return raw
            val matches = keysByShortName[raw.substringAfterLast('.')].orEmpty()
            if (matches.isEmpty()) return null
            if (matches.size == 1) return matches[0]
            return matches.firstOrNull { it.endsWith(".$raw") } ?: matches[0]
        }
    }
}

/**
 * 图中的符号节点。
 *
 * @param name  全限定符号名(如 "Player.attack" / "DamageCalculator.calculate")
 * @param kind  符号类型:"class" / "method" / "field"
 * @param file  所在文件路径
 * @param range 源码行范围
 */
data class GraphSymbol(
    val name: String,
    val kind: String,
    val file: String,
    val range: SourceRange
)

/**
 * 图中的关系边。
 *
 * @param from  调用方/子类/引用方符号名
 * @param to    被调用方/父类/被引用方符号名
 * @param kind  关系类型
 */
data class GraphEdge(
    val from: String,
    val to: String,
    val kind: EdgeKind
)

/**
 * 关系类型。
 */
enum class EdgeKind {
    /** 方法调用 */
    CALL,

    /** 符号引用(如类型引用) */
    REFERENCE,

    /** 类继承/接口实现 */
    INHERIT
}
