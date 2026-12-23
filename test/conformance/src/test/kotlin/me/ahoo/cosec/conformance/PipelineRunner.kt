/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

@file:OptIn(InternalCoSecApi::class, ExperimentalCoSecApi::class)

package me.ahoo.cosec.conformance

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.cosec.annotations.ExperimentalCoSecApi
import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.api.token.CompositeToken
import me.ahoo.cosec.document.SnapshotDocuments
import me.ahoo.cosec.document.identity.IdentityCodec
import me.ahoo.cosec.document.json.CoSecJson
import me.ahoo.cosec.document.route.RouteMap
import me.ahoo.cosec.document.route.RouteMapCodec
import me.ahoo.cosec.document.route.RouteMapException
import me.ahoo.cosec.engine.CompiledDocument
import me.ahoo.cosec.engine.CompiledRateLimit
import me.ahoo.cosec.engine.SnapshotView
import me.ahoo.cosec.gateway.IdentityHeadersFilter
import me.ahoo.cosec.gateway.IdentityStripFilter
import me.ahoo.cosec.gateway.PipelineGatewayFilter
import me.ahoo.cosec.jwt.JwtTokenVerifier
import me.ahoo.cosec.model.AppId
import me.ahoo.cosec.model.Memberships
import me.ahoo.cosec.model.PolicyId
import me.ahoo.cosec.model.PrincipalId
import me.ahoo.cosec.model.RoleId
import me.ahoo.cosec.model.SpaceId
import me.ahoo.cosec.model.TenantId
import me.ahoo.cosec.model.condition.AttributeType
import me.ahoo.cosec.model.condition.IpAddress
import me.ahoo.cosec.model.decision.Cause
import me.ahoo.cosec.model.decision.DocumentKind
import me.ahoo.cosec.model.scope.HostScope
import me.ahoo.cosec.runtime.AuthorizationChecker
import me.ahoo.cosec.runtime.Pipeline
import me.ahoo.cosec.runtime.PipelineBuilder
import me.ahoo.cosec.runtime.PipelineOptions
import me.ahoo.cosec.runtime.attribute.AttributeProviders
import me.ahoo.cosec.runtime.attribute.BlacklistAttributeProvider
import me.ahoo.cosec.runtime.attribute.BlacklistKind
import me.ahoo.cosec.runtime.attribute.BlacklistSource
import me.ahoo.cosec.runtime.attribute.InMemoryBlacklistSource
import me.ahoo.cosec.runtime.authn.ApiKeyAuthenticator
import me.ahoo.cosec.runtime.authn.CompositeAuthenticator
import me.ahoo.cosec.runtime.authn.TokenAuthenticator
import me.ahoo.cosec.runtime.http.Cookies
import me.ahoo.cosec.runtime.http.Headers
import me.ahoo.cosec.runtime.http.HttpFacts
import me.ahoo.cosec.runtime.identity.IdentityIssuer
import me.ahoo.cosec.runtime.shadow.CachingCandidateSource
import me.ahoo.cosec.runtime.snapshot.DocumentSnapshotViews
import me.ahoo.cosec.runtime.snapshot.DocumentSnapshots
import me.ahoo.cosec.runtime.snapshot.PlatformCompiler
import me.ahoo.cosec.runtime.snapshot.SnapshotOptions
import me.ahoo.cosec.runtime.snapshot.SnapshotViews
import me.ahoo.cosec.runtime.snapshot.SuspendingSnapshotSource
import me.ahoo.cosec.runtime.snapshot.ViewKey
import me.ahoo.cosec.spi.apikey.ApiKey
import me.ahoo.cosec.spi.apikey.ApiKeyReader
import me.ahoo.cosec.spi.apikey.ApiKeys
import me.ahoo.cosec.spi.apikey.InMemoryApiKeyStore
import me.ahoo.cosec.spi.attribute.AttributeDeclaration
import me.ahoo.cosec.spi.attribute.AttributeProvider
import me.ahoo.cosec.spi.attribute.AttributeRequest
import me.ahoo.cosec.spi.authn.AuthenticatedPrincipal
import me.ahoo.cosec.spi.authn.Authenticator
import me.ahoo.cosec.spi.authn.AuthnResult
import me.ahoo.cosec.spi.authn.Credentials
import me.ahoo.cosec.spi.id.IdGenerator
import me.ahoo.cosec.spi.identity.Identity
import me.ahoo.cosec.spi.membership.InMemoryMembershipProvider
import me.ahoo.cosec.spi.membership.MembershipClaims
import me.ahoo.cosec.spi.membership.MembershipProvider
import me.ahoo.cosec.spi.ratelimit.RateLimitResult
import me.ahoo.cosec.spi.ratelimit.RateLimiter
import me.ahoo.cosec.spi.shadow.StoredCandidate
import me.ahoo.cosec.spi.snapshot.InMemorySnapshotDocumentStore
import me.ahoo.cosec.spi.snapshot.SnapshotDocument
import me.ahoo.cosec.spi.snapshot.SnapshotKey
import me.ahoo.cosec.spi.token.RevocationReader
import me.ahoo.cosec.spi.token.RevocationUnavailableException
import me.ahoo.cosec.spi.token.TokenExpiredException
import me.ahoo.cosec.spi.token.TokenVerificationException
import me.ahoo.cosec.spi.token.TokenVerifier
import me.ahoo.cosec.spi.token.VerifiedToken
import me.ahoo.cosec.testkit.CompiledSnapshot
import me.ahoo.cosec.testkit.DocumentException
import me.ahoo.cosec.testkit.DocumentSnapshotCompiler
import me.ahoo.cosec.testkit.ScenarioDocuments
import me.ahoo.cosec.testkit.ScenarioFormatException
import me.ahoo.cosec.testkit.SnapshotCompiler
import me.ahoo.cosec.testkit.bool
import me.ahoo.cosec.testkit.fields
import me.ahoo.cosec.testkit.only
import me.ahoo.cosec.testkit.required
import me.ahoo.cosec.testkit.strings
import me.ahoo.cosec.testkit.text
import me.ahoo.cosec.testkit.textOrNull
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR
import org.springframework.http.HttpCookie
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import reactor.core.publisher.Mono
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CompletableFuture
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds
import me.ahoo.cosec.runtime.http.Outcome as PipelineOutcome

