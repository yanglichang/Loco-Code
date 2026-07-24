package com.llmidea.completion.completion

import com.llmidea.completion.config.CompletionSettings

internal enum class ResolvedCompletionMode {
    SINGLE_LINE,
    MULTI_LINE
}

internal enum class ScopeConfidence {
    HIGH,
    MEDIUM,
    LOW
}

internal data class CompletionScopeInput(
    val languageId: String,
    val currentLineBeforeCursor: String,
    val currentLineAfterCursor: String,
    val previousNonBlankLine: String,
    val manualTrigger: Boolean = false
)

internal data class CompletionScopeDecision(
    val strategy: String,
    val mode: ResolvedCompletionMode,
    val reason: String,
    val confidence: ScopeConfidence
)

internal data class CompletionExecutionPolicy(
    val decision: CompletionScopeDecision,
    val nPredict: Int,
    val maxLines: Int,
    val stopTokens: List<String>
) {
    companion object {
        private const val SINGLE_LINE_MAX_PREDICT = 96

        fun create(
            decision: CompletionScopeDecision,
            configuredNPredict: Int,
            configuredMaxLines: Int
        ): CompletionExecutionPolicy =
            if (decision.mode == ResolvedCompletionMode.SINGLE_LINE) {
                CompletionExecutionPolicy(
                    decision = decision,
                    nPredict = minOf(configuredNPredict, SINGLE_LINE_MAX_PREDICT),
                    maxLines = 1,
                    stopTokens = listOf("\n")
                )
            } else {
                CompletionExecutionPolicy(
                    decision = decision,
                    nPredict = configuredNPredict,
                    maxLines = configuredMaxLines,
                    stopTokens = emptyList()
                )
            }
    }
}

/**
 * 轻量、语言感知的补全范围分类器。
 *
 * 只读取当前行与上一条非空行，不扫描 PSI 或完整文件。规则按强信号优先；
 * 不明确时保守返回单行，避免一次自动触发生成大段无关代码。
 */
internal object CompletionScopeClassifier {

