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

package me.ahoo.cosec.spi.authn

import me.ahoo.cosec.annotations.CoSecSpi
import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.model.AppId
import me.ahoo.cosec.model.Identifiers
import me.ahoo.cosec.model.Memberships
import me.ahoo.cosec.model.PrincipalId
import me.ahoo.cosec.model.RoleId
import me.ahoo.cosec.model.SpaceId
import me.ahoo.cosec.model.TenantId
import me.ahoo.cosec.spi.identity.Identity
import me.ahoo.cosec.spi.membership.MembershipClaims
import me.ahoo.cosec.spi.snapshot.SnapshotKey
import me.ahoo.cosec.spi.token.TokenSession
import me.ahoo.cosec.spi.token.VerifiedToken
import java.time.Instant
import java.util.Collections

/**
 * Turns a request's credentials into a principal (RFC 0006 §5.3.2).
 *
 * Must not block the calling thread, which may be an event loop: an implementation that needs a blocking client moves
 * the call to its own bounded executor (§7.7). Report a failed dependency as [AuthnResult.Unavailable] rather than by
 * throwing; the pipeline treats a thrown exception the same way, and both deny with 503.
 * Its timeout is cooperative: the pipeline cancels a late call and waits for it to return, so a blocking client goes
 * in `runInterruptible(myDispatcher)` and keeps timeouts of its own (RC1-14, `wiki/architecture/extending.md`).
 */
@CoSecSpi
fun interface Authenticator {
    suspend fun authenticate(credentials: Credentials): AuthnResult
}

/**
 * The credentials of a request, as the pipeline reads them: the token from the `Authorization` header, else (when
 * allowed) the query parameter of that name, else (when allowed) the cookie; the API key from its own header. The
 * header is the channel a client sets on purpose, the others are fallbacks for clients that cannot set it. Null when
 * absent.
 */
class Credentials(val token: String?, val apiKey: String?) {
    val isEmpty: Boolean get() = token == null && apiKey == null

    override fun toString(): String = "Credentials(token=${token?.let { "***" }}, apiKey=${apiKey?.let { "***" }})"
}

sealed interface AuthnResult {
    /**
     * [method] names how the principal authenticated, as [Identity.Method] does everywhere else: [Identity.Method.JWT],
     * [Identity.Method.API_KEY] and [Identity.Method.SERVICE] are CoSec's own (`jwt`, `api-key`, `service` in an audit
     * record and in `CoSec-Identity`), and an authenticator for another kind of credential names its own, any non-empty
     * name. One that names `api-key` or `service` names a workload's credential ([AuthenticatedPrincipal.workload]). The audit record carries the
     * method of the principal's credential when it has one, and this one when it has none.
     */
    class Authenticated(val principal: AuthenticatedPrincipal, val method: Identity.Method) : AuthnResult

    /** The request carries no credentials. */
    data object Anonymous : AuthnResult

    /**
     * The credentials are not valid. The request is evaluated as anonymous; a deny then answers 401 with [reason]
     * (RFC 0006 K2, Q2). [refused] names whose credential it was, when that is known (a disabled key, a principal the
     * membership provider no longer knows): for audit, never as the subject.
     */
    class Rejected(val reason: RejectReason, val refused: RefusedCredential? = null) : AuthnResult

    /** Whose credential was refused, and which one (a token's `jti`, an API key's id), for audit only. */
    class RefusedCredential(val tenant: TenantId, val principal: PrincipalId, val credentialId: String?) {
        override fun toString(): String = "${principal.value}@${tenant.value}" + (credentialId?.let { " ($it)" } ?: "")
    }

    /** A dependency the authenticator needs failed, such as the API key store: 503. */
    class Unavailable(val cause: Throwable) : AuthnResult

    /**
     * Why a credential was rejected. A set that grows: a minor release may add a member (RFC 0010 Q6), so a `when`
     * over it needs an `else`.
     */
    enum class RejectReason {
        TOKEN_INVALID,
        TOKEN_EXPIRED,
        TOKEN_REVOKED,
        API_KEY_INVALID,

        /** A token that delegates (an `act` claim, RFC 0009 §6): invalid to the client, named in audit (`IDN-4`). */
        DELEGATION_UNSUPPORTED,

