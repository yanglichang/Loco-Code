package com.llmidea.completion.completion

/**
 * 多候选补全中的一个候选(Phase 2)。
 *
 * @param text   候选补全文本(已经过 [CompletionSanitizer] 清洗)
 * @param score  排序评分,越高越好(logprobs 均分或启发式评分)
 * @param source 候选来源
 */
data class Candidate(
    val text: String,
    val score: Double = 0.0,
    val source: CandidateSource
)

/**
 * 候选生成来源。
 * - [LLAMA_CPP_PARALLEL]:llama.cpp 多次并行请求(不同 seed)
 * - [DEEPSEEK_N]:DeepSeek API 单请求 n 参数返回多 choices
 */
enum class CandidateSource { LLAMA_CPP_PARALLEL, DEEPSEEK_N }
