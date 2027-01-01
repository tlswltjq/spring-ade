package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.*
import org.springframework.core.ParameterizedTypeReference
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import tools.jackson.databind.JsonNode

@Component
@ConditionalOnWorker
class HttpGateChecks(private val api: GitHubApi) : GateChecks {
    private fun RestClient.read(path: String, vararg args: Any): JsonNode =
        checkNotNull(get().uri(path, *args).retrieve().body(JsonNode::class.java))

    private fun JsonNode.str(key: String) = path(key).asString("")
    private fun JsonNode.num(key: String) = path(key).asLong(0)

    override fun dismissals(repo: RepositoryRef, number: Int): Map<Long, GateDismissal> = callGitHub {
        api.open(repo).rest.getAll("/issues/$number/events", object : ParameterizedTypeReference<List<JsonNode>>() {})
            .filter { it.str("event") == "review_dismissed" }
            .mapNotNull { event ->
                val review = event.path("dismissed_review")
                val id = review.num("review_id").takeIf { it > 0 } ?: return@mapNotNull null
                val actor = event.path("actor")
                id to GateDismissal(
                    actor.num("id").takeIf { it > 0 }, actor.str("login").ifBlank { null },
                    review.str("state").ifBlank { null }, review.str("dismissal_message").take(1000).ifBlank { null },
                    event.str("created_at").takeIf { it.isNotBlank() }?.let(java.time.Instant::parse),
                )
            }.toMap()
    }

    override fun ci(repo: RepositoryRef, context: GateContext): GateCi? = callGitHub {
        val rest = api.open(repo).rest
        val settings = context.settings
        val page = rest.read("/actions/workflows/{workflow}/runs?event=pull_request&head_sha={sha}&per_page=100", settings.workflow, context.head)
        if (page.num("total_count") > 100) return@callGitHub null
        val run = page.path("workflow_runs").filter { run ->
            run.str("head_sha") == context.head && run.str("event") == "pull_request" &&
                run.path("pull_requests").any { it.num("number") == context.number.toLong() && it.path("base").path("repo").num("id") == context.repositoryId && it.path("base").str("ref") == context.branch &&
                    it.path("base").str("sha") == context.base }
        }.maxByOrNull { it.num("id") } ?: return@callGitHub null
        val id = run.num("id")
        val attempt = run.num("run_attempt")
        val key = "$id/$attempt"
        if (run.str("status") != "completed") return@callGitHub GateCi(key, false, false)
        val jobs = rest.read("/actions/runs/{id}/attempts/{attempt}/jobs?per_page=100", id, attempt).path("jobs")
        val passed = run.str("conclusion") == "success" && settings.jobs.all { job ->
            jobs.singleOrNull { it.str("name") == job }?.str("conclusion") == "success"
        }
        GateCi(key, passed, true)
    }

    override fun shared(repo: RepositoryRef, context: GateContext): Boolean = callGitHub {
        api.open(repo).rest.getAll("/pulls?state=open", object : ParameterizedTypeReference<List<JsonNode>>() {}).any {
            it.num("number") != context.number.toLong() && it.path("head").str("sha") == context.head
        }
    }

    override fun protectedByRules(repo: RepositoryRef, context: GateContext): Boolean = callGitHub {
        val rest = api.open(repo).rest
        val effective = rest.read("/rules/branches/{branch}", context.branch)
        val expected = context.settings.jobs.associateWith { context.settings.actionsAppId } + names.associateWith { context.appId }
        val groups = effective.groupBy { it.num("ruleset_id") }
        if (effective.any { it.str("type") == "merge_queue" }) return@callGitHub false
        val required = setOf("pull_request", "deletion", "non_fast_forward", "required_status_checks")
        val a = groups.any { (id, rules) ->
            val checks = rules.singleOrNull { it.str("type") == "required_status_checks" }?.path("parameters") ?: return@any false
            if (!rules.map { it.str("type") }.containsAll(required) || !checks.path("strict_required_status_checks_policy").asBoolean(false)) return@any false
            if (!expected.all { (name, app) -> checks.path("required_status_checks").any { it.str("context") == name && it.num("integration_id") == app } }) return@any false
            val rule = rest.read("/rulesets/{id}", id)
            rule.str("enforcement") == "active" && rule.path("bypass_actors").isArray && rule.path("bypass_actors").size() == 0
        }
        a && groups.any { (id, rules) ->
            if (rules.none { it.str("type") == "update" }) return@any false
            val rule = rest.read("/rulesets/{id}", id)
            val actor = rule.path("bypass_actors").singleOrNull() ?: return@any false
            rule.str("enforcement") == "active" && actor.str("actor_type") == "Integration" &&
                actor.num("actor_id") == context.appId && actor.str("bypass_mode") == "pull_request"
        }
    }

    private fun latest(rest: RestClient, ctx: GateContext): Map<String, GateRun> {
        val page = rest.read("/commits/{sha}/check-runs?app_id={app}&filter=all&per_page=100", ctx.head, ctx.appId)
        return page.path("check_runs").filter { it.path("app").num("id") == ctx.appId && it.str("head_sha") == ctx.head }
            .map { GateRun(it.num("id"), it.str("name"), it.str("external_id"), it.str("status"), it.str("conclusion").ifEmpty { null }) }
            .sortedBy { it.id }.associateBy { it.name }
    }

    private fun external(entry: GateEntry, name: String) = "ade-${entry.record.context.number}-${entry.id}-$name"

    override fun confirmed(repo: RepositoryRef, entry: GateEntry): Boolean = callGitHub {
        val runs = latest(api.open(repo).rest, entry.record.context)
        names.all { name -> runs[name]?.let { it.external == external(entry, name) && it.status == "completed" && it.conclusion == "success" } == true }
    }

    override fun publish(repo: RepositoryRef, entry: GateEntry) = callGitHub {
        val rest = api.open(repo).rest
        val ctx = entry.record.context
        val runs = latest(rest, ctx)
        val decision = entry.record.result
        names.zip(listOf(decision.review, decision.policy)).forEach { (name, state) ->
            val old = runs[name]
            val key = external(entry, name)
            val pending = state == GateStatus.QUEUED || state == GateStatus.IN_PROGRESS
            val status = if (pending) state.name.lowercase() else "completed"
            if (old?.external == key && old.status == status && (pending || old.conclusion == state.name.lowercase())) return@forEach
            val body = mutableMapOf<String, Any>("name" to name, "external_id" to key, "status" to status,
                "output" to mapOf("title" to "#${ctx.number} · ${ctx.settings.mode} · $state", "summary" to decision.reason))
            if (!pending) body["conclusion"] = state.name.lowercase()
            val request = if (old != null && old.status != "completed" && old.external.startsWith("ade-${ctx.number}-")) {
                rest.patch().uri("/check-runs/{id}", old.id)
            } else {
                body["head_sha"] = ctx.head
                rest.post().uri("/check-runs")
            }
            request.body(body).retrieve().toBodilessEntity()
        }
    }

    private val names = listOf("ADE / Review", "ADE / Merge Policy")
}
