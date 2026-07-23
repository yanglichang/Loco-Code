package com.llmidea.completion.config

import com.intellij.openapi.options.ConfigurationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * CompletionSettingsValidator 单测。校验非法输入应抛 ConfigurationException 且消息指明字段。
 */
class CompletionSettingsValidatorTest {

    private val valid = listOf(
        "http://127.0.0.1:8080", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
        "MULTI_LINE", "64", "NONE", "2000", "", "",
        "LLAMA_CPP", "", "https://api.deepseek.com", "deepseek-v4-flash",
        "false", "2000", "false", "1000", "bge-small", "false",
        "8089", "true",
        "false", "3", "false", "true"
    )

    private fun validate(vararg args: String) =
        CompletionSettingsValidator.validate(
            args[0], args[1], args[2], args[3], args[4], args[5], args[6], args[7], args[8],
            args[9], args[10], args[11], args[12],
            if (args.size > 13) args[13] else "",
            if (args.size > 14) args[14] else "",
            if (args.size > 15) args[15] else "LLAMA_CPP",
            if (args.size > 16) args[16] else "",
            if (args.size > 17) args[17] else "https://api.deepseek.com",
            if (args.size > 18) args[18] else "deepseek-v4-flash",
            if (args.size > 19) args[19].toBoolean() else false,
            if (args.size > 20) args[20] else "2000",
            if (args.size > 21) args[21].toBoolean() else false,
            if (args.size > 22) args[22] else "1000",
            if (args.size > 23) args[23] else "bge-small",
            if (args.size > 24) args[24].toBoolean() else false,
            if (args.size > 25) args[25] else "8089",
            if (args.size > 26) args[26].toBoolean() else true,
            // Phase 2:多候选 + Ranker
            if (args.size > 27) args[27].toBoolean() else false,
            if (args.size > 28) args[28] else "3",
            if (args.size > 29) args[29].toBoolean() else false,
            if (args.size > 30) args[30].toBoolean() else true
        )

    @Test
    fun `valid input returns normalized values`() {
        val r = validate(*valid.toTypedArray())
        assertEquals("http://127.0.0.1:8080", r.serverUrl)
        assertEquals(0.0, r.temperature)
        assertEquals(64, r.nPredict)
        assertEquals(300, r.debounceMs)
        assertEquals(6000, r.prefixChars)
        assertEquals(2000, r.suffixChars)
        assertEquals(28000, r.contextChars)
        assertEquals(200000, r.maxFileChars)
        assertEquals("", r.disabledLanguages)
        assertEquals("MULTI_LINE", r.completionMode)
        assertEquals(64, r.maxNewLines)
        assertEquals("NONE", r.crossFileContext)
        assertEquals(2000, r.crossFileMaxChars)
    }

    @Test
    fun `https url accepted`() {
        val r = validate("https://example.com:443/path", "0.2", "128", "200", "100", "50", "28000", "200000", "",
            "SINGLE_LINE", "32", "IMPORTS", "1000")
        assertEquals("https://example.com:443/path", r.serverUrl)
        assertEquals("SINGLE_LINE", r.completionMode)
        assertEquals(32, r.maxNewLines)
        assertEquals("IMPORTS", r.crossFileContext)
        assertEquals(1000, r.crossFileMaxChars)
    }