/**
 * The `pipeline` runner (RFC 0008 §3.3): an HTTP request → [Pipeline] → its outcome, with the scenario's documents
 * compiled as the `engine` runner compiles them and test doubles for every SPI the pipeline calls. The adapters
 * and listeners are not part of it: the adapter and listener tests cover them.
 *
 * The pipeline gives the engine an `http` action and resource (`http:<METHOD>` on the path) and the request's host
 * attributes (`http.*` from the headers, `request.attributes.*` from `requestAttributes`), through the pipeline's own
 * reading of [HttpFacts], never the runner's.
 *
 * ```jsonc
 * "documents":          { "platform": {...}, "apps": {...}, "tenants": {...}, "unavailable": ["tenant", ...] },
 * "http":               { "method": "GET", "path": "/orders", "query": "a=b", "headers": { "<name>": "v" | ["v", ...] },
 *                         "hostApp": null, "requestAttributes": { "<name>": "v" },
 *                         "remoteAddress": "10.0.0.1" (the client address the adapter read; "unknown" when it could not;
 *                         through "gateway", the peer the server reports, and null when it reports none) },
 * "authentication":     { "result": "token" | "anonymous" | "authenticated" | "rejected" | "unavailable" | "throws" | "hangs",
 *                         "reason": "TOKEN_EXPIRED", "tenant": "acme", "id": "alice", "roles": [...], "policies": [...],
 *                         "membership": "provider" },
 *                       // "token": the real TokenAuthenticator over a verifier that accepts the request's
 *                       // Authorization header as this token (absent: anonymous) and the scenario's revocations
 *                       "token": { "jti": "t1", "tenant": "acme", "app": "shop", "id": "alice", "roles": [...], "policies": [...],
 *                                  "membership": "provider", "issuedAt": "2026-10-01T00:00:00Z" | null,
 *                                  "verification": "valid" | "expired" | "invalid" },
 *                       // "token" stands for a token of a TokenVerifier other than CoSec's own: it gets no break-glass
 *                       // "jwt": the real TokenAuthenticator over the real JwtTokenVerifier, CoSec's own, given a token
 *                       // signed from these claims (valid for an hour from now) in place of the request's
 *                       // Authorization header
 *                       "jwt": { "jti": "t1", "sub": "alice", "tenantId": "acme", "claims": { "act": { "sub": "agent" } } },
 *                       // "composite": the CompositeAuthenticator, the API key one over "apiKeys" at 2026-11-01
 *                       // ("apiKeysFail": "message" makes the store throw), the token one over "token" if any
 *                       "apiKeys": [{ "key": "k", "id": "billing", "principalId": "svc", "tenantId": "acme", "roles": [...],
 *                                     "policies": [...], "enabled": true, "expiresAt": "..." }],
 * "revocations":        { "tokens": ["t1"], "subjects": [{ "tenant": "acme", "principal": "alice", "issuedBefore": "..." }] }
 *                       | { "fails": "message" }                        // the check reports an error
 *                       | { "unavailable": "message" },                 // the store cannot be read
 * // Instead of a request: a refresh (RefreshTokenAuthentication over the real JwtTokenVerifier and the scenario's
 * // revocations) of the pair signed from these claims, as "jwt" signs one ("iat": epoch seconds). The outcome is
 * // { "status": 200, "proceed": true } when a token would be issued, 401 with the token-* type of the refusal, or
 * // { "status": 503, "type": "unavailable" } when the revocations cannot be read.
 * "refresh":            { "access": { "jti": "a1", "sub": "alice", "iat": 1790000000 },
 *                         "refresh": { "jti": "r1", "sub": "a1", "iat": 1790000000, "claims": { "cosec.token": "refresh" } } },
 * "membershipProvider": { "roles": { "<space>": [...] }, "attachments": [...] } | { "fails": "message" } | { "hangs": true }
 *                       // knows the authentication's principal; or, by tenant and id, exactly these principals
 *                       // ("active": false deactivates one; any other is unknown, RFC 0009 §4.2)
 *                       | { "principals": [{ "tenant": "acme", "id": "svc", "roles": {...}, "attachments": [...], "active": false }] },
 * "snapshot":           { "fails": "message" } | { "hangs": true }       // otherwise every document is installed
 *                       | { "failClosed": { "tenants": ["acme"], "maxLagSeconds": 300 }, "lagSeconds": 301 },
 *                       // the host's DocumentSnapshotViews over a SnapshotSource that loaded the documents
 *                       // lagSeconds before the request
 *                       | { "platformChange": { "staged": {...} } | { "published": {...} } },
 *                       // the same source, after that platform document was staged and compiled as the shadow
 *                       // comparison compiles a candidate, or published, and the installed documents loaded again
 * // A check of the permitted request (AuthorizationChecker): the outcome's "check" is the decision's kind;
 * // with "ended", after the adapter that bound the request has ended it (PIP-26); with "closed", after a transport of
 * // the application's own has closed the outcome (both: the adapter's end, then the close, which changes nothing more)
 * "check":              { "action": "http:GET", "resource": "/orders/1", "ended": true, "closed": true },
 * "options":            { "timeoutMillis": 5000, "authenticationTimeoutMillis": 1000, "membershipTimeoutMillis": 500,
 *                         "attributeTimeoutMillis": 300, "requiredTimeoutMillis": 1000,
 *                         // the API key header, which the documents are compiled against too (CND-5)
 *                         "apiKeyHeader": "X-API-Key",
 *                         // PIP-13: whether the authorization cookie is read as a token (default false)
 *                         "allowCookieToken": true },
 * // External attributes (RFC 0006 §5.4): providers that declare them, which the documents are compiled against
 * "attributeProviders": [{ "stage": "B", "declares": { "ext.geo.inFence": "bool" | "string" | "stringSet" | "ip" },
 *                          "values": { "ext.geo.inFence": true } | "fails": "message" | "hangs": true }],
 * // The real BlacklistAttributeProvider over an in-memory list holding the request's own principal, address
 * // (10.0.0.1) or device, as named; or over a list that fails
 * "blacklist":          { "blocks": ["principal", "ip", "device"] } | { "fails": "message" },
 * // Decision listeners (RFC 0006 §9): each answers, fails or never answers; REQUIRED ones within
 * // options.requiredTimeoutMillis (default 1000)
 * // A rate limiter (RFC 0006 §8.4) that has permits for every rule but the exhausted ones, or that fails; absent: none
 * "rateLimiter":        { "exhausted": ["rule-id"] } | { "fails": "message" }
 *                       | { "exhaustedKeys": { "rule-id": ["key value", ...] } }   // those values' buckets only,
 *                       // named as the engine names a value's bucket (CompiledRateLimit.keyedBucket)
 * "listeners":          [{ "name": "audit", "delivery": "required" | "best-effort", "fails": "message" | "hangs": true }],
 * // A listener that reads only the events it sampled, as the shadow listener does (`OBS-8`): BEST_EFFORT, sampling
 * // every decided request or none. `expect.events` then says how many events each listener received, all delivered.
 * "listeners":          [{ "name": "shadow", "samples": true | false }],
 * "cancel":             "authentication" | "memberships" | "snapshot"    // the caller goes away while it waits there
 * ```
 *
 * The outcome is `{ "status": 200, "proceed": true }`, `{ "status": 503, "type": "unavailable" }` or, when the caller
 * cancelled, `{ "outcome": "none" }`.
 */
