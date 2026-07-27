package com.llmidea.completion.completion

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RepetitionSanitizerTest {

    private fun sanitize(raw: String): String =
        CompletionSanitizer.sanitize(raw, suffix = "", lineSeparator = "\n", maxLines = 64)

    @Test
    fun `repeated merge blocks are truncated`() {
        // 模拟退化输出:同一个块重复多次
        val block = """PlayerEmailMergeRData merge = new PlayerEmailMergeRData();
        merge.setId(playerEmailRuntime.getId());
        merge.setPlayerId(playerEmailRuntime.getPlayerId());
        merge.setEmailId(playerEmailRuntime.getEmailId());
        merge.setIsRead(playerEmailRuntime.getIsRead());"""

        val raw = (0 until 5).joinToString("\n") { block }
        val result = sanitize(raw)

        // 结果应该远小于输入(只保留第一次出现的块)
        assertTrue(result.length < raw.length, "重复内容应被截断: result=${result.length} raw=${raw.length}")
        // 第一行只出现 1 次
        val lines = result.split('\n')
        val firstLine = "PlayerEmailMergeRData merge = new PlayerEmailMergeRData();"
        val count = lines.count { it.trim() == firstLine.trim() }
        assertEquals(1, count, "应只保留1次,实际 $count 次")
    }

    @Test
    fun `progressive repetition is truncated`() {
        // 模拟你贴的退化输出:每行前面不断粘贴更多文本
        val raw = """PlayerEmailMergeRData merge = new PlayerEmailMergeRData();
        merge.setId(playerEmailRuntime.getId());
        merge.setPlayerId(playerEmailRuntime.getPlayerId());
       PlayerEmailMergeRData merge = new PlayerEmailMergeRData();
        merge.setId(playerEmailRuntime.getId());
        merge.setPlayerId(playerEmailRuntime.getPlayerId());
        merge.setEmailId(playerEmailRuntime.getEmailId());
       PlayerEmailMergeRData merge = new PlayerEmailMergeRData();
        merge.setId(playerEmailRuntime.getId());
        merge.setPlayerId(playerEmailRuntime.getPlayerId());
        merge.setEmailId(playerEmailRuntime.getEmailId());
        merge.setIsRead(playerEmailRuntime.getIsRead());"""

        val result = sanitize(raw)

        // 应该截断到第一次重复之前
        val lines = result.split('\n')
        // 第一行不应该出现超过1次
        val firstLine = "PlayerEmailMergeRData merge = new PlayerEmailMergeRData();"
        val count = lines.count { it.trim() == firstLine.trim() }
        assertEquals(1, count, "渐进式重复也应截断,第一行应只出现1次,实际 $count")
    }

    @Test
    fun `normal code without repetition is preserved`() {
        val raw = """merge.setId(1);
merge.setPlayerId(2);
merge.setEmailId(3);
merge.setIsRead(1);
merge.setIsHasProp(0);
merge.setReceive(100);"""
        val result = sanitize(raw)
        assertEquals(raw, result, "无重复的代码不应被截断")
    }

    @Test
    fun `short repeated lines are preserved`() {
        val raw = "merge.setId(x);\nmerge.setId(x);\nmerge.setId(x);"
        val result = sanitize(raw)
        assertEquals(raw, result)
    }

    @Test
    fun `normal repeated braces do not truncate code`() {
        val raw = """if (first) {
    handleFirst();
}
if (second) {
    handleSecond();
}
return result;"""
        assertEquals(raw, sanitize(raw))
    }

    @Test
    fun `suffix similarity repetition truncated`() {
        // 多行不同前缀但相同后缀(分号前的内容一样)
        val raw = """merge.setIsOpenTime(playerEmailRuntime.getIsOpenTime());
        merge.setIsOpenType(playerEmailRuntime.getIsOpenType());
        merge.setIsOpenTime(playerEmailRuntime.getIsOpenTime());
        merge.setIsOpenType(playerEmailRuntime.getIsOpenType());
        merge.setIsOpenTime(playerEmailRuntime.getIsOpenTime());"""
        val result = sanitize(raw)
        // 应该被截断
        assertTrue(result.length < raw.length, "后缀相似重复应被截断")
    }

    @Test
    fun `inline character degeneration is truncated`() {
        // 模拟你贴的行内退化输出
        val raw = "PlayerPlayerEmailPlayerEmailMergePlayerEmailMergeRDataPlayerEmailMergeRData merge = new PlayerEmailMergeRData();"
        val result = sanitize(raw)
        println("=== inline degeneration result ===")
        println("input:  $raw")
        println("output: $result")
        assertTrue(result.length < raw.length, "行内字符退化应被截断")
    }

    @Test
    fun `inline prefix repetition is truncated`() {
        // 渐进式前缀重复
        val raw = "PlayerEmailPlayerEmailMergePlayerEmailMergeRDataPlayerEmailMergeRData merge = new PlayerEmailMergeRData();"
        val result = sanitize(raw)
        println("=== inline prefix repetition result ===")
        println("input:  $raw")
        println("output: $result")
        assertTrue(result.length < raw.length, "渐进式前缀重复应被截断")
    }
}