        /**
         * A token issued, or valid from, later than the verifier's clock beyond the skew it tolerates: an issuer's clock
         * running ahead (`IDN-29`). Invalid to the client (`token-invalid`); named in the decision event, so that an
         * operator looks at clocks rather than keys.
         */
        TOKEN_NOT_YET_VALID,
    }
}

/**
 * Who the credentials prove the caller is.
 *
 * [Identity.Method.JWT] names CoSec's own token and nothing else: a principal whose [credential] has that method is made
 * only through the internal constructor, by CoSec's token authenticator, which also sets [breakGlass]. The public
 * constructors refuse it, so no other authenticator can be taken for CoSec's token by its name (RC1-26).
 *
 * Its [attributes] are what the application reads from its `SecurityContext` and what every further check of the
 * request decides on (`AuthorizationChecker`): read-only, so that nothing an application could set reaches a decision.
 * The authenticator hands its map over and must not change it afterwards, and puts only immutable values in it:
 * strings, booleans, numbers, and immutable lists and maps of them.
 */
class AuthenticatedPrincipal @InternalCoSecApi constructor(
    val id: PrincipalId,
    val tenant: TenantId,
    /** Where the principal's memberships come from (RFC 0004 §4.5). */
    val membershipSource: MembershipSource,
    attributes: Map<String, Any>,
    /** The credential that proved it, by id and expiry, never its value: a gateway forwards it with the identity. */
    val credential: Identity.Credential?,
    /**
     * Whether the principal's break-glass bindings may apply: only for a principal CoSec's own token verifier
     * verified, by provenance, never by a name a credential carries. So an API key, a token another verifier accepted,
     * a credential of another authenticator, whatever it is called, and a principal without a credential never get it
     * (RFC 0009 §4.2, `BRK-8`). It goes with [Identity.Method.JWT], which a gateway forwards for CoSec's tokens only.
     */
    val breakGlass: Boolean,
    /**
     * When the credential was issued (a token's `iat`), so that a later revocation of the principal's tokens can be told
     * apart from an earlier one: CoSec's token authenticator sets it, an approval records it with the credential's id
     * (RC1-11). Null when the credential does not say, which a revocation of the principal's tokens takes as revoked:
     * an approval by such a principal is taken back by any revocation of its tokens.
     */
    val issuedAt: Instant?,
    /** Set by CoSec's API key authenticator: by provenance, as [breakGlass] ([apiKey]). */
    private val apiKeyCredential: Boolean,
    /**
     * The app the credential declares (RFC 0012 §3.5), null when it declares none. A host with an app refuses a
     * credential declaring another or none (`SCP-11`).
     */
    val app: AppId?,
    /**
     * The session of CoSec's own token (`sid`, `auth_time`, `cosec.generation`, RFC 0009), by provenance as [breakGlass]:
     * CoSec's token authenticator sets it, and nothing else can. Null for any other credential, and for a token of no
     * session. What a tenant switch issues from, after it has checked the session is still live (`IDN-22`). CoSec's own:
     * an application reads the session's login time nowhere, and issues from it only through `cosec-login`.
     */
    @property:InternalCoSecApi
    val session: TokenSession?,
) {
    /**
     * What the credential says about the principal, such as a token's `attributes` claim: an unmodifiable view of the map
     * the authenticator handed over, with no copy, so a cast to a mutable map cannot change it.
     */
    val attributes: Map<String, Any> = Collections.unmodifiableMap(attributes)

    init {
        val personsToken = credential?.method == Identity.Method.JWT && credential.kind == Identity.Credential.Kind.PERSON
        require(breakGlass == personsToken) {
            "The authentication method [${Identity.Method.JWT}] is CoSec's own token's, and only a person's may use " +
                "break-glass: name another authenticator's method otherwise (RFC 0010 C3, IDN-44)."
        }
        require(session == null || credential?.method == Identity.Method.JWT) {
            "Only CoSec's own token has a session (RFC 0009)."
        }
    }

    /**
     * RC1-26 (`BRK-8`): [Identity.Method.JWT] is CoSec's own token's, whatever its kind; only CoSec's token
     * authenticator, through the internal constructor, makes a principal with it. Another authenticator that names it
     * throws here, so audit and a forwarded identity never label its credential as CoSec's token.
     */
    private fun requireNotCoSecToken() {
        require(credential?.method != Identity.Method.JWT) {
            "The authentication method [${Identity.Method.JWT}] is CoSec's own token's, whatever the credential's kind: " +
                "name your authenticator's own method (RC1-26)."
        }
    }

    /**
     * RC1-52 (`IDN-10`): an id with an unpaired surrogate would share a Redis key with another id. Another authenticator
     * that gives one throws here, from the public constructors, which the pipeline answers 503, as it answers any
     * authenticator that throws. CoSec's own authenticators check the ids where they read them (a token's claims, an
     * [me.ahoo.cosec.spi.apikey.ApiKey], a forwarded identity), so the constructor they use does not scan them twice
     * on every request.
     */
    private fun requireWellFormed() {
        require(wellFormed()) {
            "Principal [${Identifiers.printable(id.value)}] of tenant [${Identifiers.printable(tenant.value)}] holds an " +
                "id with an unpaired UTF-16 surrogate: its id, tenant, credential id or memberships."
        }
    }

    /** Enforces `IDN-12` (non-reserved principal id) and `SCP-13` (valid tenant id) on public constructors. */
    private fun requireValidIdentity() {
        require(!Identifiers.isReserved(id.value)) {
            "Principal [${Identifiers.printable(id.value)}] names a subject reserved for CoSec."
        }
        require(SnapshotKey.Tenant.isValidTenantId(tenant.value)) {
            "Principal [${Identifiers.printable(id.value)}] belongs to a tenant that cannot be a tenant id: " +
                "[${Identifiers.printable(tenant.value)}]."
        }
    }

    /** Whether every id the principal holds follows the text rule of ids ([Identifiers]). */
    private fun wellFormed(): Boolean {
        if (!Identifiers.isWellFormed(id.value) || !Identifiers.isWellFormed(tenant.value)) {
            return false
        }
        if (credential != null && !Identifiers.isWellFormed(credential.id)) {
            return false
        }
        if (app != null && !Identifiers.isWellFormed(app.value)) {
            return false
        }
        return when (membershipSource) {
            is MembershipSource.Claims -> Identifiers.isWellFormed(membershipSource.memberships)
            is MembershipSource.Provider -> membershipSource.cap.orEmpty().all { (space, roles) ->
                Identifiers.isWellFormed(space.value) && roles.all { Identifiers.isWellFormed(it.value) }
            }
            is MembershipSource.Unusable -> true
        }
    }

    /** A principal another authenticator proved: never break-glass. */
    constructor(
        id: PrincipalId,
        tenant: TenantId,
        membershipSource: MembershipSource,
        attributes: Map<String, Any> = emptyMap(),
        credential: Identity.Credential? = null,
        app: AppId? = null,
    ) : this(
        id,
        tenant,
        membershipSource,
        attributes,
        credential,
        breakGlass = false,
        issuedAt = null,
        apiKeyCredential = false,
        app = app,
        session = null,
    ) {
        requireWellFormed()
        requireValidIdentity()
        requireNotCoSecToken()
    }

    /**
     * [memberships] are the claims of the token (RFC 0004 §4.5.1); null when the token asks for the
     * `MembershipProvider` (§4.5.2).
     */
    constructor(
        id: PrincipalId,
        tenant: TenantId,
        memberships: Memberships?,
        attributes: Map<String, Any> = emptyMap(),
        credential: Identity.Credential? = null,
        app: AppId? = null,
    ) : this(
        id,
        tenant,
        memberships?.let(MembershipSource::Claims) ?: MembershipSource.Provider.UNCAPPED,
        attributes,
        credential,
        breakGlass = false,
        issuedAt = null,
        apiKeyCredential = false,
        app = app,
        session = null,
    ) {
        requireWellFormed()
        requireValidIdentity()
        requireNotCoSecToken()
    }

    /**
     * Whether an API key proved the principal: so CoSec's API key authenticator says, by provenance, and so does any
     * credential named [Identity.Method.API_KEY], a gateway's forwarded identity among them. What it may do is read from
     * [workload], which counts it among the workloads' credentials; nothing is decided on this alone.
     */
    val apiKey: Boolean get() = apiKeyCredential || credential?.method == Identity.Method.API_KEY

    /**
     * Whether a workload's credential proved the principal (`IDN-34`, `IDN-44`): one whose [Identity.Credential.kind] is
     * not a person's, which every credential declares (an API key's and a service's own identity are workloads' by
     * construction, a gateway's forwarded identity says which), or none at all, or an API key by CoSec's authenticator's
     * provenance. A workload never approves a change, is never the control plane's trust root (RC1-11) and never uses
     * break-glass. What the credential is named, its method, decides nothing: it is a label.
     */
    val workload: Boolean get() = apiKeyCredential || credential?.kind != Identity.Credential.Kind.PERSON

    /** The claimed memberships; null when they come from the provider or cannot be used. */
    val memberships: Memberships? get() = (membershipSource as? MembershipSource.Claims)?.memberships

    /**
     * Whether what is bound to the principal by name grants it anything: not for a credential with a role cap (RFC 0009
     * §4.2), whose cap is in [membershipSource] or, behind a gateway, in [credential]. The DENYs bound to it still apply.
     */
    val principalBindings: Boolean
        get() = (membershipSource as? MembershipSource.Provider)?.cap == null && credential?.capped != true
}