class PipelineRunner(private val compiler: SnapshotCompiler = DocumentSnapshotCompiler) : ScenarioRunner {
    override fun run(scenario: Scenario): Outcome {
        val node = scenario.node
        node.only(
            "\$comment", "rules", "polarity", "level", "description", "documents", "http", "authentication",
            "membershipProvider", "snapshot", "options", "cancel", "expect", "revocations", "attributeProviders",
            "blacklist", "listeners", "rateLimiter", "routes", "identity", "gateway", "check", "refresh", "families",
            "switch",
        )
        issuedFromEarlierToken(node)?.let { return it }
        val attributes = AttributeProviders(attributeProviders(node))
        val documents = node.get("documents") ?: EMPTY
        documents.only("platform", "apps", "tenants", "unavailable")
        val apiKeyHeader = node.get("options")?.get("apiKeyHeader")?.text()
        val snapshot = try {
            compiler(attributes, apiKeyHeader).compile(
                ScenarioDocuments(
                    platform = documents.get("platform"),
                    apps = documents.get("apps")?.fields().orEmpty(),
                    tenants = documents.get("tenants")?.fields().orEmpty(),
                )
            )
        } catch (error: DocumentException) {
            return Outcome.NotCompiled(error.message.orEmpty())
        }
        // The service's route map, loaded as a host loads it: all or nothing (RFC 0005 §5.3).
        val routes = try {
            routes(node.get("routes"))
        } catch (error: RouteMapException) {
            return Outcome.NotCompiled(error.message.orEmpty())
        }
        val cancelAt = node.get("cancel")?.text()?.also {
            if (it !in CANCEL_POINTS) throw ScenarioFormatException("cancel is one of $CANCEL_POINTS, not $it")
        }
        val reached = CompletableDeferred<Unit>()
        fun reach(point: String) {
            if (point == cancelAt) reached.complete(Unit)
        }

        val scenarioListeners = ScenarioListeners(node.get("listeners"), node.get("options") ?: EMPTY)
        val listeners = scenarioListeners.listeners
        val authentication = node.get("authentication") ?: EMPTY
        val provider = node.get("membershipProvider")?.let { provider(authentication, it) { reach("memberships") } }
            ?: keysWithoutProvider(authentication)
        val pipeline = Pipeline.builder(
            authenticator(authentication, node.get("revocations")) { reach("authentication") },
            SuspendingSnapshotSource(
                snapshots(snapshot, documents, node.get("snapshot"), attributes) { reach("snapshot") }
            ),
        )
            .ids(IdGenerator { REQUEST_ID })
            .options(options(node.get("options") ?: EMPTY))
            .attributes(attributes)
            .listeners(listeners)
            .routes(routes)
            .named(provider, rateLimiter(node.get("rateLimiter")), node.get("identity")?.let(::issuer))
            .build()
        try {
            return counted(node, answer(node, pipeline, cancelAt, reached), scenarioListeners)
        } finally {
            listeners.cancel()
        }
    }

    /** [outcome] with the events each listener received, when the scenario expects them (`OBS-8`). */
    private fun counted(node: JsonNode, outcome: Outcome, listeners: ScenarioListeners): Outcome =
        if (outcome is Outcome.Answered && node.get("expect")?.has("events") == true) {
            outcome.withEvents(listeners.events())
        } else {
            outcome
        }

    /** The parts a scenario may leave out, each set only when the scenario names it. */
    private fun PipelineBuilder.named(provider: MembershipProvider?, limiter: RateLimiter?, issuer: IdentityIssuer?) =
        apply {
            provider?.let(::memberships)
            limiter?.let(::rateLimiter)
            issuer?.let(::identity)
        }

    /** The scenario's request through [pipeline]: cancelled at [cancelAt], through a gateway's filters, or plainly. */
    private fun answer(
        node: JsonNode,
        pipeline: Pipeline,
        cancelAt: String?,
        reached: CompletableDeferred<Unit>
    ): Outcome {
        val http = node.get("http") ?: EMPTY
        if (http.get("remoteAddress")?.isNull == true && node.get("gateway") == null) {
            throw ScenarioFormatException("\"remoteAddress\": null (no peer) is read by an adapter: give \"gateway\".")
        }
        val facts = facts(http)
        if (cancelAt != null) {
            return cancelled(pipeline, facts, reached)
        }
        node.get("gateway")?.let {
            val apiKeyHeader = node.get("options")?.get("apiKeyHeader")?.text() ?: DEFAULT_API_KEY_HEADER
            return throughGateway(pipeline, http, facts.host, it, apiKeyHeader)
        }
        return runBlocking {
            val outcome = pipeline.evaluate(facts)
            answered(outcome, node.has("identity"), node.get("check")?.let { checked(pipeline, outcome, it) })
        }
    }

    /** The kind of decision of `"check"`, for the request [outcome] permitted; null when it did not. */
    private suspend fun checked(pipeline: Pipeline, outcome: PipelineOutcome, check: JsonNode): String? {
        check.only("action", "resource", "ended", "closed")
        val security = outcome.security ?: return null
        if (check.get("ended")?.asBoolean() == true) {
            security.end()
        }
        if (check.get("closed")?.asBoolean() == true) {
            outcome.close()
        }
        val decision = AuthorizationChecker(pipeline)
            .decide(security.securityContext, check.required("action").text(), check.required("resource").text())
        return decision.javaClass.simpleName
    }

    /** The scenario's route map, loaded as a host loads it; none without one. */
    private fun routes(node: JsonNode?): RouteMap =
        node?.let { RouteMapCodec.load(listOf("scenario" to it.toString().encodeToByteArray())) } ?: RouteMap.EMPTY

    /**
     * The compiler, with the providers' attributes declared when the scenario registers any, and the API key header
     * refused when the scenario renames it, as the starter compiles with both.
     */
    private fun compiler(attributes: AttributeProviders, apiKeyHeader: String?): SnapshotCompiler =
        if (compiler === DocumentSnapshotCompiler && (!attributes.isEmpty || apiKeyHeader != null)) {
            DocumentSnapshotCompiler.with(attributes.catalog, setOfNotNull(apiKeyHeader))
        } else {
            compiler
        }

    /** Evaluates, and cancels the caller once the pipeline waits at the scenario's point. */
    private fun cancelled(
        pipeline: Pipeline,
        facts: HttpFacts,
        reached: CompletableDeferred<Unit>
    ): Outcome = runBlocking {
        var outcome: PipelineOutcome? = null
        var cancelled = false
        val caller = launch {
            try {
                outcome = pipeline.evaluate(facts)
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            }
        }
        // A pipeline that answers without reaching the point leaves nothing to cancel; that outcome is reported.
        launch { caller.join().also { reached.complete(Unit) } }
        reached.await()
        caller.cancelAndJoin()
        val answer = outcome
        when {
            answer != null -> answered(answer, false)
            cancelled -> Outcome.Cancelled
            else -> error("The pipeline neither answered nor was cancelled.")
        }
    }

