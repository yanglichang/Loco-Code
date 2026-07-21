package com.llmidea.completion.completion

import kotlin.test.Test
import kotlin.test.assertEquals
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
}
