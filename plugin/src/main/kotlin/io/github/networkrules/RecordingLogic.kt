package io.github.networkrules

/**
 * Record Flow: the calls captured between Start and Stop, narrowed by URL filters, become rules in a
 * team file plus a scenario that turns them on. Kept free of Studio types so it can be unit tested.
 */
object RecordingLogic {
    /** A captured call, copied out of Studio's connection data. */
    data class Call(
        val id: Long,
        val startUs: Long,
        val method: String,
        val url: String,
        /** Empty while the response hasn't arrived. */
        val status: String,
        /** The response as editable text; empty when there's none or it's binary. */
        val body: String,
    ) {
        val criteria: EndpointLogic.Endpoint get() = TrafficLogic.criteria(url)
        /** Calls with the same key are matched by the same rule, e.g. `GET /v1/jobs/STAR` (with `*`). */
        val key: String get() = TrafficLogic.ruleName(method, criteria.path)
    }

    /** `test.com/test, api.example.com/v2` → the two filters. Commas and new lines separate them. */
    fun parseFilters(text: String): List<String> =
        text.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    /** True when [url] contains any of [filters] (ignoring case), or there are no filters. */
    fun matches(url: String, filters: List<String>): Boolean =
        filters.isEmpty() || filters.any { url.contains(it, ignoreCase = true) }

    /** The calls that match [filters], in the order they were made. */
    fun select(calls: List<Call>, filters: List<String>): List<Call> =
        calls.filter { matches(it.url, filters) }.sortedWith(compareBy({ it.startUs }, { it.id }))

    /** True once the response has arrived (there's a status code to play back). */
    fun hasResponse(call: Call): Boolean = call.status.any(Char::isDigit)

    /**
     * Which calls start checked. Studio applies the first rule that matches a request, so only one
     * response per method and path can play back. The last one with a response is checked: the state
     * the flow ended in.
     */
    fun defaultChecked(calls: List<Call>): Set<Long> =
        calls.filter(::hasResponse).groupBy { it.key }.values.map { it.last().id }.toSet()

    /** Keys checked more than once: only the first of those rules will ever apply in Studio. */
    fun repeatedKeys(checked: List<Call>): Set<String> =
        checked.groupingBy { it.key }.eachCount().filterValues { it > 1 }.keys

    /** The host, or `${NAME}` when a variable holds exactly this host, so the rule works in every environment. */
    fun hostPattern(host: String, variables: Map<String, String>): String {
        if (host.isEmpty()) return host
        val name = variables.entries.sortedBy { it.key }.firstOrNull { it.value.equals(host, ignoreCase = true) }?.key
        return if (name != null) "\${$name}" else host
    }

    /** The rules for [calls], in order. A repeated name gets ` (2)`, ` (3)`… */
    fun rules(calls: List<Call>, variables: Map<String, String>): List<SharedRule> {
        val taken = mutableSetOf<String>()
        return calls.map { call ->
            val c = call.criteria
            val name = EndpointLogic.uniqueName(call.key, taken).also { taken += it }
            val code = call.status.filter(Char::isDigit).takeIf { (it.toIntOrNull() ?: 0) in 100..599 }
            SharedRule(
                name = name,
                criteria = SharedCriteria(
                    protocol = c.protocol,
                    host = hostPattern(c.host, variables),
                    port = c.port,
                    path = c.path,
                    query = c.query,
                    method = EndpointLogic.studioMethod(call.method),
                ),
                statusCode = code?.let { SharedStatusCode(active = true, findCode = "", newCode = it) },
                headers = mutableListOf(),
                body = if (call.body.isBlank()) mutableListOf()
                else mutableListOf(SharedBodyRule(type = "replace", body = RuleMapper.bodyTextToJson(call.body))),
            )
        }
    }

    /**
     * What the scenario turns on: the whole file when it holds only the recorded rules, otherwise each
     * recorded rule by its Studio name, so rules already in the file aren't turned on with them.
     */
    fun scenarioSelectors(target: String, ruleNames: List<String>, fileHadOtherRules: Boolean): List<String> {
        val team = target.substringBefore('/')
        return if (!fileHadOtherRules) listOf(target) else ruleNames.map { RulesLogic.studioName(team, it) }
    }

    /** [existing] with [added] appended, without repeats. */
    fun mergeSelectors(existing: List<String>, added: List<String>): List<String> = (existing + added).distinct()
}
