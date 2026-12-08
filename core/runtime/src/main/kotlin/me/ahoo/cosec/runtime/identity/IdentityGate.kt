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

@file:OptIn(InternalCoSecApi::class)

package me.ahoo.cosec.runtime.identity

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.currentCoroutineContext
import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.api.principal.CoSecPrincipal
import me.ahoo.cosec.document.identity.IdentityCodec
import me.ahoo.cosec.model.Action
import me.ahoo.cosec.model.AppId
import me.ahoo.cosec.model.AuthzRequest
import me.ahoo.cosec.model.Environment
import me.ahoo.cosec.model.Identifiers
import me.ahoo.cosec.model.Match
import me.ahoo.cosec.model.Memberships
import me.ahoo.cosec.model.PolicyId
import me.ahoo.cosec.model.PrincipalId
import me.ahoo.cosec.model.Resource
import me.ahoo.cosec.model.RoleId
import me.ahoo.cosec.model.SpaceId
import me.ahoo.cosec.model.Subject
import me.ahoo.cosec.model.TenantId
import me.ahoo.cosec.model.scope.ScopeResolution
import me.ahoo.cosec.model.scope.ScopeResolver
import me.ahoo.cosec.model.scope.ScopeSubject
import me.ahoo.cosec.runtime.call.FallbackIds
import me.ahoo.cosec.runtime.http.CoSecParameters
import me.ahoo.cosec.runtime.http.HttpFacts
import me.ahoo.cosec.runtime.http.HttpMethods
import me.ahoo.cosec.runtime.http.Outcome
import me.ahoo.cosec.runtime.http.PathNormalizer
import me.ahoo.cosec.runtime.http.ProblemType
import me.ahoo.cosec.runtime.http.RequestGate
import me.ahoo.cosec.runtime.http.RequestIds
import me.ahoo.cosec.runtime.http.RequestSecurity
import me.ahoo.cosec.runtime.http.StatusMapping
import me.ahoo.cosec.runtime.http.TraceContext
import me.ahoo.cosec.spi.authn.AuthenticatedPrincipal
import me.ahoo.cosec.spi.authn.MembershipSource
import me.ahoo.cosec.spi.id.IdGenerator
import me.ahoo.cosec.spi.id.RandomIdGenerator
import me.ahoo.cosec.spi.identity.Identity
import me.ahoo.cosec.spi.identity.IdentityFormatException
import me.ahoo.cosec.spi.snapshot.SnapshotKey
import java.time.Clock
import java.time.Duration
import kotlin.coroutines.cancellation.CancellationException

private val log = KotlinLogging.logger {}

/**
 * The gate of a service behind a gateway (`cosec.pipeline.mode=gateway`): it trusts the network boundary and the
 * gateway in front, and reads who the caller is from the `CoSec-Identity` header the gateway forwarded ([IdentityCodec]),
 * with no keys, policies, snapshot or Redis of its own. The gateway strips any such header a client sends.
 *
 * - no header: the request proceeds as anonymous, and the service's own code decides;
 * - a header that cannot be read, is larger than [maxBytes] or arrives more than once, or an identity whose tenant can
 *   be no tenant id, such as one with `/` (#1403), which no gateway forwards: 400 `invalid-request`;
 * - a version this service does not read, or an identity from the future: 401 `token-invalid`;
 * - a credential past its expiry, or an identity older than [maxAge] (with [skew]), which limits replaying a captured
 *   header inside the network: 401 `token-expired`;
 * - otherwise the request proceeds as that principal, in that scope, with those roles and the other memberships the
 *   header states (`IDN-39`: its roles in other spaces and its attachments); never as anonymous instead.
 *
 * A host that decides with policies on the identity ([requireMemberships]: a control host, a service port) refuses a
 * header without `memberships` as malformed (400 `invalid-request`): a writer that leaves it out has not said what else
 * the principal is a member of, and a DENY attached to it, or one that reads a role it holds in another space, would
 * not apply. A service that only trusts the gateway reads such a header as before.
 */