    @Test
    fun `empty url rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("", "0.0", "64", "300", "6000", "2000", "28000", "200000", "", "MULTI_LINE", "64", "NONE", "2000")
        }
        assertTrue(e.message!!.contains("Server URL"))
    }

    @Test
    fun `non http scheme rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("ftp://host", "0.0", "64", "300", "6000", "2000", "28000", "200000", "", "MULTI_LINE", "64", "NONE", "2000")
        }
        assertTrue(e.message!!.contains("Server URL"))
    }

    @Test
    fun `relative url without host rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("not-a-url", "0.0", "64", "300", "6000", "2000", "28000", "200000", "", "MULTI_LINE", "64", "NONE", "2000")
        }
        assertTrue(e.message!!.contains("Server URL"))
    }

    @Test
    fun `temperature NaN rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "NaN", "64", "300", "6000", "2000", "28000", "200000", "", "MULTI_LINE", "64", "NONE", "2000")
        }
        assertTrue(e.message!!.contains("Temperature"))
    }

    @Test
    fun `temperature out of range rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "5.0", "64", "300", "6000", "2000", "28000", "200000", "", "MULTI_LINE", "64", "NONE", "2000")
        }
        assertTrue(e.message!!.contains("Temperature"))
    }

    @Test
    fun `temperature at max boundary accepted`() {
        val r = validate("http://h:1", "2.0", "64", "300", "6000", "2000", "28000", "200000", "", "MULTI_LINE", "64", "NONE", "2000")
        assertEquals(2.0, r.temperature)
    }

    @Test
    fun `nPredict below minimum rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "0", "300", "6000", "2000", "28000", "200000", "", "MULTI_LINE", "64", "NONE", "2000")
        }
        assertTrue(e.message!!.contains("n_predict"))
    }

    @Test
    fun `nPredict non-integer rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "abc", "300", "6000", "2000", "28000", "200000", "", "MULTI_LINE", "64", "NONE", "2000")
        }
        assertTrue(e.message!!.contains("n_predict"))
    }

    @Test
    fun `debounce negative rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "-1", "6000", "2000", "28000", "200000", "", "MULTI_LINE", "64", "NONE", "2000")
        }
        assertTrue(e.message!!.contains("Debounce"))
    }

    @Test
    fun `prefix chars negative rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "-5", "2000", "28000", "200000", "", "MULTI_LINE", "64", "NONE", "2000")
        }
        assertTrue(e.message!!.contains("Prefix chars"))
    }

    @Test
    fun `both prefix and suffix zero rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "0", "0", "28000", "200000", "", "MULTI_LINE", "64", "NONE", "2000")
        }
        assertTrue(e.message!!.contains("同时为 0"))
    }

    @Test
    fun `zero prefix with positive suffix accepted`() {
        val r = validate("http://h:1", "0.0", "64", "300", "0", "100", "28000", "200000", "", "MULTI_LINE", "64", "NONE", "2000")
        assertEquals(0, r.prefixChars)
        assertEquals(100, r.suffixChars)
    }

    @Test
    fun `context chars out of range rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "-1", "200000", "", "MULTI_LINE", "64", "NONE", "2000")
        }
        assertTrue(e.message!!.contains("Context chars"))
    }

    @Test
    fun `context chars non-integer rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "xx", "200000", "", "MULTI_LINE", "64", "NONE", "2000")
        }
        assertTrue(e.message!!.contains("Context chars"))
    }

    @Test
    fun `max file chars out of range rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "-1", "", "MULTI_LINE", "64", "NONE", "2000")
        }
        assertTrue(e.message!!.contains("Max file chars"))
    }

    @Test
    fun `disabled languages with invalid chars rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "markdown;rm",
                "MULTI_LINE", "64", "NONE", "2000")
        }
        assertTrue(e.message!!.contains("禁用语言"))
    }

    @Test
    fun `disabled languages list accepted`() {
        val r = validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "markdown, text",
            "MULTI_LINE", "64", "NONE", "2000")
        assertTrue(r.disabledLanguages.contains("markdown"))
        assertTrue(r.disabledLanguages.contains("text"))
    }

    // ===== 第四阶段:补全模式与最大行数校验 =====

    @Test
    fun `single line mode accepted`() {
        val r = validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
            "SINGLE_LINE", "8", "NONE", "2000")
        assertEquals("SINGLE_LINE", r.completionMode)
        assertEquals(8, r.maxNewLines)
    }

    @Test
    fun `multi line mode accepted`() {
        val r = validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
            "MULTI_LINE", "64", "NONE", "2000")
        assertEquals("MULTI_LINE", r.completionMode)
    }

    @Test
    fun `invalid completion mode rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
                "FULL_LINE", "64", "NONE", "2000")
        }
        assertTrue(e.message!!.contains("Completion mode"))
    }

    @Test
    fun `lowercase single line mode rejected (case-sensitive)`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
                "single_line", "64", "NONE", "2000")
        }
        assertTrue(e.message!!.contains("Completion mode"))
    }

    @Test
    fun `max new lines non-integer rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
                "MULTI_LINE", "abc", "NONE", "2000")
        }
        assertTrue(e.message!!.contains("Max new lines"))
    }

    @Test
    fun `max new lines below minimum rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
                "MULTI_LINE", "0", "NONE", "2000")
        }
        assertTrue(e.message!!.contains("Max new lines"))
    }

    @Test
    fun `max new lines above maximum rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
                "MULTI_LINE", "501", "NONE", "2000")
        }
        assertTrue(e.message!!.contains("Max new lines"))
    }

    @Test
    fun `max new lines at minimum boundary accepted`() {
        val r = validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
            "MULTI_LINE", "1", "NONE", "2000")
        assertEquals(1, r.maxNewLines)
    }

    @Test
    fun `max new lines at maximum boundary accepted`() {
        val r = validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
            "MULTI_LINE", "500", "NONE", "2000")
        assertEquals(500, r.maxNewLines)
    }

    // ===== 第四阶段:跨文件上下文校验 =====

    @Test
    fun `cross file context NONE accepted`() {
        val r = validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
            "MULTI_LINE", "64", "NONE", "0")
        assertEquals("NONE", r.crossFileContext)
        assertEquals(0, r.crossFileMaxChars)
    }

    @Test
    fun `cross file context IMPORTS accepted`() {
        val r = validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
            "MULTI_LINE", "64", "IMPORTS", "3000")
        assertEquals("IMPORTS", r.crossFileContext)
        assertEquals(3000, r.crossFileMaxChars)
    }

    @Test
    fun `cross file context SYMBOLS accepted`() {
        val r = validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
            "MULTI_LINE", "64", "SYMBOLS", "1500")
        assertEquals("SYMBOLS", r.crossFileContext)
        assertEquals(1500, r.crossFileMaxChars)
    }

    @Test
    fun `cross file context invalid value rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
                "MULTI_LINE", "64", "FULL_FILE", "2000")
        }
        assertTrue(e.message!!.contains("Cross-file context"))
    }

    @Test
    fun `cross file max chars non-integer rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
                "MULTI_LINE", "64", "IMPORTS", "abc")
        }
        assertTrue(e.message!!.contains("Cross-file max chars"))
    }

    @Test
    fun `cross file max chars negative rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
                "MULTI_LINE", "64", "IMPORTS", "-1")
        }
        assertTrue(e.message!!.contains("Cross-file max chars"))
    }

    @Test
    fun `cross file max chars above maximum rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
                "MULTI_LINE", "64", "IMPORTS", "20001")
        }
        assertTrue(e.message!!.contains("Cross-file max chars"))
    }

    @Test
    fun `cross file max chars at maximum boundary accepted`() {
        val r = validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
            "MULTI_LINE", "64", "IMPORTS", "20000")
        assertEquals(20000, r.crossFileMaxChars)
    }

    // ===== 启停脚本路径 =====

    @Test
    fun `empty script paths accepted`() {
        val r = validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
            "MULTI_LINE", "64", "NONE", "2000", "", "")
        assertEquals("", r.startScriptPath)
        assertEquals("", r.stopScriptPath)
    }

    @Test
    fun `script paths trimmed`() {
        val r = validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
            "MULTI_LINE", "64", "NONE", "2000", "  /path/to/start.sh  ", "  /path/to/stop.sh  ")
        assertEquals("/path/to/start.sh", r.startScriptPath)
        assertEquals("/path/to/stop.sh", r.stopScriptPath)
    }

    @Test
    fun `only start script path accepted`() {
        val r = validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
            "MULTI_LINE", "64", "NONE", "2000", "C:\\scripts\\start.bat", "")
        assertEquals("C:\\scripts\\start.bat", r.startScriptPath)
        assertEquals("", r.stopScriptPath)
    }

    @Test
    fun `only stop script path accepted`() {
        val r = validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
            "MULTI_LINE", "64", "NONE", "2000", "", "/home/user/stop.sh")
        assertEquals("", r.startScriptPath)
        assertEquals("/home/user/stop.sh", r.stopScriptPath)
    }

    // ===== Phase 1:RAG / Graph 校验 =====

    @Test
    fun `rag enabled with valid max chars accepted`() {
        val r = validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
            "MULTI_LINE", "64", "NONE", "2000", "", "",
            "LLAMA_CPP", "", "https://api.deepseek.com", "deepseek-v4-flash",
            "true", "3000", "false", "500", "bge-small", "true")
        assertTrue(r.ragEnabled)
        assertEquals(3000, r.ragMaxChars)
        assertTrue(r.autoIndex)
    }

    @Test
    fun `rag max chars non-integer rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
                "MULTI_LINE", "64", "NONE", "2000", "", "",
                "LLAMA_CPP", "", "https://api.deepseek.com", "deepseek-v4-flash",
                "true", "abc", "false", "1000", "bge-small", "false")
        }
        assertTrue(e.message!!.contains("RAG max chars"))
    }

    @Test
    fun `rag max chars negative rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
                "MULTI_LINE", "64", "NONE", "2000", "", "",
                "LLAMA_CPP", "", "https://api.deepseek.com", "deepseek-v4-flash",
                "true", "-1", "false", "1000", "bge-small", "false")
        }
        assertTrue(e.message!!.contains("RAG max chars"))
    }

    @Test
    fun `rag max chars above maximum rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
                "MULTI_LINE", "64", "NONE", "2000", "", "",
                "LLAMA_CPP", "", "https://api.deepseek.com", "deepseek-v4-flash",
                "true", "10001", "false", "1000", "bge-small", "false")
        }
        assertTrue(e.message!!.contains("RAG max chars"))
    }

    @Test
    fun `graph max chars non-integer rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
                "MULTI_LINE", "64", "NONE", "2000", "", "",
                "LLAMA_CPP", "", "https://api.deepseek.com", "deepseek-v4-flash",
                "false", "2000", "true", "xyz", "bge-small", "false")
        }
        assertTrue(e.message!!.contains("Graph max chars"))
    }

    @Test
    fun `graph max chars negative rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
                "MULTI_LINE", "64", "NONE", "2000", "", "",
                "LLAMA_CPP", "", "https://api.deepseek.com", "deepseek-v4-flash",
                "false", "2000", "true", "-5", "bge-small", "false")
        }
        assertTrue(e.message!!.contains("Graph max chars"))
    }

    @Test
    fun `embedding model trimmed`() {
        val r = validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
            "MULTI_LINE", "64", "NONE", "2000", "", "",
            "LLAMA_CPP", "", "https://api.deepseek.com", "deepseek-v4-flash",
            "false", "2000", "false", "1000", "  bge-large  ", "false")
        assertEquals("bge-large", r.embeddingModel)
    }

    // ===== Phase 1:embedding server 端口校验 =====

    @Test
    fun `embedding port non-integer rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
                "MULTI_LINE", "64", "NONE", "2000", "", "",
                "LLAMA_CPP", "", "https://api.deepseek.com", "deepseek-v4-flash",
                "false", "2000", "false", "1000", "bge-small", "false",
                "abc", "true")
        }
        assertTrue(e.message!!.contains("Embedding 端口"))
    }

    @Test
    fun `embedding port below minimum rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
                "MULTI_LINE", "64", "NONE", "2000", "", "",
                "LLAMA_CPP", "", "https://api.deepseek.com", "deepseek-v4-flash",
                "false", "2000", "false", "1000", "bge-small", "false",
                "80", "true")
        }
        assertTrue(e.message!!.contains("Embedding 端口"))
    }

    @Test
    fun `embedding port valid accepted`() {
        val r = validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
            "MULTI_LINE", "64", "NONE", "2000", "", "",
            "LLAMA_CPP", "", "https://api.deepseek.com", "deepseek-v4-flash",
            "false", "2000", "false", "1000", "bge-small", "false",
            "8089", "true")
        assertEquals(8089, r.embeddingPort)
        assertTrue(r.autoStartEmbedding)
    }

    // ===== Phase 2:多候选 + Ranker 校验 =====

    @Test
    fun `multi candidate enabled with valid count accepted`() {
        val r = validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
            "MULTI_LINE", "64", "NONE", "2000", "", "",
            "LLAMA_CPP", "", "https://api.deepseek.com", "deepseek-v4-flash",
            "false", "2000", "false", "1000", "bge-small", "false",
            "8089", "true",
            "true", "3", "true", "true")
        assertTrue(r.multiCandidateEnabled)
        assertEquals(3, r.numCandidates)
        assertTrue(r.rankerEnabled)
        assertTrue(r.rankerByLogprobs)
    }

    @Test
    fun `multi candidate disabled by default accepted`() {
        val r = validate(*valid.toTypedArray())
        assertFalse(r.multiCandidateEnabled)
        assertEquals(3, r.numCandidates)
        assertFalse(r.rankerEnabled)
        assertTrue(r.rankerByLogprobs)
    }

    @Test
    fun `num candidates non-integer rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
                "MULTI_LINE", "64", "NONE", "2000", "", "",
                "LLAMA_CPP", "", "https://api.deepseek.com", "deepseek-v4-flash",
                "false", "2000", "false", "1000", "bge-small", "false",
                "8089", "true",
                "true", "abc", "false", "true")
        }
        assertTrue(e.message!!.contains("候选数量"))
    }

    @Test
    fun `num candidates below minimum rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
                "MULTI_LINE", "64", "NONE", "2000", "", "",
                "LLAMA_CPP", "", "https://api.deepseek.com", "deepseek-v4-flash",
                "false", "2000", "false", "1000", "bge-small", "false",
                "8089", "true",
                "true", "1", "false", "true")
        }
        assertTrue(e.message!!.contains("候选数量"))
    }

    @Test
    fun `num candidates above maximum rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
                "MULTI_LINE", "64", "NONE", "2000", "", "",
                "LLAMA_CPP", "", "https://api.deepseek.com", "deepseek-v4-flash",
                "false", "2000", "false", "1000", "bge-small", "false",
                "8089", "true",
                "true", "6", "false", "true")
        }
        assertTrue(e.message!!.contains("候选数量"))
    }

    @Test
    fun `num candidates at minimum boundary accepted`() {
        val r = validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
            "MULTI_LINE", "64", "NONE", "2000", "", "",
            "LLAMA_CPP", "", "https://api.deepseek.com", "deepseek-v4-flash",
            "false", "2000", "false", "1000", "bge-small", "false",
            "8089", "true",
            "true", "2", "false", "false")
        assertEquals(2, r.numCandidates)
    }

    @Test
    fun `num candidates at maximum boundary accepted`() {
        val r = validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "",
            "MULTI_LINE", "64", "NONE", "2000", "", "",
            "LLAMA_CPP", "", "https://api.deepseek.com", "deepseek-v4-flash",
            "false", "2000", "false", "1000", "bge-small", "false",
            "8089", "true",
            "true", "5", "false", "false")
        assertEquals(5, r.numCandidates)
    }
}
