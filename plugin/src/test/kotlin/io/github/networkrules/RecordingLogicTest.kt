package io.github.networkrules

import io.github.networkrules.RecordingLogic.Call
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingLogicTest {
    private fun call(id: Long, url: String, method: String = "GET", status: String = "200", body: String = "") =
        Call(id, id, method, url, status, body)

    @Test fun `parses comma and line separated filters`() {
        assertEquals(listOf("test.com/test", "api.example.com"), RecordingLogic.parseFilters(" test.com/test, api.example.com ,\n, test.com/test"))
        assertEquals(emptyList<String>(), RecordingLogic.parseFilters("  ,  "))
    }

    @Test fun `a url matches when it contains any filter, ignoring case`() {
        val filters = listOf("test.com/test", "other.io")
        assertTrue(RecordingLogic.matches("https://Test.com/test/v1/users", filters))
        assertTrue(RecordingLogic.matches("https://other.io/x", filters))
        assertFalse(RecordingLogic.matches("https://test.com/other", filters))
        assertTrue(RecordingLogic.matches("https://anything", emptyList()))
    }

    @Test fun `select keeps matching calls in the order they were made`() {
        val calls = listOf(
            call(2, "https://test.com/test/b"),
            call(0, "https://test.com/test/a"),
            call(1, "https://cdn.example.com/img.png"),
        )
        assertEquals(listOf(0L, 2L), RecordingLogic.select(calls, listOf("test.com/test")).map { it.id })
    }

    @Test fun `the last response per endpoint starts checked, and calls without a response don't`() {
        val calls = listOf(
            call(0, "https://test.com/test/jobs/1", body = "pending"),
            call(1, "https://test.com/test/jobs/2", body = "done"),
            call(2, "https://test.com/test/profile"),
            call(3, "https://test.com/test/slow", status = ""),
        )
        assertEquals(setOf(1L, 2L), RecordingLogic.defaultChecked(calls))
        assertEquals(setOf("GET /test/jobs/*"), RecordingLogic.repeatedKeys(calls.take(2)))
        assertEquals(emptySet<String>(), RecordingLogic.repeatedKeys(calls.drop(1)))
    }

    @Test fun `rules get criteria, status, body and unique names`() {
        val rules = RecordingLogic.rules(
            listOf(
                call(0, "https://api.test.com:8443/test/users/42?x=1", body = "{\"name\":\"a\"}"),
                call(1, "https://api.test.com:8443/test/users/43", status = "404"),
                call(2, "http://other.io/ping", method = "post", status = ""),
            ),
            mapOf("API_HOST" to "api.test.com"),
        )
        assertEquals(listOf("GET /test/users/*", "GET /test/users/* (2)", "POST /ping"), rules.map { it.name })
        val first = rules[0]
        assertEquals(SharedCriteria("HTTPS", "\${API_HOST}", "8443", "/test/users/*", "", "GET"), first.criteria)
        assertEquals("200", first.statusCode?.newCode)
        assertEquals("a", first.body!!.single().body!!.asJsonObject["name"].asString)
        assertEquals("404", rules[1].statusCode?.newCode)
        assertTrue(rules[1].body!!.isEmpty())
        assertEquals(null, rules[2].statusCode)
        assertEquals("other.io", rules[2].criteria?.host)
    }

    @Test fun `scenario turns on the whole file only when it holds just the recorded rules`() {
        assertEquals(listOf("login/flow.json"), RecordingLogic.scenarioSelectors("login/flow.json", listOf("GET /a"), fileHadOtherRules = false))
        assertEquals(
            listOf("[login] GET /a", "[login] GET /b"),
            RecordingLogic.scenarioSelectors("login/rules.json", listOf("GET /a", "GET /b"), fileHadOtherRules = true),
        )
        assertEquals(listOf("a", "b", "c"), RecordingLogic.mergeSelectors(listOf("a", "b"), listOf("b", "c")))
    }
}
