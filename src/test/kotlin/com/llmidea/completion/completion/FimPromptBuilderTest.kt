package com.llmidea.completion.completion

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * FimPromptBuilder 纯函数单测,不依赖平台服务。
 */
class FimPromptBuilderTest {

    @Test
    fun `normal prefix and suffix produces correct FIM order`() {
        val prompt = FimPromptBuilder.build("abc", "xyz", 100, 100)!!
        assertEquals(
            "<|fim_prefix|>abc<|fim_suffix|>xyz<|fim_middle|>",
            prompt
        )
    }

    @Test
    fun `empty suffix still wraps with fim_suffix marker`() {
        val prompt = FimPromptBuilder.build("abc", "", 100, 100)!!
        assertEquals("<|fim_prefix|>abc<|fim_suffix|><|fim_middle|>", prompt)
    }

    @Test
    fun `both blank returns null`() {
        assertNull(FimPromptBuilder.build("   ", "", 100, 100))
        assertNull(FimPromptBuilder.build("", "  \t ", 100, 100))
    }

    @Test
    fun `prefix takes tail`() {
        val prefix = "0123456789"
        val prompt = FimPromptBuilder.build(prefix, "", 3, 100)!!
        // 末尾 3 个字符 "789"
        assertTrue(prompt.contains("<|fim_prefix|>789<|fim_suffix|>"))
    }

    @Test
    fun `suffix takes head`() {
        val suffix = "abcdefghij"
        val prompt = FimPromptBuilder.build("", suffix, 100, 4)!!
        // 开头 4 个字符 "abcd"
        assertTrue(prompt.contains("<|fim_suffix|>abcd<|fim_middle|>"))
    }

    @Test
    fun `zero length caps yield empty context and null`() {
        // 长度边界:prefixChars=0 时取末尾 0 个字符 → 空串;suffix 同理。
        // 两者都空(空白)时返回 null。
        assertNull(FimPromptBuilder.build("hi", "yo", 0, 0))
        // 一侧为 0、另一侧非空时仍可拼出 prompt(空 prefix 占位)
        val prompt = FimPromptBuilder.build("hi", "yo", 0, 2)!!
        assertEquals("<|fim_prefix|><|fim_suffix|>yo<|fim_middle|>", prompt)
    }

    @Test
    fun `crlf and chinese preserved inside prompt`() {
        val prefix = "你好\r\nworld"
        val suffix = "结束"
        val prompt = FimPromptBuilder.build(prefix, suffix, 100, 100)!!
        assertEquals("<|fim_prefix|>你好\r\nworld<|fim_suffix|>结束<|fim_middle|>", prompt)
    }

    @Test
    fun `surrogate pair not split in tail truncation`() {
        // 😀 = U+1F600,两个 char 单元。prefix 末尾应保留完整 emoji。
        val emoji = "😀"
        val prefix = "x".repeat(10) + emoji
        val prompt = FimPromptBuilder.build(prefix, "", 2, 100)!!
        // 末尾 2 个 char 单元正好是 emoji 的高低代理项,应完整保留。
        assertTrue(prompt.contains("<|fim_prefix|>$emoji<|fim_suffix|>"))
    }

    // ===== 第四阶段:文件元信息与空文件补全 =====

    @Test
    fun `buildMetadata both filename and language`() {
        assertEquals("# Main.kt (kotlin)", FimPromptBuilder.buildMetadata("Main.kt", "kotlin"))
    }

    @Test
    fun `buildMetadata filename only`() {
        assertEquals("# Main.kt", FimPromptBuilder.buildMetadata("Main.kt", null))
        assertEquals("# Main.kt", FimPromptBuilder.buildMetadata("Main.kt", ""))
    }

    @Test
    fun `buildMetadata language only`() {
        assertEquals("# language: kotlin", FimPromptBuilder.buildMetadata(null, "kotlin"))
        assertEquals("# language: kotlin", FimPromptBuilder.buildMetadata("", "kotlin"))
    }

    @Test
    fun `buildMetadata both blank returns null`() {
        assertNull(FimPromptBuilder.buildMetadata(null, null))
        assertNull(FimPromptBuilder.buildMetadata("", ""))
        assertNull(FimPromptBuilder.buildMetadata("   ", "   "))
    }

    @Test
    fun `metadata inserted before prefix`() {
        val prompt = FimPromptBuilder.build(
            "val x = 1", "", 100, 100,
            metadata = "# Main.kt (kotlin)"
        )!!
        assertTrue(prompt.contains("<|fim_prefix|># Main.kt (kotlin)\nval x = 1<|fim_suffix|>"))
    }

    @Test
    fun `metadata with empty suffix still wraps with fim_suffix marker`() {
        val prompt = FimPromptBuilder.build(
            "val x = 1", "", 100, 100,
            metadata = "# Main.kt (kotlin)"
        )!!
        assertTrue(prompt.contains("<|fim_suffix|><|fim_middle|>"))
    }

    @Test
    fun `blank metadata treated as no metadata`() {
        val promptNoMeta = FimPromptBuilder.build("val x", "", 100, 100, metadata = "   ")!!
        val promptNone = FimPromptBuilder.build("val x", "", 100, 100)!!
        assertEquals(promptNone, promptNoMeta)
    }

    @Test
    fun `empty prefix and suffix with metadata only and allowMetadataOnly returns prompt`() {
        val prompt = FimPromptBuilder.build(
            "", "", 100, 100,
            metadata = "# Main.kt (kotlin)",
            allowMetadataOnly = true
        )
        assertNotNull(prompt)
        assertEquals("<|fim_prefix|># Main.kt (kotlin)\n<|fim_suffix|><|fim_middle|>", prompt)
    }

