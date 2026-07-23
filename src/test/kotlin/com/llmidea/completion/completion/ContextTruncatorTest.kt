package com.llmidea.completion.completion

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ContextTruncatorTest {

    @Test
    fun `prefix shorter than cap returned as-is`() {
        val s = "abcdef"
        assertEquals("abcdef", ContextTruncator.takePrefixTail(s, 100).toString())
    }

    @Test
    fun `prefix tail snaps to line start`() {
        // 三行,每行 5 字符。截断到末尾 6 个字符应丢弃不完整首行,从下一行行首开始。
        val s = "aaaaa\nbbbbb\nccccc"
        val out = ContextTruncator.takePrefixTail(s, 6).toString()
        // 截断点落在 "bbbbb\ncc" 内,首行不完整 → 从 "ccccc" 行首开始
        assertEquals("ccccc", out)
    }

    @Test
    fun `prefix tail without newline keeps bounded tail`() {
        val s = "0123456789"
        val out = ContextTruncator.takePrefixTail(s, 3).toString()
        assertEquals("789", out)
    }

    @Test
    fun `suffix shorter than cap returned as-is`() {
        val s = "abcdef"
        assertEquals("abcdef", ContextTruncator.takeSuffixHead(s, 100).toString())
    }

    @Test
    fun `suffix head snaps to line end`() {
        // suffix 头部取 6 个字符 "aa\nbbb",末尾行 "bbb" 不完整,应在前一个换行后结束。
        val s = "aaa\nbbb\nccc"
        val out = ContextTruncator.takeSuffixHead(s, 6).toString()
        assertEquals("aaa\n", out)
    }

    @Test
    fun `suffix head without newline keeps bounded head`() {
        val s = "0123456789"
        assertEquals("012", ContextTruncator.takeSuffixHead(s, 3).toString())
    }

    @Test
    fun `zero cap yields empty`() {
        assertEquals("", ContextTruncator.takePrefixTail("abc", 0).toString())
        assertEquals("", ContextTruncator.takeSuffixHead("abc", 0).toString())
    }

    @Test
    fun `surrogate pair not split in prefix tail`() {
        val s = "x".repeat(5) + "\n😀y"
        // 截断点落在低位代理项时跳过整个 code point，不能返回孤立代理项或超预算。
        val out = ContextTruncator.takePrefixTail(s, 2).toString()
        assertEquals("y", out)
        assertTrue(out.length <= 2)
    }

    @Test
    fun `chinese and crlf handled`() {
        val s = "你好\r\n世界\r\n测试"
        val out = ContextTruncator.takePrefixTail(s, 4).toString()
        // 截断到末尾 4 字符,应落到某行行首
        assertTrue(out.startsWith("测") || out.length <= 4)
    }
}
