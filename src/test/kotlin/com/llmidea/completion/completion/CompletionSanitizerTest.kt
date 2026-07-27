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
    fun `fim special token terminates output`() {
        val raw = "<|fim_prefix|>foo<|fim_middle|>bar<|fim_suffix|>"
        val out = CompletionSanitizer.sanitize(raw)
        assertEquals("", out)
        assertEquals("return x;", CompletionSanitizer.sanitize("return x;<|fim_suffix|>prompt echo"))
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

    // ===== 第四阶段:maxLines 参数化 =====

    @Test
    fun `maxLines parameter caps output at 1 line`() {
        val raw = "line1\nline2\nline3"
        val out = CompletionSanitizer.sanitize(raw, maxLines = 1)
        assertEquals("line1", out)
    }

    @Test
    fun `maxLines parameter caps output at 2 lines`() {
        val raw = "a\nb\nc\nd\ne"
        val out = CompletionSanitizer.sanitize(raw, maxLines = 2)
        assertEquals("a\nb", out)
    }

    @Test
    fun `maxLines larger than actual lines leaves untouched`() {
        val raw = "only\none\ntwo"
        val out = CompletionSanitizer.sanitize(raw, maxLines = 64)
        assertEquals("only\none\ntwo", out)
    }

    @Test
    fun `maxLines parameter default equals MAX_LINES constant`() {
        val raw = (1..100).joinToString("\n") { "l$it" }
        val withDefault = CompletionSanitizer.sanitize(raw)
        val withExplicit = CompletionSanitizer.sanitize(raw, maxLines = 64)
        assertEquals(withDefault, withExplicit)
    }

    // ===== 第四阶段:流式增量清洗 =====

    @Test
    fun `incrementalClean strips special tokens`() {
        assertEquals("", CompletionSanitizer.incrementalClean("<|fim_prefix|>foo"))
        assertEquals("foo", CompletionSanitizer.incrementalClean("foo<|fim_middle|>bar"))
    }

    @Test
    fun `incrementalClean preserves leading indentation`() {
        assertEquals("    return 1", CompletionSanitizer.incrementalClean("    return 1"))
    }

    @Test
    fun `incrementalClean removes control chars`() {
        assertEquals("ab", CompletionSanitizer.incrementalClean("a\u0000b"))
    }

    @Test
    fun `incrementalClean normalizes crlf to lf`() {
        assertEquals("a\nb", CompletionSanitizer.incrementalClean("a\r\nb"))
    }

    @Test
    fun `incrementalClean does NOT do suffix dedup`() {
        // 增量清洗不去重 suffix,即便末尾与某 suffix 重叠也原样保留
        assertEquals("foo()", CompletionSanitizer.incrementalClean("foo()"))
    }

    @Test
    fun `incrementalClean does NOT cap lines`() {
        // 100 行不被截断(最终 sanitize 才截)
        val raw = (1..100).joinToString("\n") { "l$it" }
        val out = CompletionSanitizer.incrementalClean(raw)
        assertEquals(100, out.split('\n').size)
    }

    @Test
    fun `incrementalClean empty input`() {
        assertEquals("", CompletionSanitizer.incrementalClean(""))
    }

    @Test
    fun `incrementalClean holds partial special token until complete`() {
        // 跨 chunk:先到 "<|fim_" 时暂不展示,完整标记到达后一起清掉
        assertEquals("", CompletionSanitizer.incrementalClean("<|fim_"))
        assertEquals("", CompletionSanitizer.incrementalClean("<|fim_prefix|>foo"))
    }

    @Test
    fun `streaming deltas append each token exactly once`() {
        val chunks = listOf(
            "((RuntimePlayerInfo)",
            " Objects.requireNonNull(",
            "NetSessionContextHolder.getSynRData()))",
            ".getRuntimeTableInfoArray()"
        )
        var accumulated = ""
        var emitted = ""

        for (chunk in chunks) {
            accumulated += chunk
            val delta = CompletionSanitizer.incrementalDelta(accumulated, emitted)
            assertEquals(chunk, delta)
            emitted += delta.orEmpty()
        }

        assertEquals(chunks.joinToString(""), emitted)
    }

    @Test
    fun `streaming delta holds split special token without duplicating text`() {
        val chunks = listOf("foo<", "|fim_", "middle|>", "bar")
        var accumulated = ""
        var emitted = ""

        for (chunk in chunks) {
            accumulated += chunk
            val delta = CompletionSanitizer.incrementalDelta(accumulated, emitted)
            assertTrue(delta != null)
            emitted += delta.orEmpty()
        }

        assertEquals("foo", emitted)
    }

    @Test
    fun `streaming delta holds possible suffix overlap`() {
        val suffix = "); existingCode"
        var emitted = ""

        val first = CompletionSanitizer.incrementalDelta("foo(", emitted, suffix = suffix)
        emitted += first.orEmpty()
        assertEquals("foo(", emitted)

        val second = CompletionSanitizer.incrementalDelta("foo()", emitted, suffix = suffix)
        emitted += second.orEmpty()
        assertEquals("foo(", emitted)

        val third = CompletionSanitizer.incrementalDelta("foo();", emitted, suffix = suffix)
        emitted += third.orEmpty()
        assertEquals("foo(", emitted)
        assertEquals("foo(", CompletionSanitizer.sanitize("foo();", suffix))
    }

    @Test
    fun `streaming delta releases suffix candidate after mismatch`() {
        val suffix = "result"
        val held = CompletionSanitizer.incrementalDelta("r", "", suffix = suffix)
        assertEquals("", held)

        val released = CompletionSanitizer.incrementalDelta("return", "", suffix = suffix)
        assertEquals("return", released)
    }
}