    @Test
    fun `empty prefix and suffix with metadata only but not allowed returns null`() {
        assertNull(FimPromptBuilder.build(
            "", "", 100, 100,
            metadata = "# Main.kt (kotlin)",
            allowMetadataOnly = false
        ))
    }

    @Test
    fun `empty prefix suffix no metadata and allowMetadataOnly still returns null`() {
        assertNull(FimPromptBuilder.build(
            "", "", 100, 100,
            metadata = null,
            allowMetadataOnly = true
        ))
    }

    @Test
    fun `metadata defaults preserve old behavior when not passed`() {
        // 不传 metadata/allowMetadataOnly 时与历史行为一致
        val p1 = FimPromptBuilder.build("abc", "xyz", 100, 100)!!
        assertEquals("<|fim_prefix|>abc<|fim_suffix|>xyz<|fim_middle|>", p1)
        assertNull(FimPromptBuilder.build("", "", 100, 100))
    }

    // ===== 第四阶段:跨文件上下文 =====

    @Test
    fun `crossFileContext inserted after metadata before prefix`() {
        val prompt = FimPromptBuilder.build(
            "val x = 1", "", 100, 100,
            metadata = "# Main.kt (kotlin)",
            crossFileContext = "// related symbols:\nclass Foo"
        )!!
        // 顺序:metadata → crossFile → prefix
        assertTrue(prompt.contains("<|fim_prefix|># Main.kt (kotlin)\n// related symbols:\nclass Foo\nval x = 1<|fim_suffix|>"))
    }

    @Test
    fun `crossFileContext without metadata inserted before prefix`() {
        val prompt = FimPromptBuilder.build(
            "val x = 1", "", 100, 100,
            crossFileContext = "// imports:\nimport os"
        )!!
        assertTrue(prompt.contains("<|fim_prefix|>// imports:\nimport os\nval x = 1<|fim_suffix|>"))
    }

    @Test
    fun `blank crossFileContext treated as no cross file`() {
        val p1 = FimPromptBuilder.build("val x", "", 100, 100, crossFileContext = "   ")!!
        val p2 = FimPromptBuilder.build("val x", "", 100, 100)!!
        assertEquals(p2, p1)
    }

    @Test
    fun `crossFileContext and metadata and empty file allowMetadataOnly`() {
        val prompt = FimPromptBuilder.build(
            "", "", 100, 100,
            metadata = "# Main.kt (kotlin)",
            allowMetadataOnly = true,
            crossFileContext = "// imports:\nimport os"
        )!!
        assertTrue(prompt.contains("<|fim_prefix|># Main.kt (kotlin)\n// imports:\nimport os\n<|fim_suffix|>"))
    }

    @Test
    fun `crossFileContext only without metadata or prefix on empty file returns null`() {
        // 没有 metadata,allowMetadataOnly 也没用
        assertNull(FimPromptBuilder.build(
            "", "", 100, 100,
            crossFileContext = "// imports",
            allowMetadataOnly = true
        ))
    }

    // ===== Phase 1:RAG / Graph 上下文 =====

    @Test
    fun `ragContext inserted after metadata before crossFile and prefix`() {
        val prompt = FimPromptBuilder.build(
            "val x = 1", "", 100, 100,
            metadata = "# Main.kt (kotlin)",
            ragContext = "// related code:\nfun foo()",
            crossFileContext = "// imports:\nimport os"
        )!!
        // 顺序:metadata → rag → crossFile → prefix
        assertTrue(prompt.contains("<|fim_prefix|># Main.kt (kotlin)\n// related code:\nfun foo()\n// imports:\nimport os\nval x = 1<|fim_suffix|>"))
    }

    @Test
    fun `graphContext inserted after rag before crossFile`() {
        val prompt = FimPromptBuilder.build(
            "val x = 1", "", 100, 100,
            ragContext = "// related code:\nfun foo()",
            graphContext = "// symbol graph:\nPlayer.attack"
        )!!
        // 顺序:rag → graph → prefix
        assertTrue(prompt.contains("<|fim_prefix|>// related code:\nfun foo()\n// symbol graph:\nPlayer.attack\nval x = 1<|fim_suffix|>"))
    }

    @Test
    fun `blank ragContext treated as no rag`() {
        val p1 = FimPromptBuilder.build("val x", "", 100, 100, ragContext = "   ")!!
        val p2 = FimPromptBuilder.build("val x", "", 100, 100)!!
        assertEquals(p2, p1)
    }

    @Test
    fun `blank graphContext treated as no graph`() {
        val p1 = FimPromptBuilder.build("val x", "", 100, 100, graphContext = "   ")!!
        val p2 = FimPromptBuilder.build("val x", "", 100, 100)!!
        assertEquals(p2, p1)
    }

    @Test
    fun `ragContext without metadata inserted before prefix`() {
        val prompt = FimPromptBuilder.build(
            "val x = 1", "", 100, 100,
            ragContext = "// related code:\nfun foo()"
        )!!
        assertTrue(prompt.contains("<|fim_prefix|>// related code:\nfun foo()\nval x = 1<|fim_suffix|>"))
    }

    @Test
    fun `all contexts together correct order`() {
        val prompt = FimPromptBuilder.build(
            "prefix", "suffix", 100, 100,
            metadata = "# meta",
            ragContext = "// rag",
            graphContext = "// graph",
            crossFileContext = "// cross"
        )!!
        // 顺序:metadata → rag → graph → cross → prefix
        assertTrue(prompt.contains("<|fim_prefix|># meta\n// rag\n// graph\n// cross\nprefix<|fim_suffix|>"))
    }
}