    /**
     * `"gateway": { "route": { "uri": "lb://backend", "identity": false, "app": "billing" }, "forwardAuthorization": true }`
     * (`"reportHeaders": true` adds the `X-` headers the backend receives to the outcome, in any spelling, `PIP-31`):
     * the request goes through a Spring Cloud Gateway host's own filters, the identity strip, the pipeline's gateway
     * filter, and the last hop, and the outcome's `identity` is what the backend would receive, and its `credentials`
     * which of the caller's credentials reach it ([forwardedCredentials]). The route goes to `uri` (`http://backend`
     * when absent); its metadata may say whether it receives the identity (`identity`, RC1-49) and name its app (`app`,
     * `cosec-app-id`, RC1-6). The host app of the gateway is `http.hostApp`; `http.cookies` are sent as the client's
     * cookies, each in a `Cookie` header of its own after any `http.headers` gives.
     */
    private fun throughGateway(
        pipeline: Pipeline,
        http: JsonNode,
        host: HostScope,
        gateway: JsonNode,
        apiKeyHeader: String,
    ): Outcome {
        gateway.only("route", "forwardAuthorization", "reportHeaders")
        val exchange = MockServerWebExchange.from(gatewayRequest(http))
        val routeNode = gateway.get("route") ?: EMPTY
        routeNode.only("identity", "uri", "app")
        val route = Route.async().id("scenario").uri(URI.create(routeNode.get("uri")?.text() ?: "http://backend"))
            .predicate { true }
        routeNode.get("identity")?.let { route.metadata(PipelineGatewayFilter.IDENTITY_METADATA, it.booleanValue()) }
        routeNode.get("app")?.let { route.metadata(PipelineGatewayFilter.APP_METADATA, metadataValue(it)) }
        exchange.attributes[GATEWAY_ROUTE_ATTR] = route.build()
        val filter = PipelineGatewayFilter(
            pipeline,
            host = host,
            forwardAuthorization = gateway.get("forwardAuthorization")?.bool() ?: false,
        )
        var sent: HttpHeaders? = null
        var sentQuery: String? = null
        IdentityStripFilter().filter(exchange) { stripped ->
            filter.filter(stripped) { routed ->
                sent = HttpHeadersFilter.filterRequest(listOf(IdentityHeadersFilter(setOf(apiKeyHeader))), routed)
                sentQuery = routed.request.uri.rawQuery
                Mono.empty()
            }
        }.block(java.time.Duration.ofSeconds(5))
        val headers = sent
        if (headers == null) {
            val body = exchange.response.bodyAsString.block(java.time.Duration.ofSeconds(5)).orEmpty()
            val type = CoSecJson.mapper.readTree(body).get("type")?.text()?.substringAfterLast('/')
            return Outcome.Answered(exchange.response.statusCode?.value() ?: 0, false, type)
        }
        return Outcome.Answered(
            200,
            true,
            null,
            true to headers.getFirst(IdentityCodec.HEADER)?.let(::forwardedIdentity),
            forwardedCredentials(headers, sentQuery, apiKeyHeader),
            forwardedHeaders = if (gateway.get("reportHeaders")?.bool() == true) xHeadersOf(headers) else emptyList(),
        )
    }

    /** A route metadata value as a configuration binds it: a string, a number, a boolean, a list or a map. */
    private fun metadataValue(node: JsonNode): Any = when {
        node.isString -> node.asString()
        node.isNumber -> node.numberValue()
        node.isBoolean -> node.booleanValue()
        node.isArray -> node.values().map(::metadataValue)
        node.isObject -> node.fields().mapValues { (_, value) -> metadataValue(value) }
        else -> throw ScenarioFormatException("A route metadata value is a string, number, boolean, list or map: $node")
    }

    /**
     * The scenario's request as a client sends it to the gateway, from the peer `http.remoteAddress` names (unresolved:
     * the adapter reads it as written), [REMOTE_ADDRESS] when absent, or from no peer the server reports when null.
     */
    private fun gatewayRequest(http: JsonNode): MockServerHttpRequest.BaseBuilder<*> {
        val query = http.get("query")?.textOrNull()?.let { "?$it" }.orEmpty()
        val request = MockServerHttpRequest.method(
            HttpMethod.valueOf(http.get("method")?.text() ?: "GET"),
            URI.create((http.get("path")?.text() ?: "/orders") + query),
        )
        val peer = http.get("remoteAddress")
        if (peer == null || !peer.isNull) {
            request.remoteAddress(InetSocketAddress.createUnresolved(peer?.text() ?: REMOTE_ADDRESS, PEER_PORT))
        }
        http.get("headers")?.fields().orEmpty().forEach { (name, value) ->
            request.header(name, *(if (value.isArray) value.strings() else listOf(value.text())).toTypedArray())
        }
        cookies(http).forEach { (name, values) ->
            values.forEach { value ->
                request.cookie(HttpCookie(name, value))
                // The mock writes no Cookie header of its own once one is given: written here, as a client would.
                request.header(HttpHeaders.COOKIE, "$name=$value")
            }
        }
        return request
    }

    /**
     * The caller's credentials in what the backend receives, found here and never by asking the pipeline what it
     * removes (R1-3 of #1194's review), each matched ignoring case: `authorization` and [apiKeyHeader], lowercased,
     * for those headers; `query:authorization` when a pair of [rawQuery] names it, its name percent-decoded;
     * `cookie:authorization` when a `Cookie` header names it, `;` and `,` both separating cookies.
     */
    private fun forwardedCredentials(headers: HttpHeaders, rawQuery: String?, apiKeyHeader: String): List<String> {
        val found = ArrayList<String>()
        if (headers.containsHeader(HttpHeaders.AUTHORIZATION)) found += AUTHORIZATION
        if (headers.containsHeader(apiKeyHeader)) found += apiKeyHeader.lowercase()
        val queryNames = rawQuery?.split('&').orEmpty().map { pair ->
            val name = pair.substringBefore('=')
            try {
                URLDecoder.decode(name, Charsets.UTF_8)
            } catch (_: IllegalArgumentException) {
                name
            }
        }
        if (queryNames.any { it.equals(AUTHORIZATION, ignoreCase = true) }) found += "query:$AUTHORIZATION"
        val cookieNames = headers[HttpHeaders.COOKIE].orEmpty().flatMap { it.split(';', ',') }
            .map { it.substringBefore('=').trim() }
        if (cookieNames.any { it.equals(AUTHORIZATION, ignoreCase = true) }) found += "cookie:$AUTHORIZATION"
        return found.sorted()
    }

    /** `http.cookies`: `{ "name": "value" }` or `{ "name": ["value", ...] }`. */
    private fun cookies(http: JsonNode): Map<String, List<String>> =
        http.get("cookies")?.fields().orEmpty().mapValues { (_, value) ->
            if (value.isArray) value.strings() else listOf(value.text())
        }

