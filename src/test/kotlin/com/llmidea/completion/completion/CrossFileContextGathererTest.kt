package com.llmidea.completion.completion

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * CrossFileContextGatherer 纯函数式单测(不依赖平台 PSI)。
 *
 * PSI 依赖的 [CrossFileContextGatherer.gather] 入口在 runIde 集成环境验证;
 * 这里只覆盖 [CrossFileContextGatherer.formatImports]。
 */
class CrossFileContextGathererTest {

    @Test
    fun `formatImports empty list returns empty`() {
        assertEquals("", CrossFileContextGatherer.formatImports(emptyList(), 1000))
    }

    @Test
    fun `formatImports single import`() {
        val out = CrossFileContextGatherer.formatImports(listOf("import os"), 1000)
        assertTrue(out.startsWith("// imports:"))
        assertTrue(out.contains("import os"))
    }

    @Test
    fun `formatImports multiple imports`() {
        val out = CrossFileContextGatherer.formatImports(
            listOf("import os", "import sys", "from typing import List"),
            1000
        )
        assertTrue(out.contains("import os"))
        assertTrue(out.contains("import sys"))
        assertTrue(out.contains("from typing import List"))
    }

    @Test
    fun `formatImports truncated by maxChars`() {
        // 单条 import 超过 maxChars
        val longImport = "import " + "x".repeat(200)
        val out = CrossFileContextGatherer.formatImports(listOf(longImport), 50)
        // 第一条就超限,只保留 header
        assertEquals("// imports:", out)
    }

    @Test
    fun `formatImports zero maxChars returns empty`() {
        assertEquals("", CrossFileContextGatherer.formatImports(listOf("import os"), 0))
    }

    @Test
    fun `formatImports negative maxChars returns empty`() {
        assertEquals("", CrossFileContextGatherer.formatImports(listOf("import os"), -1))
    }

    @Test
    fun `formatImports never exceeds tiny budget`() {
        assertEquals("", CrossFileContextGatherer.formatImports(listOf("import os"), 1))
    }

    @Test
    fun `formatImports stops adding when budget exhausted`() {
        val imports = (1..10).map { "import pkg$it" }
        val out = CrossFileContextGatherer.formatImports(imports, 50)
        // 预算 50,header 占 12,每个 import ~11 字符,约能放 3 个
        assertTrue(out.contains("import pkg1"))
        // 不应包含第 10 个
        assertTrue(!out.contains("import pkg10"))
    }

}
