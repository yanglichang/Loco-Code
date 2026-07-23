package com.llmidea.completion.completion

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Ranker 纯函数单测:评分计算、排序、最优选取、启发式子函数。
 */
class RankerTest {

    // ---- computeScore (对数域均分) ----

    @Test
    fun `computeScore empty list returns negative infinity`() {
        val score = Ranker.computeScore(emptyList())
        assertEquals(Double.NEGATIVE_INFINITY, score)
    }

    @Test
    fun `computeScore single element returns that element`() {
        val score = Ranker.computeScore(listOf(-0.5))
        assertEquals(-0.5, score, 0.0001)
    }

    @Test
    fun `computeScore multiple elements returns average`() {
        val score = Ranker.computeScore(listOf(-0.2, -0.4, -0.6))
        assertEquals(-0.4, score, 0.0001)
    }

    // ---- computeScoreFromProbs (线性概率 → 对数域均分) ----

    @Test
    fun `computeScoreFromProbs empty returns negative infinity`() {
        val score = Ranker.computeScoreFromProbs(emptyList())
        assertEquals(Double.NEGATIVE_INFINITY, score)
    }

    @Test
    fun `computeScoreFromProbs single element`() {
        // ln(0.5) ≈ -0.6931
        val score = Ranker.computeScoreFromProbs(listOf(0.5))
        assertEquals(kotlin.math.ln(0.5), score, 0.0001)
    }

    @Test
    fun `computeScoreFromProbs multiple elements returns geometric mean in log domain`() {
        // ln(0.5) + ln(0.8) averaged
        val probs = listOf(0.5, 0.8)
        val expected = (kotlin.math.ln(0.5) + kotlin.math.ln(0.8)) / 2
        val score = Ranker.computeScoreFromProbs(probs)
        assertEquals(expected, score, 0.0001)
    }

    @Test
    fun `computeScoreFromProbs clamps zero probability`() {
        // prob=0 should be clamped to 1e-10, not cause -infinity
        val score = Ranker.computeScoreFromProbs(listOf(0.0, 0.5))
        assertTrue(score > Double.NEGATIVE_INFINITY)
    }

    @Test
    fun `higher probability yields higher score`() {
        val highScore = Ranker.computeScoreFromProbs(listOf(0.9, 0.9))
        val lowScore = Ranker.computeScoreFromProbs(listOf(0.1, 0.1))
        assertTrue(highScore > lowScore)
    }

    // ---- rank (按评分降序) ----

    @Test
    fun `rank sorts by score descending`() {
        val candidates = listOf(
            Candidate("c1", -0.5, CandidateSource.LLAMA_CPP_PARALLEL),
            Candidate("c2", -0.1, CandidateSource.LLAMA_CPP_PARALLEL),
            Candidate("c3", -0.3, CandidateSource.LLAMA_CPP_PARALLEL)
        )
        val ranked = Ranker.rank(candidates)
        assertEquals("c2", ranked[0].text)
        assertEquals("c3", ranked[1].text)
        assertEquals("c1", ranked[2].text)
    }

    @Test
    fun `rank empty list returns empty`() {
        val ranked = Ranker.rank(emptyList())
        assertTrue(ranked.isEmpty())
    }

    @Test
    fun `rank single element returns same list`() {
        val candidates = listOf(Candidate("only", 0.0, CandidateSource.DEEPSEEK_N))
        val ranked = Ranker.rank(candidates)
        assertEquals(1, ranked.size)
        assertEquals("only", ranked[0].text)
    }

    // ---- pickBest ----

    @Test
    fun `pickBest returns highest scored candidate`() {
        val candidates = listOf(
            Candidate("a", -1.0, CandidateSource.LLAMA_CPP_PARALLEL),
            Candidate("b", -0.2, CandidateSource.LLAMA_CPP_PARALLEL),
            Candidate("c", -0.5, CandidateSource.DEEPSEEK_N)
        )
        val best = Ranker.pickBest(candidates)
        assertEquals("b", best?.text)
    }

    @Test
    fun `pickBest empty list returns null`() {
        val best = Ranker.pickBest(emptyList())
        assertNull(best)
    }

    @Test
    fun `pickBest with negative infinity scores returns one of them`() {
        val candidates = listOf(
            Candidate("a", Double.NEGATIVE_INFINITY, CandidateSource.LLAMA_CPP_PARALLEL),
            Candidate("b", Double.NEGATIVE_INFINITY, CandidateSource.DEEPSEEK_N)
        )
        val best = Ranker.pickBest(candidates)
        assertTrue(best != null)
    }

    // ---- heuristicScore ----

    @Test
    fun `heuristicScore good length candidate scores positive`() {
        val score = Ranker.heuristicScore("val x = compute()", "")
        assertTrue(score > 0.0)
    }

    @Test
    fun `heuristicScore very short candidate scores low`() {
        val score = Ranker.heuristicScore("ab", "")
        assertTrue(score < 0.5)
    }

    @Test
    fun `heuristicScore candidate with suffix overlap scores higher`() {
        val candidate = "foo(bar)"
        val suffix = "foo(bar)\n    val y"
        val withOverlap = Ranker.heuristicScore(candidate, suffix)
        val withoutOverlap = Ranker.heuristicScore(candidate, "")
        assertTrue(withOverlap > withoutOverlap)
    }

    @Test
    fun `heuristicScore repetitive candidate gets penalty`() {
        val repetitive = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val score = Ranker.heuristicScore(repetitive, "")
        // Should have a negative repetition penalty
        assertTrue(score < 0.0)
    }

    @Test
    fun `heuristicScore candidate with repeated lines gets penalty`() {
        val repeated = "val a = 1\nval a = 1\nval a = 1\nval a = 1"
        val score = Ranker.heuristicScore(repeated, "")
        assertTrue(score < 0.0)
    }

    // ---- suffixOverlapScore ----

    @Test
    fun `suffixOverlapScore no overlap returns zero`() {
        val score = Ranker.suffixOverlapScore("hello world", "foo bar")
        assertEquals(0.0, score, 0.0001)
    }

    @Test
    fun `suffixOverlapScore full overlap returns high`() {
        val score = Ranker.suffixOverlapScore("hello", "hello world")
        assertTrue(score > 0.5)
    }

    @Test
    fun `suffixOverlapScore empty candidate returns zero`() {
        val score = Ranker.suffixOverlapScore("", "suffix")
        assertEquals(0.0, score, 0.0001)
    }

    // ---- lengthScore ----

    @Test
    fun `lengthScore optimal range returns max`() {
        val score = Ranker.lengthScore("val x = compute() + 42")
        assertEquals(1.0, score, 0.0001)
    }

    @Test
    fun `lengthScore too short returns low`() {
        val score = Ranker.lengthScore("ab")
        assertTrue(score < 0.5)
    }

    @Test
    fun `lengthScore too long returns lower`() {
        val long = "x".repeat(150)
        val score = Ranker.lengthScore(long)
        assertTrue(score < 1.0)
    }
}