    /** The outcome; with [gateway], a gateway's pipeline that forwards identities, also what it forwards. */
    private fun answered(outcome: PipelineOutcome, gateway: Boolean, check: String? = null): Outcome =
        Outcome.Answered(
            outcome.status,
            outcome.proceed,
            outcome.problem?.type?.slug,
            if (gateway) forwarded(outcome) else false to null,
            check = check,
        )

    private fun authenticator(node: JsonNode, revocations: JsonNode?, reached: () -> Unit): Authenticator {
        node.only(
            "result", "reason", "tenant", "app", "id", "roles", "policies", "membership", "token", "jwt", "apiKeys", "apiKeysFail",
        )
        return when (val result = resultOf(node)) {
            "token" -> TokenAuthenticator(
                ScenarioTokenVerifier(node.required("token")),
                revocations(revocations),
                acceptUnavailableRevocations = true,
            )
            "jwt" -> scenarioJwt(node.required("jwt"), revocations(revocations))
            "composite" -> CompositeAuthenticator(
                token = node.get("token")?.let { token ->
                    TokenAuthenticator(
                        ScenarioTokenVerifier(token),
                        revocations(revocations),
                        acceptUnavailableRevocations = true,
                    )
                } ?: Authenticator { AuthnResult.Anonymous },
                apiKey = ApiKeyAuthenticator(apiKeys(node), Clock.fixed(Instant.parse(NOW), ZoneOffset.UTC)),
            )
            "anonymous" -> Authenticator { AuthnResult.Anonymous }
            "authenticated" -> Authenticator { authenticated(node) }
            "rejected" -> Authenticator {
                AuthnResult.Rejected(
                    AuthnResult.RejectReason.valueOf(node.required("reason").text())
                )
            }
            "unavailable" -> Authenticator {
                AuthnResult.Unavailable(
                    IllegalStateException("The scenario's key store is down")
                )
            }
            "throws" -> Authenticator { throw IllegalStateException("The scenario's authenticator throws") }
            "hangs" -> Authenticator {
                reached()
                awaitCancellation()
            }

            else -> throw ScenarioFormatException("Unknown authentication result $result")
        }
    }

    /** The authentication result; `jwt` claims under another result would be silently ignored, so they fail. */
    private fun resultOf(node: JsonNode): String {
        val result = node.get("result")?.text() ?: "authenticated"
        if (result != "jwt" && node.has("jwt")) {
            throw ScenarioFormatException("\"jwt\" is read only with \"result\": \"jwt\", not with $result.")
        }
        return result
    }

    private fun authenticated(node: JsonNode): AuthnResult {
        val memberships = if (node.get("membership")?.text() == MembershipClaims.PROVIDER) {
            null
        } else {
            MembershipClaims.parse(
                node.get("roles")?.strings().orEmpty().toSet(),
                node.get("policies")?.strings().orEmpty().toSet(),
            )
        }
        val principal = AuthenticatedPrincipal(
            PrincipalId(node.id()),
            TenantId(node.tenant()),
            memberships,
            app = node.get("app")?.text()?.let(::AppId),
        )
        return AuthnResult.Authenticated(principal, Identity.Method("scenario"))
    }

    /** The scenario's API keys, by the hash of their `key`; `apiKeysFail` makes every lookup throw. */
    private fun apiKeys(node: JsonNode): ApiKeyReader {
        node.get("apiKeysFail")?.let { fails -> return ApiKeyReader { throw IllegalStateException(fails.text()) } }
        val keys = node.get("apiKeys")?.values().orEmpty().associate { key ->
            key.only("key", "id", "principalId", "tenantId", "app", "roles", "enabled", "expiresAt")
            ApiKeys.hash(key.required("key").text()) to ApiKey(
                id = key.get("id")?.text() ?: "key",
                principalId = key.required("principalId").text(),
                tenantId = key.required("tenantId").text(),
                app = key.get("app")?.text(),
                // Absent: no cap. A key carries no policies (RFC 0009 §4.1).
                roles = key.get("roles")?.strings()?.toSet(),
                enabled = key.get("enabled")?.bool() ?: true,
                expiresAt = key.get("expiresAt")?.text()?.let(Instant::parse),
            )
        }
        return InMemoryApiKeyStore(keys).reader
    }

    /** A scenario of an issue from an earlier token, a refresh or a tenant switch, over its revocations and families. */
    private fun issuedFromEarlierToken(node: JsonNode): Outcome? {
        val refresh = node.get("refresh")
        val switch = node.get("switch") ?: refresh ?: return null
        val revocations = revocations(node.get("revocations"))
        val families = node.get("families")
        return if (refresh != null) {
            ScenarioRefresh.refreshed(refresh, revocations, families)
        } else {
            ScenarioSwitch.switched(switch, revocations, families)
        }
    }

    private fun revocations(node: JsonNode?): RevocationReader {
        if (node == null) return RevocationReader.NONE
        node.only("tokens", "subjects", "fails", "unavailable")
        node.get("unavailable")?.let { unavailable ->
            return object : RevocationReader {
                override suspend fun isRevoked(tokenId: String): Boolean =
                    throw RevocationUnavailableException(unavailable.text())

                override suspend fun subjectRevokedBefore(tenant: TenantId, principal: PrincipalId): Instant? =
                    throw RevocationUnavailableException(unavailable.text())
            }
        }
        node.get("fails")?.let { fails ->
            return object : RevocationReader {
                override suspend fun isRevoked(tokenId: String): Boolean = throw IllegalStateException(fails.text())

                override suspend fun subjectRevokedBefore(tenant: TenantId, principal: PrincipalId): Instant? =
                    throw IllegalStateException(fails.text())
            }
        }
        val tokens = node.get("tokens")?.strings().orEmpty().toSet()
        val subjects = node.get("subjects")?.values().orEmpty().associate { subject ->
            subject.only("tenant", "principal", "issuedBefore")
            (TenantId(subject.required("tenant").text()) to PrincipalId(subject.required("principal").text())) to
                Instant.parse(subject.required("issuedBefore").text())
        }
        return object : RevocationReader {
            override suspend fun isRevoked(tokenId: String): Boolean = tokenId in tokens

            override suspend fun subjectRevokedBefore(tenant: TenantId, principal: PrincipalId): Instant? =
                subjects[tenant to principal]
        }
    }

    /** Takes whatever token the request presents as the scenario's token, as a verified JWT would read. */
    private class ScenarioTokenVerifier(private val node: JsonNode) : TokenVerifier {
        init {
            node.only(
                "jti", "tenant", "app", "id", "kind", "roles", "policies", "membership", "issuedAt", "expiresAt", "verification"
            )
        }