@OptIn(InternalCoSecApi::class)
@InternalCoSecApi
class IdentityGate(
    /** `cosec.pipeline.identity.max-size`. */
    private val maxBytes: Int = IdentityCodec.READ_MAX_BYTES,
    /** `cosec.pipeline.identity.max-age`. */
    private val maxAge: Duration = DEFAULT_MAX_AGE,
    /** `cosec.authentication.revocation.skew`: how far the gateway's clock may be ahead of this service's. */
    private val skew: Duration = DEFAULT_SKEW,
    private val clock: Clock = Clock.systemUTC(),
    /** The ids of requests without a plain `CoSec-Request-Id` header. */
    idGenerator: IdGenerator = RandomIdGenerator,
    /** Where each refusal is counted and its reason logged, bounded (`OBS-7`): the response never carries it. */
    private val refusals: IdentityRefusals = IdentityRefusals(),
    /**
     * Whether a header must state the principal's whole memberships (`IDN-39`): on a host that decides with policies
     * on the identity (`cosec.pipeline.caller=forwarded-identity`), never on a service that only trusts the gateway.
     */
    private val requireMemberships: Boolean = false,
) : RequestGate {
    /** [idGenerator], falling back to a random id when it throws (round 2 M6). */
    private val ids = FallbackIds(idGenerator)

    init {
        require(maxBytes > 0) { "The identity size limit must be positive, not $maxBytes." }
        require(maxAge > Duration.ZERO) { "The identity maximum age must be positive, not $maxAge." }
        require(!skew.isNegative) { "The skew must not be negative, not $skew." }
    }

    /** Every answer is an outcome of `StatusMapping`: what nothing here models is a 500, never an exception. */
    @Suppress("TooGenericExceptionCaught")
    override suspend fun evaluate(facts: HttpFacts): Outcome {
        val requestId = facts.headers.values(CoSecParameters.REQUEST_ID).firstOrNull(RequestIds::isAcceptable)
            ?: ids.generate()
        val traceId = currentCoroutineContext()[TraceContext]?.traceId
        return try {
            decide(facts, requestId, traceId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error(e) { "Request [$requestId]: the forwarded identity could not be read." }
            StatusMapping.error(requestId, e, traceId)
        }
    }

    private fun decide(facts: HttpFacts, requestId: String, traceId: String?): Outcome {
        // Path, method and CoSec-* parameters under the pipeline's rules (PIP-5, PIP-14, PIP-18, PIP-30, SCP-4), so a
        // lockout check re-decides the same action and resource the gateway decided.
        val line = when (val parsed = parseLine(facts)) {
            is ParsedLine.Valid -> parsed
            is ParsedLine.Invalid -> return reject(requestId, ProblemType.INVALID_REQUEST, parsed.reason, traceId)
        }
        val headers = facts.headers.values(IdentityCodec.HEADER)
        if (headers.isEmpty()) {
            return StatusMapping.asserted(requestId, anonymous(requestId, facts, line), null)
        }
        if (headers.size > 1) {
            return reject(requestId, ProblemType.INVALID_REQUEST, "the identity header arrived more than once", traceId)
        }
        val identity = try {
            IdentityCodec.decode(headers.single(), maxBytes)
        } catch (e: IdentityFormatException) {
            val type = when (e.reason) {
                IdentityFormatException.Reason.UNSUPPORTED_VERSION, IdentityFormatException.Reason.UNBOUNDED ->
                    ProblemType.TOKEN_INVALID
                IdentityFormatException.Reason.MALFORMED, IdentityFormatException.Reason.OVERSIZE ->
                    ProblemType.INVALID_REQUEST
                // A later writer's member this version must understand and does not (IDN-41): it passes once this
                // service is upgraded, so 503, never 401, which a client takes as the end of its session.
                IdentityFormatException.Reason.UNSUPPORTED_MEMBER -> ProblemType.UNAVAILABLE
            }
            return reject(requestId, type, e.message.orEmpty(), traceId)
        }
        if (requireMemberships && identity.memberships == null) {
            return reject(requestId, ProblemType.INVALID_REQUEST, MEMBERSHIPS_MISSING, traceId)
        }
        return when (val admission = admit(identity, requestId, facts, line)) {
            is Admission.Admitted -> StatusMapping.asserted(requestId, admission.security, identity)
            is Admission.Refused -> reject(requestId, admission.type, admission.reason, traceId)
        }
    }

    /**
     * Whether [identity] may act here, and as what (`CTL-65`): the one function that turns an identity into a request's
     * security, for a header this gate read and for a caller the control plane's facade states in process, so both are
     * held to the same expiry, age, tenant and scope. A refusal is never anonymous.
     */
    @InternalCoSecApi
    fun admit(
        identity: Identity,
        requestId: String,
        facts: HttpFacts
    ): Admission = when (val parsed = parseLine(facts)) {
        is ParsedLine.Valid -> admit(identity, requestId, facts, parsed)
        is ParsedLine.Invalid -> Admission.Refused(ProblemType.INVALID_REQUEST, parsed.reason)
    }

    private fun admit(identity: Identity, requestId: String, facts: HttpFacts, line: ParsedLine.Valid): Admission {
        val now = clock.instant()
        identity.credential.expiresAt?.takeIf { it.isBefore(now.minus(skew)) }?.let {
            return Admission.Refused(ProblemType.TOKEN_EXPIRED, "the credential expired at $it")
        }
        if (identity.issuedAt.plus(maxAge).plus(skew).isBefore(now)) {
            return Admission.Refused(ProblemType.TOKEN_EXPIRED, "the identity was issued at ${identity.issuedAt}")
        }
        if (identity.issuedAt.isAfter(now.plus(skew))) {
            return Admission.Refused(ProblemType.TOKEN_INVALID, "the identity is from ${identity.issuedAt}")
        }
        validateIds(identity)?.let {
            return Admission.Refused(ProblemType.INVALID_REQUEST, it)
        }
        val security = security(identity, requestId, facts, line)
            ?: return Admission.Refused(ProblemType.INVALID_REQUEST, "the identity's scope does not resolve here")
        return Admission.Admitted(security)
    }

    /** Refusal reason when an identifier in [identity] violates CoSec's invariants, or null when all are valid. */
    private fun validateIds(identity: Identity): String? = when {
        !SnapshotKey.Tenant.isValidTenantId(identity.tenant) ->
            // The gateway refuses a token of such a tenant (`SCP-13`), so this one was not forwarded by it.
            "the identity's tenant cannot be a tenant id"
        !isValidSubject(identity.subject) ->
            // `IDN-12` / `IDN-10` / `IDN-38`: an authenticated principal never has a blank, reserved or malformed id.
            "the identity's subject cannot be a principal id"
        identity.app.isNotEmpty() && !ScopeResolver.isValidAppId(identity.app) ->
            "the identity's app cannot be an app id"
        !isValidSpace(identity.space) ->
            // `SCP-9`: neither `*` nor a reserved space is a space a principal can act in (`SpaceId("*")` would throw).
            "the identity's space cannot be a space id"
        !hasValidRolesAndCredential(identity) ->
            "the identity holds a malformed role or credential id"
        !hasValidMemberships(identity.memberships) ->
            "the identity holds a malformed membership space, role or attachment id"
        else -> null
    }

    private fun isValidSubject(subject: String): Boolean =
        subject.isNotBlank() && !Identifiers.isReserved(subject) && Identifiers.isWellFormed(subject)

    private fun isValidSpace(space: String): Boolean =
        space != Match.WILDCARD && !ScopeResolver.isReservedSpaceId(space) && Identifiers.isWellFormed(space)

    private fun hasValidRolesAndCredential(identity: Identity): Boolean =
        identity.credential.id.isNotEmpty() &&
            Identifiers.isWellFormed(identity.credential.id) &&
            identity.roles.all { it.isNotEmpty() && Identifiers.isWellFormed(it) }

    private fun hasValidMemberships(memberships: Identity.Memberships?): Boolean {
        memberships ?: return true
        return memberships.spaces.all { (space, roles) ->
            isValidSpace(space) && roles.all { it.isNotEmpty() && Identifiers.isWellFormed(it) }
        } && memberships.attachments.all { it.isNotEmpty() && Identifiers.isWellFormed(it) }
    }

    private sealed interface ParsedLine {
        class Valid(val method: String, val path: String, val parameters: CoSecParameters) : ParsedLine
        class Invalid(val reason: String) : ParsedLine
    }

    private fun parseLine(facts: HttpFacts): ParsedLine {
        val path = PathNormalizer.normalize(facts.rawPath)
            ?: return ParsedLine.Invalid(PathNormalizer.rejection(facts.rawPath))
        val parameters = CoSecParameters.read(facts)
            ?: return ParsedLine.Invalid("a CoSec-* parameter is ambiguous")
        if (HttpMethods.hasLowerCase(facts.method)) {
            return ParsedLine.Invalid("method")
        }
        return ParsedLine.Valid(HttpMethods.decidedAs(facts.method), path, parameters)
    }

    /** What [admit] answers: the request's security, or why the identity may not act here. */
    @InternalCoSecApi
    sealed interface Admission {
        @InternalCoSecApi
        class Admitted(val security: RequestSecurity) : Admission

        @InternalCoSecApi
        class Refused(val type: ProblemType, val reason: String) : Admission
    }

    private fun reject(requestId: String, type: ProblemType, reason: String, traceId: String?): Outcome {
        refusals.record(requestId, type, reason)
        return StatusMapping.identityRejected(requestId, type, reason, traceId)
    }

    private fun anonymous(requestId: String, facts: HttpFacts, line: ParsedLine.Valid): RequestSecurity {
        val memberships = Memberships(Memberships.Source.CLAIMS, emptyMap(), emptyList())
        val subject = ScopeSubject(TenantId.DEFAULT, false, memberships)
        val resolution = ScopeResolver.resolve(subject, "", facts.host)
        val scope = (resolution as ScopeResolution.Resolved).scope
        return RequestSecurity(requestId, null, scope, memberships, request(ANONYMOUS, requestId, facts, line))
    }

    /** The principal the gateway verified, in the scope it decided in; null when that scope does not resolve here. */
    private fun security(
        identity: Identity,
        requestId: String,
        facts: HttpFacts,
        line: ParsedLine.Valid,
    ): RequestSecurity? {
        val tenant = TenantId(identity.tenant)
        val memberships = memberships(identity)
        // A `jwt` credential is the one that may use break-glass (RC1-26). The gateway names it only for CoSec's own token;
        // a service that states its identity directly (a control host's service port, IdentityHeader.write) writes the
        // method itself, and the record marks such an identity as asserted.
        val principal = AuthenticatedPrincipal(
            PrincipalId(identity.subject),
            tenant,
            MembershipSource.Claims(memberships),
            identity.claims,
            identity.credential,
            breakGlass = identity.credential.method == Identity.Method.JWT &&
                identity.credential.kind == Identity.Credential.Kind.PERSON,
            issuedAt = identity.credential.issuedAt,
            apiKeyCredential = false,
            app = identity.app.takeIf(ScopeResolver::isValidAppId)?.let(::AppId),
            // CoSec's own token's session, as the gateway verified it: what a switch here issues from (IDN-22).
            session = identity.credential.session,
        )
        val resolution = ScopeResolver.resolve(
            // The forwarded identity is the credential here, and its app the one the credential declared (`SCP-11`).
            ScopeSubject(tenant, true, memberships, identity.app.ifEmpty { null }),
            identity.space,
            facts.host,
        )
        val scope = (resolution as? ScopeResolution.Resolved)?.scope ?: return null
        // The gateway's credential decides here too: a capped one is granted nothing by name, an API key no break-glass.
        val subject = Subject(
            identity.subject,
            true,
            identity.claims,
            principal.principalBindings,
            principal.breakGlass,
        )
        val request = request(subject, requestId, facts, line)
        return RequestSecurity(requestId, principal, scope, memberships, request, identity = identity)
    }

    /**
     * The memberships [identity] states (`IDN-39`): its roles under its own space, each other space's, and its
     * attachments. One fact, one place: the codec refuses the own space under `memberships`.
     */
    private fun memberships(identity: Identity): Memberships {
        val own = SpaceId(identity.space) to identity.roles.mapTo(LinkedHashSet(), ::RoleId)
        val stated = identity.memberships
        if (stated == null || stated == Identity.Memberships.NONE) {
            return Memberships(Memberships.Source.CLAIMS, mapOf(own), emptyList())
        }
        val roles = LinkedHashMap<SpaceId, Set<RoleId>>()
        roles[own.first] = own.second
        stated.spaces.forEach { (space, held) -> roles[SpaceId(space)] = held.mapTo(LinkedHashSet(), ::RoleId) }
        return Memberships(Memberships.Source.CLAIMS, roles, stated.attachments.map(::PolicyId))
    }

    private fun request(subject: Subject, requestId: String, facts: HttpFacts, line: ParsedLine.Valid) =
        AuthzRequest(
            subject = subject,
            action = Action("http", line.method),
            resource = Resource("http", line.path, emptyMap()),
            environment = Environment(facts.remoteAddress, requestId, line.parameters.deviceId, false),
        )

    @InternalCoSecApi
    companion object {
        val DEFAULT_MAX_AGE: Duration = Duration.ofSeconds(60)
        val DEFAULT_SKEW: Duration = Duration.ofSeconds(5)

        /** Why a host that decides on the identity refuses a header without `memberships` (`IDN-39`). */
        const val MEMBERSHIPS_MISSING = "The identity header is malformed: [memberships] is missing, and this host " +
            "decides on the identity, so it needs every space's roles and the attachments (IDN-39)."

        private val ANONYMOUS = Subject(
            CoSecPrincipal.ANONYMOUS_ID,
            false,
            emptyMap(),
            false,
            false,
        )
    }
}
