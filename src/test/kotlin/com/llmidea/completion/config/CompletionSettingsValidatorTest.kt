package com.llmidea.completion.config

import com.intellij.openapi.options.ConfigurationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * CompletionSettingsValidator 单测。校验非法输入应抛 ConfigurationException 且消息指明字段。
 */
class CompletionSettingsValidatorTest {

    private val valid = listOf(
        "http://127.0.0.1:8080", "0.0", "64", "300", "6000", "2000", "28000", "200000", ""
    )

    private fun validate(vararg args: String) =
        CompletionSettingsValidator.validate(args[0], args[1], args[2], args[3], args[4], args[5], args[6], args[7], args[8])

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
    }

    @Test
    fun `https url accepted`() {
        val r = validate("https://example.com:443/path", "0.2", "128", "200", "100", "50", "28000", "200000", "")
        assertEquals("https://example.com:443/path", r.serverUrl)
    }

    @Test
    fun `empty url rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("", "0.0", "64", "300", "6000", "2000", "28000", "200000", "")
        }
        assertTrue(e.message!!.contains("Server URL"))
    }

    @Test
    fun `non http scheme rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("ftp://host", "0.0", "64", "300", "6000", "2000", "28000", "200000", "")
        }
        assertTrue(e.message!!.contains("Server URL"))
    }

    @Test
    fun `relative url without host rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("not-a-url", "0.0", "64", "300", "6000", "2000", "28000", "200000", "")
        }
        assertTrue(e.message!!.contains("Server URL"))
    }

    @Test
    fun `temperature NaN rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "NaN", "64", "300", "6000", "2000", "28000", "200000", "")
        }
        assertTrue(e.message!!.contains("Temperature"))
    }

    @Test
    fun `temperature out of range rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "5.0", "64", "300", "6000", "2000", "28000", "200000", "")
        }
        assertTrue(e.message!!.contains("Temperature"))
    }

    @Test
    fun `temperature at max boundary accepted`() {
        val r = validate("http://h:1", "2.0", "64", "300", "6000", "2000", "28000", "200000", "")
        assertEquals(2.0, r.temperature)
    }

    @Test
    fun `nPredict below minimum rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "0", "300", "6000", "2000", "28000", "200000", "")
        }
        assertTrue(e.message!!.contains("n_predict"))
    }

    @Test
    fun `nPredict non-integer rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "abc", "300", "6000", "2000", "28000", "200000", "")
        }
        assertTrue(e.message!!.contains("n_predict"))
    }

    @Test
    fun `debounce negative rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "-1", "6000", "2000", "28000", "200000", "")
        }
        assertTrue(e.message!!.contains("Debounce"))
    }

    @Test
    fun `prefix chars negative rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "-5", "2000", "28000", "200000", "")
        }
        assertTrue(e.message!!.contains("Prefix chars"))
    }

    @Test
    fun `both prefix and suffix zero rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "0", "0", "28000", "200000", "")
        }
        assertTrue(e.message!!.contains("同时为 0"))
    }

    @Test
    fun `zero prefix with positive suffix accepted`() {
        val r = validate("http://h:1", "0.0", "64", "300", "0", "100", "28000", "200000", "")
        assertEquals(0, r.prefixChars)
        assertEquals(100, r.suffixChars)
    }

    @Test
    fun `context chars out of range rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "-1", "200000", "")
        }
        assertTrue(e.message!!.contains("Context chars"))
    }

    @Test
    fun `context chars non-integer rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "xx", "200000", "")
        }
        assertTrue(e.message!!.contains("Context chars"))
    }

    @Test
    fun `max file chars out of range rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "-1", "")
        }
        assertTrue(e.message!!.contains("Max file chars"))
    }

    @Test
    fun `disabled languages with invalid chars rejected`() {
        val e = assertFailsWith<ConfigurationException> {
            validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "markdown;rm")
        }
        assertTrue(e.message!!.contains("禁用语言"))
    }

    @Test
    fun `disabled languages list accepted`() {
        val r = validate("http://h:1", "0.0", "64", "300", "6000", "2000", "28000", "200000", "markdown, text")
        assertTrue(r.disabledLanguages.contains("markdown"))
        assertTrue(r.disabledLanguages.contains("text"))
    }
}