        override fun verify(accessToken: String): VerifiedToken {
            when (val verification = node.get("verification")?.text() ?: "valid") {
                "valid" -> Unit
                "expired" -> throw TokenExpiredException("The scenario's token has expired.")
                "invalid" -> throw TokenVerificationException("The scenario's token is invalid.")
                else -> throw ScenarioFormatException("Unknown token verification $verification")
            }
            return VerifiedToken(
                id = node.get("jti")?.text() ?: "t1",
                principal = node.get("id")?.text() ?: "alice",
                tenant = node.get("tenant")?.text(),
                app = node.get("app")?.text(),
                // A verifier says whose the token is (IDN-46): a person's unless the scenario says `workload`.
                kind = when (val kind = node.get("kind")?.text() ?: "person") {
                    "person" -> Identity.Credential.Kind.PERSON
                    "workload" -> Identity.Credential.Kind.WORKLOAD
                    else -> throw ScenarioFormatException("Unknown token kind $kind")
                },
                roles = node.get("roles")?.strings().orEmpty().toSet(),
                policies = node.get("policies")?.strings().orEmpty().toSet(),
                issuedAt = node.get("issuedAt")?.textOrNull()?.let(Instant::parse),
                // A token expires: an hour after the scenario's now unless it says otherwise.
                expiresAt = node.get("expiresAt")?.textOrNull()?.let(Instant::parse) ?: Instant.parse(NOW).plusSeconds(3600),
                membershipMarker = node.get("membership")?.text(),
            )
        }

        override fun refresh(token: CompositeToken): VerifiedToken = throw UnsupportedOperationException()
    }

    /**
     * Signs the scenario's claims and authenticates that token with the real [JwtTokenVerifier], unwrapped, so that it is
     * CoSec's own token (RC1-26), whatever token the request sent; a request without one is anonymous.
     */
    private fun scenarioJwt(node: JsonNode, revocations: RevocationReader): Authenticator {
        val token = ScenarioJwt(node).token
        val authenticator = TokenAuthenticator(ScenarioJwt.VERIFIER, revocations, acceptUnavailableRevocations = true)
        return Authenticator { credentials ->
            authenticator.authenticate(
                if (credentials.token == null) credentials else Credentials(token, credentials.apiKey)
            )
        }
    }

    private fun provider(authentication: JsonNode, node: JsonNode, reached: () -> Unit): MembershipProvider {
        node.only("roles", "attachments", "fails", "hangs", "principals")
        node.get("fails")?.let { fails ->
            return MembershipProvider { _, _ -> throw IllegalStateException(fails.text()) }
        }
        if (node.get("hangs")?.bool() == true) {
            return MembershipProvider { _, _ ->
                reached()
                awaitCancellation()
            }
        }
        node.get("principals")?.let { principals ->
            require(!node.has("roles") && !node.has("attachments")) { "principals or roles and attachments, not both" }
            return InMemoryMembershipProvider().apply {
                principals.values().forEach { principal ->
                    principal.only("tenant", "id", "roles", "attachments", "active")
                    put(
                        TenantId(principal.required("tenant").text()),
                        PrincipalId(principal.required("id").text()),
                        provided(principal),
                    )
                }
            }
        }
        return InMemoryMembershipProvider().apply {
            put(TenantId(authentication.tenant()), PrincipalId(authentication.id()), provided(node))
        }
    }

    private fun provided(node: JsonNode): Memberships {
        val roles = node.get("roles")?.fields().orEmpty().map { (space, ids) ->
            SpaceId(space) to ids.strings().mapTo(LinkedHashSet(), ::RoleId)
        }.toMap()
        val attachments = node.get("attachments")?.strings().orEmpty().map(::PolicyId)
        return Memberships(Memberships.Source.PROVIDER, roles, attachments, active = node.get("active")?.bool() ?: true)
    }

    /** Every document installed, unless the scenario's snapshot source fails or hangs on load. */
    /** A clock the scenario moves: how long ago the source confirmed its documents. */
    private class MovingClock(var now: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = now
    }

    /**
     * The host's own views (`DocumentSnapshotViews` over a `SnapshotSource`) of the scenario's documents, loaded at
     * [NOW], read `lagSeconds` later, with the source failing closed for the `failClosed` tenants (RFC 0003 §4.5).
     */
    /** A real fail-closed source when the scenario configures `failClosed`, the scenario's views otherwise. */
    private fun snapshots(
        snapshot: CompiledSnapshot,
        documents: JsonNode,
        node: JsonNode?,
        attributes: AttributeProviders,
        reach: () -> Unit,
    ): SnapshotViews = when {
        node?.has("failClosed") == true -> freshness(documents, node, attributes)
        node?.has("platformChange") == true -> platformChange(documents, node, attributes)
        else -> views(snapshot, documents, node, reach)
    }

    /** [body] as a stored document of [revision]. */
    private fun stored(body: JsonNode, revision: Long): SnapshotDocument {
        val text = (body.deepCopy() as ObjectNode)
            .put("schema", SnapshotDocument.DOCUMENT_SCHEMA).put("revision", revision).put("publishedAt", NOW)
        return SnapshotDocuments.read(text.toString().encodeToByteArray())
    }

    /** Puts the scenario's documents in [store]; the keys of the app and tenant ones. */
    private fun install(store: InMemorySnapshotDocumentStore, documents: JsonNode): List<SnapshotKey> {
        val keys = ArrayList<SnapshotKey>()
        documents.get("platform")?.let { store.put(SnapshotKey.Platform, stored(it, 1)) }
        for ((id, body) in documents.get("tenants")?.fields().orEmpty()) {
            val key = SnapshotKey.Tenant(id)
            keys += key
            store.put(key, stored(body, 1))
        }
        for ((id, body) in documents.get("apps")?.fields().orEmpty()) {
            val key = SnapshotKey.App(id)
            keys += key
            store.put(key, stored(body, 1))
        }
        return keys
    }

    /**
     * `SNP-10`: the documents installed, then a change of the platform document, staged or published. Each installed
     * document is loaded again afterwards, so that whatever the change set off has ended before the request.
     */
    private fun platformChange(documents: JsonNode, node: JsonNode, attributes: AttributeProviders): SnapshotViews {
        node.only("platformChange")
        val change = node.required("platformChange")
        change.only("staged", "published")
        val store = InMemorySnapshotDocumentStore()
        val keys = install(store, documents)
        val compiler = PlatformCompiler(attributes.catalog)
        val options = SnapshotOptions(revalidateInterval = SnapshotOptions().lagWarn.minusSeconds(1))
        val source = DocumentSnapshots.source(store, compiler, options).also(compiler::bind)
        source.load().join()
        source.loadAll(keys).join()
        change.get("staged")?.let { body ->
            val staged = StoredCandidate("window", 1, stored(body, 2))
            val candidates = CachingCandidateSource({ staged }, compiler::compileCandidate)
            runBlocking { candidates.candidate(SnapshotKey.Platform) }
        }
        change.get("published")?.let { body ->
            store.put(SnapshotKey.Platform, stored(body, 2))
            source.reload(SnapshotKey.Platform).join()
        }
        keys.forEach { source.reload(it).join() }
        return DocumentSnapshotViews(source, platformRequired = true)
    }