/** Where a principal's memberships come from (RFC 0004 §4.5). */
sealed interface MembershipSource {
    /** The token's `roles` and `policies` claims (§4.5.1). */
    class Claims(val memberships: Memberships) : MembershipSource {
        init {
            require(memberships.source == Memberships.Source.CLAIMS) {
                "Claimed memberships must have the source CLAIMS, not ${memberships.source}."
            }
        }
    }

    /**
     * Ask the `MembershipProvider` (§4.5.2): a token that carries the provider marker, or an API key (RFC 0009 §4.2).
     * The credential is refused when the provider does not know the principal or says it is not active (`IDN-3`).
     *
     * [cap], when not null, only narrows what the provider answers: the roles outside it are dropped, matched exactly
     * by space and role (`IDN-2`). An empty cap leaves no roles; null leaves the memberships as they are. The directly
     * attached policies stay, for their DENYs: a cap is expressed in roles, so they grant a capped credential nothing,
     * and restrict it as they restrict its principal (RC1-1).
     */
    class Provider(val cap: Map<SpaceId, Set<RoleId>>? = null) : MembershipSource {
        companion object {
            /** The provider's memberships as they are. */
            val UNCAPPED: Provider = Provider()

            /** A cap of [roles], written as in claims and in documents: `role`, or `role@space`. */
            fun capped(roles: Collection<String>): Provider = Provider(MembershipClaims.parse(roles, emptyList()).roles)
        }
    }

    /**
     * The token's membership claims cannot be used, such as an unknown marker or a marker together with claims
     * (`MEM-1`). The request fails closed with `Indeterminate(MembershipUnavailable)`, never with no memberships.
     */
    class Unusable(val reason: String) : MembershipSource

    companion object {
        /**
         * The source a verified token states (RFC 0004 §4.5): no marker means its claims; the provider marker alone
         * means the provider; any other marker, or the marker together with `roles` or `policies` claims, is unusable.
         */
        fun of(token: VerifiedToken): MembershipSource =
            of(token.principal, token.roles, token.policies, token.membershipMarker)

        /** The source of a token of [principal] with those claims, as [of] a verified token. */
        fun of(principal: String, roles: Set<String>, policies: Set<String>, marker: String?): MembershipSource {
            marker ?: return Claims(MembershipClaims.parse(roles, policies))
            return when {
                marker != MembershipClaims.PROVIDER ->
                    Unusable("The token of principal [$principal] has an unknown membership marker [$marker].")

                roles.isNotEmpty() || policies.isNotEmpty() -> Unusable(
                    "The token of principal [$principal] asks for a membership provider but also claims roles or policies."
                )

                else -> Provider.UNCAPPED
            }
        }
    }
}