    private val importLike = Regex("""^(import|package|using|include|from)\b""", RegexOption.IGNORE_CASE)
    private val expressionLike = Regex("""^(return|throw|yield|raise|assert)\b""", RegexOption.IGNORE_CASE)
    private val declarationHeader = Regex(
        """^(?:(?:public|private|protected|internal|static|final|open|abstract|async|suspend)\s+)*""" +
            """(?:fun|function|def|class|interface|enum|record|struct|if|for|while|switch|when|try|catch)\b.*[)]\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val typedMethodHeader = Regex(
        """^(?:(?:public|private|protected|internal|static|final|abstract|async|virtual|override)\s+)*""" +
            """(?:[\w<>\[\],.?]+\s+)+\w+\s*\([^;{}]*\)\s*$"""
    )
    private val pythonBlockHeader = Regex(
        """^(?:async\s+def|def|class|if|elif|else|for|while|try|except|finally|with|match|case)\b.*:\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val assignment = Regex("""(^|[^=!<>])=($|[^=])""")
    private val pythonLanguages = setOf("python", "pythoncore")

    fun classify(strategy: String, input: CompletionScopeInput): CompletionScopeDecision {
        if (strategy == CompletionSettings.SINGLE_LINE_MODE) {
            return decision(strategy, ResolvedCompletionMode.SINGLE_LINE, "forced_single", ScopeConfidence.HIGH)
        }
        if (strategy == CompletionSettings.MULTI_LINE_MODE) {
            return decision(strategy, ResolvedCompletionMode.MULTI_LINE, "forced_multi", ScopeConfidence.HIGH)
        }

        val before = input.currentLineBeforeCursor
        val trimmed = before.trim()
        val afterTrimmed = input.currentLineAfterCursor.trim()
        val previous = input.previousNonBlankLine.trim()
        val language = input.languageId.lowercase()

        if (input.manualTrigger && trimmed.isEmpty() && previous.isEmpty() && afterTrimmed.isEmpty()) {
            return decision(strategy, ResolvedCompletionMode.MULTI_LINE, "empty_file_manual", ScopeConfidence.HIGH)
        }

        if (trimmed.startsWith("/**") || trimmed.startsWith("/*") || trimmed.endsWith("/**")) {
            return decision(strategy, ResolvedCompletionMode.MULTI_LINE, "block_comment_start", ScopeConfidence.HIGH)
        }
        if (trimmed.startsWith("//") || trimmed.startsWith("#")) {
            return decision(strategy, ResolvedCompletionMode.SINGLE_LINE, "line_comment", ScopeConfidence.HIGH)
        }

        val lexicalState = scanLexicalState(before)
        if (lexicalState.inString) {
            return decision(strategy, ResolvedCompletionMode.SINGLE_LINE, "inside_string", ScopeConfidence.HIGH)
        }

        // 光标位于已有代码中间时通常只需补当前表达式。空行位于 `}` 前是代码块填充例外。
        if (afterTrimmed.isNotEmpty() && !(trimmed.isEmpty() && afterTrimmed.startsWith("}"))) {
            return decision(strategy, ResolvedCompletionMode.SINGLE_LINE, "same_line_suffix", ScopeConfidence.HIGH)
        }

        if (lexicalState.parenthesisDepth > 0 || lexicalState.bracketDepth > 0) {
            return decision(strategy, ResolvedCompletionMode.SINGLE_LINE, "inside_arguments", ScopeConfidence.HIGH)
        }

        if (importLike.containsMatchIn(trimmed)) {
            return decision(strategy, ResolvedCompletionMode.SINGLE_LINE, "import_or_package", ScopeConfidence.HIGH)
        }
        if (expressionLike.containsMatchIn(trimmed)) {
            return decision(strategy, ResolvedCompletionMode.SINGLE_LINE, "inline_expression", ScopeConfidence.HIGH)
        }

        if (trimmed.endsWith("{") || trimmed.endsWith("=>")) {
            return decision(strategy, ResolvedCompletionMode.MULTI_LINE, "after_block_start", ScopeConfidence.HIGH)
        }
        if (language in pythonLanguages && pythonBlockHeader.matches(trimmed)) {
            return decision(strategy, ResolvedCompletionMode.MULTI_LINE, "language_block_header", ScopeConfidence.HIGH)
        }
        if (declarationHeader.matches(trimmed) || typedMethodHeader.matches(trimmed)) {
            return decision(strategy, ResolvedCompletionMode.MULTI_LINE, "declaration_header", ScopeConfidence.MEDIUM)
        }

        if (trimmed.isEmpty() && (previous.endsWith("{") || previous.endsWith("=>"))) {
            return decision(strategy, ResolvedCompletionMode.MULTI_LINE, "indented_block_line", ScopeConfidence.HIGH)
        }
        if (trimmed.isEmpty() && language in pythonLanguages && pythonBlockHeader.matches(previous)) {
            return decision(strategy, ResolvedCompletionMode.MULTI_LINE, "indented_language_block", ScopeConfidence.HIGH)
        }

        if (assignment.containsMatchIn(trimmed) || endsWithContinuationOperator(trimmed)) {
            return decision(strategy, ResolvedCompletionMode.SINGLE_LINE, "inline_assignment", ScopeConfidence.HIGH)
        }

        return decision(strategy, ResolvedCompletionMode.SINGLE_LINE, "conservative_default", ScopeConfidence.LOW)
    }

    private fun endsWithContinuationOperator(line: String): Boolean =
        line.endsWith(".") ||
            line.endsWith(",") ||
            line.endsWith("+") ||
            line.endsWith("-") ||
            line.endsWith("*") ||
            line.endsWith("/") ||
            line.endsWith("&&") ||
            line.endsWith("||") ||
            line.endsWith("?")

    private fun scanLexicalState(text: String): LexicalState {
        var parenthesisDepth = 0
        var bracketDepth = 0
        var quote: Char? = null
        var escaped = false
        for (character in text) {
            if (escaped) {
                escaped = false
                continue
            }
            if (quote != null) {
                if (character == '\\') {
                    escaped = true
                } else if (character == quote) {
                    quote = null
                }
                continue
            }
            when (character) {
                '\'', '"', '`' -> quote = character
                '(' -> parenthesisDepth++
                ')' -> parenthesisDepth = (parenthesisDepth - 1).coerceAtLeast(0)
                '[' -> bracketDepth++
                ']' -> bracketDepth = (bracketDepth - 1).coerceAtLeast(0)
            }
        }
        return LexicalState(parenthesisDepth, bracketDepth, quote != null)
    }

    private fun decision(
        strategy: String,
        mode: ResolvedCompletionMode,
        reason: String,
        confidence: ScopeConfidence
    ) = CompletionScopeDecision(strategy, mode, reason, confidence)

    private data class LexicalState(
        val parenthesisDepth: Int,
        val bracketDepth: Int,
        val inString: Boolean
    )
}