    private fun freshness(documents: JsonNode, node: JsonNode, attributes: AttributeProviders): SnapshotViews {
        node.only("failClosed", "lagSeconds")
        val failClosed = node.required("failClosed")
        failClosed.only("tenants", "maxLagSeconds")
        val store = InMemorySnapshotDocumentStore()
        val keys = install(store, documents)
        val clock = MovingClock(Instant.parse(NOW))
        val maxLag = java.time.Duration.ofSeconds(failClosed.required("maxLagSeconds").asLong())
        // The periodic pass cannot be turned off (SNP-6): the longest the bounds allow, so it never runs within a
        // scenario, which moves the clock itself.
        val options = SnapshotOptions(
            revalidateInterval = minOf(SnapshotOptions().lagWarn, maxLag).minusSeconds(1),
            failClosedTenants = failClosed.required("tenants").strings().toSet(),
            failClosedMaxLag = maxLag,
        )
        val compiler = PlatformCompiler(attributes.catalog)
        val source = DocumentSnapshots.source(store, compiler, options, clock).also(compiler::bind)
        source.loadAll(keys).join()
        clock.now = clock.now.plusSeconds(node.get("lagSeconds")?.asLong() ?: 0)
        return DocumentSnapshotViews(source, platformRequired = true)
    }

    private fun views(
        snapshot: CompiledSnapshot,
        documents: JsonNode,
        node: JsonNode?,
        reached: () -> Unit
    ): SnapshotViews {
        node?.only("fails", "hangs")
        val unresolved = documents.get("unavailable")?.strings().orEmpty().map {
            Cause.SourceUnavailable(kind(it), IllegalStateException("The scenario makes the $it document unavailable"))
        }

        fun view(key: ViewKey) = SnapshotView(
            snapshot.platform,
            key.app?.let { snapshot.apps[it.value] ?: CompiledDocument.app(it, emptyList(), emptyList()) },
            key.tenant?.let { snapshot.tenants[it.value] ?: CompiledDocument.tenant(it, emptyList(), emptyList()) },
            unresolved,
        )
        val fails = node?.get("fails")?.text()
        val hangs = node?.get("hangs")?.bool() == true
        return object : SnapshotViews {
            override fun peek(key: ViewKey): SnapshotView? = if (fails != null || hangs) null else view(key)

            override fun load(key: ViewKey): CompletableFuture<SnapshotView> {
                reached()
                return when {
                    fails != null -> CompletableFuture.failedFuture(IllegalStateException(fails))
                    hangs -> CompletableFuture()
                    else -> CompletableFuture.completedFuture(view(key))
                }
            }
        }
    }

    /** `"identity": { "claims": ["name"] }`: the pipeline is a gateway's, forwarding the identity it verified. */
    private fun issuer(node: JsonNode): IdentityIssuer {
        node.only("claims")
        val claims = node.get("claims")?.strings().orEmpty().toSet()
        return IdentityIssuer(claims, clock = Clock.fixed(Instant.parse(NOW), ZoneOffset.UTC))
    }

    /**
     * What a gateway forwards, when it forwards identities: `{ "tenant", "sub", "app", "space", "roles", "jti",
     * "memberships": { "spaces", "attachments" } }`, or
     * null when it strips the header; absent when the pipeline forwards nothing. Only for a pipeline with an issuer: every
     * permit of the pipeline strips a client's header (RC1-18), which the adapters' parity test checks.
     */
    private fun forwarded(outcome: PipelineOutcome): Pair<Boolean, JsonNode?> {
        if (IdentityCodec.HEADER !in outcome.forward) {
            return false to null
        }
        val header = outcome.forward[IdentityCodec.HEADER] ?: return true to null
        return true to forwardedIdentity(header)
    }

    private fun options(node: JsonNode): PipelineOptions {
        node.only(
            "timeoutMillis",
            "authenticationTimeoutMillis",
            "membershipTimeoutMillis",
            "attributeTimeoutMillis",
            "requiredTimeoutMillis",
            "apiKeyHeader",
            "allowCookieToken",
        )
        fun millis(field: String) = node.get(field)?.let { it.asLong().milliseconds }
        // A stage left out gets its share of the scenario's timeout, as in a host (PIP-33).
        val defaults = millis("timeoutMillis")?.let { PipelineOptions(timeout = it) } ?: PipelineOptions()
        return PipelineOptions(
            timeout = defaults.timeout,
            authenticationTimeout = millis("authenticationTimeoutMillis") ?: defaults.authenticationTimeout,
            membershipTimeout = millis("membershipTimeoutMillis") ?: defaults.membershipTimeout,
            attributeTimeout = millis("attributeTimeoutMillis") ?: defaults.attributeTimeout,
            apiKeyHeader = node.get("apiKeyHeader")?.text() ?: defaults.apiKeyHeader,
            allowCookieToken = node.get("allowCookieToken")?.bool() ?: defaults.allowCookieToken,
        )
    }

    private fun rateLimiter(node: JsonNode?): RateLimiter? {
        node ?: return null
        node.only("exhausted", "fails", "exhaustedKeys")
        node.get("fails")?.let { fails -> return RateLimiter { _, _, _ -> throw IllegalStateException(fails.text()) } }
        val exhausted = node.get("exhausted")?.strings().orEmpty().toSet()
        val exhaustedBuckets = node.get("exhaustedKeys")?.fields().orEmpty().flatMap { (ruleId, values) ->
            values.strings().map { ruleId to CompiledRateLimit.keyedBucket(it) }
        }.toSet()
        return RateLimiter { ruleId, bucket, limit ->
            val allowed = ruleId !in exhausted && (ruleId to bucket) !in exhaustedBuckets
            val perWindow = (limit.permitsPerSecond * limit.windowSeconds).toLong()
            RateLimitResult(allowed, perWindow, if (allowed) perWindow - 1 else 0, java.time.Duration.ofSeconds(1))
        }
    }

    private fun attributeProviders(node: JsonNode): List<AttributeProvider> {
        val providers = node.get("attributeProviders")?.values().orEmpty().map(::attributeProvider)
        val blacklist = node.get("blacklist")?.let { blacklist ->
            blacklist.only("blocks", "fails")
            val source = blacklist.get("fails")?.let { fails ->
                BlacklistSource { _, _ -> throw IllegalStateException(fails.text()) }
            } ?: InMemoryBlacklistSource().apply {
                blacklist.get("blocks")?.strings().orEmpty().forEach { kind ->
                    when (kind) {
                        "principal" -> block(BlacklistKind.PRINCIPAL, BlacklistKind.principal("acme", "alice"))
                        "ip" -> block(BlacklistKind.IP, REMOTE_ADDRESS)
                        "device" -> block(BlacklistKind.DEVICE, DEVICE_ID)
                        else -> throw ScenarioFormatException("A blacklist blocks principal, ip or device, not $kind")
                    }
                }
            }
            BlacklistAttributeProvider(source)
        }
        return providers + listOfNotNull(blacklist)
    }

