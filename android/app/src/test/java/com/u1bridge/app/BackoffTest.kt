package com.u1bridge.app

import com.u1bridge.app.data.withBackoff
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class BackoffTest {
    @Test
    fun retries502And503With1248SecondsThenGivesUp() = runTest {
        val waits = mutableListOf<Long>()
        var calls = 0
        val r = withBackoff(shouldRetry = { c: Int -> c == 502 || c == 503 }, sleep = { waits += it }) { calls++; 503 }
        assertEquals(503, r)
        assertEquals(5, calls)
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L), waits)
    }

    @Test
    fun stopsAsSoonAsTheServerAnswers() = runTest {
        val codes = ArrayDeque(listOf(502, 503, 202))
        val waits = mutableListOf<Long>()
        val r = withBackoff(shouldRetry = { c: Int -> c == 502 || c == 503 }, sleep = { waits += it }) { codes.removeFirst() }
        assertEquals(202, r)
        assertEquals(listOf(1000L, 2000L), waits)
    }

    @Test
    fun doesNotRetryOtherErrors() = runTest {
        var calls = 0
        val r = withBackoff(shouldRetry = { c: Int -> c == 502 || c == 503 }, sleep = { error("no sleep") }) { calls++; 401 }
        assertEquals(401, r)
        assertEquals(1, calls)
    }
}
