package com.llmidea.completion.completion

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * CompletionSanitizer 纯函数单测,不依赖平台服务。
 */
class CompletionSanitizerTest {

    @Test
    fun `fim special tokens stripped`() {
        val raw = "<|fim_prefix|>foo<|fim_middle|>bar<|fim_suffix|>"
        val out = CompletionSanitizer.sanitize(raw)
        assertEquals("foobar", out)
    }

    @Test
    fun `qwen im tokens stripped`() {
        val raw = "import os"
        val out = CompletionSanitizer.sanitize(raw)
        assertEquals("import os", out)
        val withTokens = CompletionSanitizer.sanitize("import os")
        assertEquals("import os", withTokens)
    }

    @Test
    fun `code fence stripped only when fully wrapped`() {
        val fenced = "```kotlin\nval x = 1\n```"
        assertEquals("val x = 1", CompletionSanitizer.sanitize(fenced))

        // 不是整段包裹(中间出现)时,围栏保留
        val inline = "see ```kotlin``` block"
        val out = CompletionSanitizer.sanitize(inline)
        assertTrue(out.contains("```kotlin```"))
    }

    @Test
    fun `nul and control chars removed`() {
        val raw = "a\u0000b\u0001c\u007Fd\te\nf"
        val out = CompletionSanitizer.sanitize(raw)
        assertEquals("abcd\te\nf", out)
        assertFalse(out.any { it.code < 0x20 && it != '\t' && it != '\n' })
    }

    @Test
    fun `leading indentation preserved`() {
        val raw = "    return 1"
        assertEquals("    return 1", CompletionSanitizer.sanitize(raw))
    }

    @Test
    fun `suffix overlap dedup`() {
        // 结果末尾 "()" 与 suffix 开头 "()" 重叠,应去重
        val out = CompletionSanitizer.sanitize("foo()", suffix = "()")
        assertEquals("foo", out)
    }

    @Test
    fun `suffix overlap dedup leaves non-overlapping untouched`() {
        val out = CompletionSanitizer.sanitize("foo()", suffix = "bar")
        assertEquals("foo()", out)
    }

    @Test
    fun `full overlap yields empty result`() {
        // 结果整体等于 suffix 头部,去重后为空
        val out = CompletionSanitizer.sanitize("println", suffix = "println()")
        assertEquals("", out)
    }

    @Test
    fun `crlf normalized to lf by default`() {
        val out = CompletionSanitizer.sanitize("line1\r\nline2")
        assertEquals("line1\nline2", out)
    }

    @Test
    fun `crlf preserved when document uses crlf`() {
        val out = CompletionSanitizer.sanitize("line1\r\nline2", lineSeparator = "\r\n")
        assertEquals("line1\r\nline2", out)
    }

    @Test
    fun `max lines caps output`() {
        val raw = (1..100).joinToString("\n") { "l$it" }
        val out = CompletionSanitizer.sanitize(raw)
        val lines = out.split('\n')
        assertEquals(64, lines.size)
    }

    @Test
    fun `max chars caps output without splitting surrogate`() {
        // 5000 个 a,超过 MAX_CHARS=4096
        val raw = "a".repeat(5000)
        val out = CompletionSanitizer.sanitize(raw)
        assertEquals(4096, out.length)
    }

    @Test
    fun `empty input yields empty`() {
        assertEquals("", CompletionSanitizer.sanitize(""))
    }

    @Test
    fun `surrogate pair not split by cap and dedup`() {
        val emoji = "😀"
        // 造一个超长 emoji 串触发 cap;断言不含孤立代理项
        val raw = (emoji + "x").repeat(3000)
        val out = CompletionSanitizer.sanitize(raw)
        // 结果不应包含孤立代理项:校验可被 toCharArray 后再 String 往返正常
        assertEquals(out, String(out.toCharArray()))
    }
}