    /** One provider as the scenario declares it: its values, or a failure, or no answer. */
    private fun attributeProvider(node: JsonNode): AttributeProvider {
        node.only("stage", "declares", "values", "fails", "hangs")
        val stage = AttributeDeclaration.Stage.valueOf(node.get("stage")?.text() ?: "B")
        val declared = node.required("declares").fields().map { (path, type) ->
            val attributeType = ATTRIBUTE_TYPES[type.text()]
                ?: throw ScenarioFormatException("An attribute type is one of ${ATTRIBUTE_TYPES.keys}, not $type")
            AttributeDeclaration(path, attributeType, stage)
        }
        val types = declared.associate { it.path to it.type }
        val values = node.get("values")?.fields().orEmpty().mapValues { (path, value) ->
            val type = types[path] ?: throw ScenarioFormatException("A value for $path, which the provider does not declare")
            attributeValue(type, value)
        }
        val fails = node.get("fails")?.text()
        val hangs = node.get("hangs")?.bool() == true
        return object : AttributeProvider {
            override val attributes = declared

            override suspend fun fetch(request: AttributeRequest, names: Set<String>): Map<String, Any> {
                fails?.let { throw IllegalStateException(it) }
                if (hangs) awaitCancellation()
                return values.filterKeys { it in names }
            }
        }
    }

    /** A value as JSON writes it; the wrong JSON for the declared type is kept, to check it is unavailable. */
    private fun attributeValue(type: AttributeType, value: JsonNode): Any = when {
        value.isBoolean -> value.booleanValue()
        value.isArray -> value.strings().toSet()
        type == AttributeType.IP -> IpAddress.parse(value.text())
            ?: throw ScenarioFormatException("Not an IP address: $value")
        else -> value.text()
    }

    private fun facts(node: JsonNode): HttpFacts {
        node.only("method", "path", "query", "headers", "cookies", "hostApp", "requestAttributes", "remoteAddress")
        val headers = node.get("headers")?.fields().orEmpty().mapValues { (_, value) ->
            if (value.isArray) value.strings() else listOf(value.text())
        }
        return HttpFacts(
            method = node.get("method")?.text() ?: "GET",
            rawPath = node.get("path")?.text() ?: "/orders",
            rawQuery = node.get("query")?.textOrNull(),
            headers = Headers.of(headers),
            cookies = Cookies.of(cookies(node)),
            remoteAddress = node.get("remoteAddress")?.textOrNull() ?: REMOTE_ADDRESS,
            host = HostScope(node.get("hostApp")?.textOrNull()?.let(::AppId)),
            requestAttributes = node.get(
                "requestAttributes"
            )?.fields().orEmpty().mapValues { (_, value) -> value.text() },
        )
    }

    private fun JsonNode.tenant(): String = get("tenant")?.text() ?: "acme"

    private fun JsonNode.id(): String = get("id")?.text() ?: "alice"

    private companion object {
        const val REQUEST_ID = "scenario-request"

        /** The credential names the gateway oracle looks for, written here rather than read from the pipeline. */
        const val AUTHORIZATION = "authorization"
        const val DEFAULT_API_KEY_HEADER = "X-API-Key"
        const val REMOTE_ADDRESS = "10.0.0.1"
        const val PEER_PORT = 50000

        /** The device a `blacklist` that blocks `device` names; a request sends it as `CoSec-Device-Id`. */
        const val DEVICE_ID = "device-1"
        val ATTRIBUTE_TYPES = mapOf(
            "string" to AttributeType.STRING,
            "bool" to AttributeType.BOOL,
            "stringSet" to AttributeType.STRING_SET,
            "ip" to AttributeType.IP,
        )

        /** The time API keys are judged at, the default request time of the `engine` runner. */
        const val NOW = "2026-11-01T00:00:00Z"
        val CANCEL_POINTS = setOf("authentication", "memberships", "snapshot")
        val EMPTY: JsonNode = tools.jackson.databind.node.JsonNodeFactory.instance.objectNode()

        fun kind(name: String): DocumentKind = when (name) {
            "platform" -> DocumentKind.PLATFORM
            "app" -> DocumentKind.APP
            "tenant" -> DocumentKind.TENANT
            else -> throw ScenarioFormatException("A document is platform, app or tenant, not $name")
        }
    }
}

/**
 * A pipeline that answers API keys is built with a membership provider (UA-12). A scenario of the composite
 * authenticator that names none never reaches memberships; if it did, this one fails as a missing one would (503).
 */
private fun keysWithoutProvider(authentication: JsonNode): MembershipProvider? =
    if (authentication.get("result")?.text() != "composite") {
        null
    } else {
        MembershipProvider { _, _ -> throw IllegalStateException("The scenario names no membershipProvider.") }
    }

/**
 * The `X-` headers of [headers], lowercased and sorted: what a scenario that asks for them (`reportHeaders`) compares.
 * Whatever separates the `X` from the rest (`X_Trace`, `x.trace`), and with them any `CoSec` header spelled otherwise
 * than CoSec spells its own (`CoSec_Identity`): one that is forwarded is seen, or a scenario could not refuse it.
 */
private fun xHeadersOf(headers: HttpHeaders): List<String> =
    headers.headerNames().map {
        it.lowercase()
    }.filter { X_HEADER.containsMatchIn(it) || OTHER_COSEC.containsMatchIn(it) }.sorted()

private val X_HEADER = Regex("^x[^a-z0-9]")
private val OTHER_COSEC = Regex("^cosec(?!-[a-z0-9]+(-[a-z0-9]+)*$)")

/** A forwarded `CoSec-Identity` as the scenarios state it, outside the runner, which is large enough. */
private fun forwardedIdentity(header: String): JsonNode {
    val identity = IdentityCodec.decode(header)
    val node = JsonNodeFactory.instance.objectNode()
        .put("tenant", identity.tenant).put("sub", identity.subject)
        .put("app", identity.app).put("space", identity.space)
        .put("jti", identity.credential.id)
    node.putArray("roles").apply { identity.roles.sorted().forEach(::add) }
    // IDN-39: what else the principal is a member of, null when the header does not state it.
    val memberships = identity.memberships
    if (memberships == null) {
        node.putNull("memberships")
    } else {
        node.putObject("memberships").apply {
            putObject("spaces").apply {
                memberships.spaces.toSortedMap().forEach { (space, roles) ->
                    putArray(space).apply { roles.sorted().forEach(::add) }
                }
            }
            putArray("attachments").apply { memberships.attachments.forEach(::add) }
        }
    }
    return node
}
