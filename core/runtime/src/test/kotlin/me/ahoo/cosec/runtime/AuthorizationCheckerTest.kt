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

package me.ahoo.cosec.runtime

import io.mockk.mockk
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.cosec.annotations.ExperimentalCoSecApi
import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.api.context.SecurityContext
import me.ahoo.cosec.document.PolicyDocumentCompiler
import me.ahoo.cosec.document.SnapshotDocuments
import me.ahoo.cosec.engine.CoSecEngine
import me.ahoo.cosec.engine.CompiledDocument
import me.ahoo.cosec.engine.Engine
import me.ahoo.cosec.engine.EngineRequest
import me.ahoo.cosec.engine.Evaluation
import me.ahoo.cosec.engine.SnapshotView
import me.ahoo.cosec.engine.TraceLevel
import me.ahoo.cosec.model.Action
import me.ahoo.cosec.model.AppId
import me.ahoo.cosec.model.BindingId
import me.ahoo.cosec.model.Memberships
import me.ahoo.cosec.model.PolicyId
import me.ahoo.cosec.model.PrincipalId
import me.ahoo.cosec.model.Resource
import me.ahoo.cosec.model.decision.BindingRef
import me.ahoo.cosec.model.decision.Cause
import me.ahoo.cosec.model.decision.Decision
import me.ahoo.cosec.model.decision.DocumentKind
import me.ahoo.cosec.runtime.PipelineFixtures.authenticated
import me.ahoo.cosec.runtime.PipelineFixtures.authenticator
import me.ahoo.cosec.runtime.PipelineFixtures.claims
import me.ahoo.cosec.runtime.PipelineFixtures.facts
import me.ahoo.cosec.runtime.http.PathNormalizer
import me.ahoo.cosec.runtime.http.RequestSecurity
import me.ahoo.cosec.runtime.snapshot.SnapshotViews
import me.ahoo.cosec.runtime.snapshot.ViewKey
import me.ahoo.cosec.spi.authn.AuthenticatedPrincipal
import me.ahoo.cosec.spi.authn.MembershipSource
import me.ahoo.cosec.spi.membership.MembershipAnswer
import me.ahoo.cosec.spi.membership.MembershipProvider
import me.ahoo.cosec.spi.snapshot.SnapshotKey
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.CompletableFuture
import kotlin.coroutines.cancellation.CancellationException

/** RFC 0006 §7.6: checks evaluate as the permitted request's principal and scope, and fail closed. */
class AuthorizationCheckerTest {
    private val platform = PolicyDocumentCompiler().compile(
        SnapshotKey.Platform,
        SnapshotDocuments.read(
            (
                """{"schema":2,"revision":1,"publishedAt":"2026-10-26T00:00:00Z","policies":[""" +
                    """{"id":"read","statements":[{"effect":"allow","action":"http:GET","resource":"http:path:/orders/**"}]},""" +
                    """{"id":"order","statements":[{"effect":"allow","action":"order:read","resource":"order/{id}"}]},""" +
                    """{"id":"open","statements":[{"effect":"allow","action":"http:*","resource":"http:path:/salaries/**"}]},""" +
                    """{"id":"no-read","statements":[{"effect":"deny","action":"http:GET","resource":"http:path:/salaries/**"}]},""" +
                    """{"id":"control","statements":[{"effect":"allow","action":"cosec:read","resource":"doc/**"}]},""" +
                    """{"id":"rank","statements":[{"effect":"allow","action":"cosec:approve","resource":"doc/**",""" +
                    """"condition":{"eq":["subject.attributes.level","3"]}}]}],""" +
                    """"bindings":[{"id":"g:read","subject":"*","app":"*","space":"*","policy":"read"},""" +
                    """{"id":"g:order","subject":"*","app":"*","space":"*","policy":"order"},""" +
                    """{"id":"g:open","subject":"*","app":"*","space":"*","policy":"open"},""" +
                    """{"id":"g:no-read","subject":"*","app":"*","space":"*","policy":"no-read"},""" +
                    """{"id":"g:control","subject":"*","app":"cosec-control","space":"","policy":"control"},""" +
                    """{"id":"g:rank","subject":"*","app":"cosec-control","space":"","policy":"rank"}]}"""
                ).encodeToByteArray()
        ),
    )

    /** Installed, except after [fail] is set. */
    private inner class Views : SnapshotViews {
        var fail = false

        /** When set, no view is installed and a load never answers; [loading] says it was asked. */
        var hang: CompletableFuture<SnapshotView>? = null
        val loading = kotlinx.coroutines.CompletableDeferred<Unit>()

        override fun peek(key: ViewKey): SnapshotView? = if (fail || hang != null) null else view(key)

        override fun load(key: ViewKey): CompletableFuture<SnapshotView> {
            hang?.let {
                loading.complete(Unit)
                return it
            }
            if (fail) {
                return CompletableFuture.failedFuture(IllegalStateException("down"))
            }
            return CompletableFuture.completedFuture(view(key))
        }

        private fun view(key: ViewKey) = SnapshotView(
            platform,
            null,
            key.tenant?.let { CompiledDocument.tenant(it, emptyList(), emptyList()) },
        )
    }

    private val views = Views()
    private val pipeline = PipelineFixtures.pipeline(
        authenticator = authenticator(authenticated(claims())),
        engine = CoSecEngine,
        views = views,
    )
    private val checker = AuthorizationChecker(pipeline)

    /** A permitted request of a credential declaring [app]. */
    private fun permitted(app: String?): RequestSecurity {
        val pipeline = PipelineFixtures.pipeline(
            authenticator = authenticator(authenticated(claims(), app = app)),
            engine = CoSecEngine,
            views = views,
        )
        return runBlocking { pipeline.evaluate(facts("/orders/1")) }.security!!
    }

    private fun permitted(): RequestSecurity {
        val outcome = runBlocking { pipeline.evaluate(facts("/orders/1")) }
        outcome.proceed.assert().isTrue()
        return outcome.security!!
    }

    @Test
    fun checksAsThePermittedPrincipal() = runBlocking<Unit> {
        val security = permitted()
        checker.check(security.securityContext, "http:GET", "/orders/2").assert().isTrue()
        checker.check(security.securityContext, "http:DELETE", "/orders/2").assert().isFalse()
        checker.check(security.securityContext, "order:read", "order/42").assert().isTrue()
        checker.check(security.securityContext, "order:write", "order/42").assert().isFalse()
        checker.check(security, Action("http", "GET"), Resource("http", "/other", emptyMap())).assert().isFalse()
    }

    /** What Wow records: which statement permitted the check, and through which binding of which document. */
    @Test
    fun decidesWithTheStatementAndBindingThatPermitted() = runBlocking<Unit> {
        val context = permitted().securityContext
        val permit = checker.decide(context, "order:read", "order/42")
        permit.assert().isInstanceOf(Decision.Permit::class.java)
        val by = (permit as Decision.Permit).by
        by.policy.assert().isEqualTo(PolicyId("order"))
        by.index.assert().isEqualTo(0)
        by.via.assert().isEqualTo(BindingRef.Bound(BindingId("g:order"), DocumentKind.PLATFORM))
        checker.decide(context, "order:write", "order/42").assert().isEqualTo(Decision.Deny(null))
    }

    @Test
    fun checkIsWhetherDecidePermits() = runBlocking<Unit> {
        val context = permitted().securityContext
        val cases = listOf(
            "http:GET" to "/orders/2",
            "http:DELETE" to "/orders/2",
            "order:read" to "order/42",
            "order:write" to "order/42",
            "GET" to "/orders/2",
        )
        for (failing in listOf(false, true)) {
            views.fail = failing
            for ((action, resource) in cases) {
                val decision = checker.decide(context, action, resource)
                checker.check(context, action, resource).assert().isEqualTo(decision is Decision.Permit)
            }
        }
    }

    /** Fails on the `fail:*` actions, as a defect or a cancellation from inside the check would; decides the rest. */
    private object FailingEngine : Engine by CoSecEngine {
        override fun evaluate(request: EngineRequest, snapshot: SnapshotView, trace: TraceLevel): Evaluation =
            when (request.request.action.verb.takeIf { request.request.action.namespace == "fail" }) {
                "throw" -> throw IllegalStateException("broken")
                "cancel" -> throw CancellationException("cancelled inside the check")
                else -> CoSecEngine.evaluate(request, snapshot, trace)
            }
    }

    private fun failingChecker(): Pair<AuthorizationChecker, RequestSecurity> {
        val pipeline = PipelineFixtures.pipeline(
            authenticator = authenticator(authenticated(claims())),
            engine = FailingEngine,
            views = views,
        )
        val security = runBlocking { pipeline.evaluate(facts("/orders/1")) }.security!!
        return AuthorizationChecker(pipeline) to security
    }

    @Test
    fun aFailingCheckIsIndeterminateNeverAPermit() = runBlocking<Unit> {
        val (checker, security) = failingChecker()
        val failed = checker.decide(security.securityContext, "fail:throw", "fail/1")
        failed.assert().isInstanceOf(Decision.Indeterminate::class.java)
        // UA-16: the check's own failure, never a platform document that could not be read.
        ((failed as Decision.Indeterminate).cause as Cause.CheckFailed).error
            .assert().isInstanceOf(IllegalStateException::class.java)
        checker.check(security.securityContext, "fail:throw", "fail/1").assert().isFalse()
        // A cancellation from inside the check, while the caller still runs, is a failure of the check.
        val cancelled = checker.decide(security.securityContext, "fail:cancel", "fail/1")
        (cancelled as Decision.Indeterminate).cause.assert().isInstanceOf(Cause.CheckFailed::class.java)
        checker.check(security.securityContext, "fail:cancel", "fail/1").assert().isFalse()
    }

    @Test
    fun theCallersOwnCancellationPropagates() = runBlocking<Unit> {
        val (checker, security) = failingChecker()
        var propagated = false
        val job = launch {
            try {
                currentCoroutineContext().cancel()
                checker.decide(security.securityContext, "fail:cancel", "fail/1")
            } catch (e: CancellationException) {
                propagated = true
                throw e
            }
        }
        job.join()
        job.isCancelled.assert().isTrue()
        propagated.assert().isTrue()
    }

    /** `PIP-3`: the caller's cancellation while the check waits for its view is not a failure of the check. */
    @Test
    fun aCancellationWhileTheCheckLoadsItsViewPropagates() = runBlocking<Unit> {
        val (checker, security) = failingChecker()
        views.hang = CompletableFuture()
        var decided: Decision? = null
        var propagated = false
        val job = launch {
            try {
                decided = checker.decide(security.securityContext, "order:read", "order/1")
            } catch (e: CancellationException) {
                propagated = true
                throw e
            }
        }
        views.loading.await()
        job.cancel()
        job.join()
        job.isCancelled.assert().isTrue()
        propagated.assert().isTrue()
        decided.assert().isNull()
    }

    @Test
    fun theSecurityContextCarriesTheValidatedScope() {
        val context = permitted().securityContext
        context.principal.id.assert().isEqualTo(PipelineFixtures.PRINCIPAL.value)
        context.tenantId.assert().isEqualTo(PipelineFixtures.TENANT.value)
        context.scope.appId.assert().isEmpty()
        context.scope.roles.assert().isEmpty()
    }

    @Test
    fun decidesInTheDefaultSpaceOfAnotherApp() = runBlocking<Unit> {
        val security = permitted("cosec-control")
        val control = AppId("cosec-control")
        val read = Action("cosec", "read")
        val doc = Resource("doc", "tenant/a", emptyMap())
        checker.decide(security, control, read, doc).assert().isInstanceOf(Decision.Permit::class.java)
        // RFC 0012 §3.5: a credential for another app, or for none, is not in the control app.
        checker.decide(permitted("order"), control, read, doc).assert().isEqualTo(Decision.Deny(null))
        checker.decide(permitted(null), control, read, doc).assert().isEqualTo(Decision.Deny(null))
        checker.decide(security, control, Action("cosec", "write"), doc).assert().isEqualTo(Decision.Deny(null))
        views.fail = true
        checker.decide(security, control, read, doc).assert().isInstanceOf(Decision.Indeterminate::class.java)
    }

    /** RFC 0007 §7.5, round-2 review R3: a recorded principal is checked again without minting a permitted request. */
    @Test
    fun decidesAsARecordedPrincipalWithoutMintingARequest() = runBlocking<Unit> {
        val security = permitted()
        val control = AppId("cosec-control")
        val approve = Action("cosec", "approve")
        val doc = Resource("doc", "tenant/a", emptyMap())
        fun ada(level: Any, source: MembershipSource = MembershipSource.Claims(security.memberships)) =
            AuthenticatedPrincipal(
                PrincipalId("ada"),
                PipelineFixtures.TENANT,
                source,
                mapOf("level" to level)
            )
        checker.decide(security, control, approve, doc).assert().isEqualTo(Decision.Deny(null))
        checker.decideAs(security, ada(3), security.memberships, control, approve, doc).assert()
            .isInstanceOf(Decision.Permit::class.java)
        checker.decideAs(
            security,
            ada(2),
            security.memberships,
            control,
            approve,
            doc
        ).assert().isEqualTo(Decision.Deny(null))
        // RFC 0009 §4.2: memberships from a provider are asked about again; a pipeline without one cannot say.
        checker.decideAs(
            security,
            ada(3, MembershipSource.Provider.UNCAPPED),
            security.memberships,
            control,
            approve,
            doc
        )
            .assert().isInstanceOf(Decision.Indeterminate::class.java)
        views.fail = true
        checker.decideAs(security, ada(3), security.memberships, control, approve, doc).assert()
            .isInstanceOf(Decision.Indeterminate::class.java)
        // Only the pipeline makes a RequestSecurity: what is public on it hands none out (internal names are mangled).
        RequestSecurity::class.java.methods.filter { it.returnType == RequestSecurity::class.java && '$' !in it.name }
            .map { it.name }.assert().isEmpty()
    }

    /**
     * `PIP-26`: once the adapter that bound a request has ended it, no check permits as it, in any form: the public one,
     * the control plane's in another app, and as a recorded principal. Until then, however long, it is answered.
     */
    @Test
    fun `a check of a request its adapter ended is denied in every form`() = runBlocking<Unit> {
        val security = permitted("cosec-control")
        val control = AppId("cosec-control")
        val read = Action("cosec", "read")
        val doc = Resource("doc", "tenant/a", emptyMap())
        val ada = AuthenticatedPrincipal(
            PrincipalId("ada"),
            PipelineFixtures.TENANT,
            MembershipSource.Claims(security.memberships),
            mapOf("level" to 3),
        )
        val approve = Action("cosec", "approve")
        checker.check(security.securityContext, "order:read", "order/42").assert().isTrue()
        checker.decide(security, control, read, doc).assert().isInstanceOf(Decision.Permit::class.java)
        checker.decideAs(security, ada, security.memberships, control, approve, doc).assert()
            .isInstanceOf(Decision.Permit::class.java)

        security.end()
        security.end()

        checker.check(security.securityContext, "order:read", "order/42").assert().isFalse()
        checker.decide(security.securityContext, "order:read", "order/42").assert().isEqualTo(Decision.Deny(null))
        checker.check(security, Action("order", "read"), Resource("order", "42", emptyMap())).assert().isFalse()
        checker.decide(security, control, read, doc).assert().isEqualTo(Decision.Deny(null))
        checker.decideAs(security, ada, security.memberships, control, approve, doc).assert()
            .isEqualTo(Decision.Deny(null))
        // Another request of the same principal is its own: ending one ends no other.
        checker.check(permitted("cosec-control").securityContext, "order:read", "order/42").assert().isTrue()
    }

    @Test
    fun failsClosed() = runBlocking<Unit> {
        val security = permitted()
        // A context the pipeline did not make, and an action without a namespace.
        val foreign = mockk<SecurityContext>()
        checker.check(foreign, "http:GET", "/orders/2").assert().isFalse()
        checker.check(security.securityContext, "GET", "/orders/2").assert().isFalse()
        checker.decide(foreign, "http:GET", "/orders/2").assert().isEqualTo(Decision.Deny(null))
        checker.decide(security.securityContext, "GET", "/orders/2").assert().isEqualTo(Decision.Deny(null))
        // An unreadable snapshot is not a permit.
        views.fail = true
        checker.check(security.securityContext, "http:GET", "/orders/2").assert().isFalse()
        checker.decide(security.securityContext, "http:GET", "/orders/2").assert()
            .isInstanceOf(Decision.Indeterminate::class.java)
    }

    /** PIP-15: a check reads a path as enforcement does: what no request could be permitted for, no check permits. */
    @ParameterizedTest
    @ValueSource(
        strings = ["/orders/../admin", "/orders/%2e%2e/admin", "/orders/..;x/admin", "/orders//1", "/orders/%zz"]
    )
    fun `a path enforcement refuses is never permitted`(path: String) {
        val security = permitted()
        runBlocking {
            checker.decide(security.securityContext, "http:GET", path).assert().isEqualTo(Decision.Deny(null))
            checker.decide(security, Action("http", "GET"), Resource("http", path, emptyMap()))
                .assert().isEqualTo(Decision.Deny(null))
        }
    }

    /** PIP-15: its path parameters go as a request's do. */
    @Test
    fun `a path is decided as enforcement normalizes it`() {
        runBlocking {
            checker.check(permitted().securityContext, "http:GET", "/orders;v=2/1").assert().isTrue()
        }
    }

    /** PIP-15: what no request path can be is not decided, as its globs would cost more than any request's. */
    @Test
    fun `a resource longer than a request path can be is denied`() {
        val segment = "a".repeat(PathNormalizer.MAX_SEGMENT_LENGTH)
        val security = permitted().securityContext
        runBlocking {
            checker.check(security, "order:read", "order/$segment").assert().isTrue()
            checker.decide(security, "order:read", "order/${segment}a").assert().isEqualTo(Decision.Deny(null))
            checker.decide(security, "http:GET", "/orders/${segment}a").assert().isEqualTo(Decision.Deny(null))
        }
    }

    /** PIP-18, PIP-15: a check reads the method as enforcement does: HEAD as GET, a lower-case one not at all. */
    @Test
    fun `a check reads an http method as enforcement does`() {
        val security = permitted()
        runBlocking {
            checker.check(security.securityContext, "http:POST", "/salaries/7").assert().isTrue()
            checker.check(security.securityContext, "http:GET", "/salaries/7").assert().isFalse()
            checker.check(security.securityContext, "http:HEAD", "/salaries/7").assert().isFalse()
            checker.decide(
                security.securityContext,
                "http:delete",
                "/salaries/7"
            ).assert().isEqualTo(Decision.Deny(null))
            checker.decide(security, Action("http", "HEAD"), Resource("http", "/salaries/7", emptyMap()))
                .assert().isInstanceOf(Decision.Deny::class.java)
            // Not an http action: as written.
            checker.check(security.securityContext, "order:read", "order/1").assert().isTrue()
        }
    }

    /**
     * `RC1-11`: `decideAs` intersects both roles AND attached policies between `then` and `now` so a policy attached
     * after approval never grants permission the approver did not hold then, while a newly attached DENY still applies.
     */
    @Test
    fun `decideAs intersects attached policies between then and now`() = runBlocking<Unit> {
        val platformDoc = PolicyDocumentCompiler().compile(
            SnapshotKey.Platform,
            SnapshotDocuments.read(
                (
                    """{"schema":2,"revision":1,"publishedAt":"2026-10-26T00:00:00Z","policies":[""" +
                        """{"id":"read","statements":[{"effect":"allow","action":"http:GET","resource":"http:path:/orders/**"}]}],""" +
                        """"bindings":[{"id":"g:read","subject":"*","app":"*","space":"*","policy":"read"}]}"""
                    ).encodeToByteArray()
            ),
        )
        val tenantDoc = PolicyDocumentCompiler().compile(
            SnapshotKey.Tenant(PipelineFixtures.TENANT.value),
            SnapshotDocuments.read(
                (
                    """{"schema":2,"revision":1,"publishedAt":"2026-10-26T00:00:00Z","policies":[""" +
                        """{"id":"attach-allow","attachable":true,"statements":[{"effect":"allow","action":"cosec:approve","resource":"doc/**"}]},""" +
                        """{"id":"attach-deny","attachable":true,"statements":[{"effect":"deny","action":"cosec:approve","resource":"doc/**"}]}]}"""
                    ).encodeToByteArray()
            ),
        )
        val localViews = object : SnapshotViews {
            override fun peek(key: ViewKey) = SnapshotView(
                platformDoc,
                null,
                key.tenant?.let { tenantDoc },
            )

            override fun load(key: ViewKey) = CompletableFuture.completedFuture(peek(key))
        }
        var current = Memberships(Memberships.Source.PROVIDER, emptyMap(), emptyList())
        val provider = MembershipProvider { _, _ -> MembershipAnswer.Known(current) }
        val localPipeline = PipelineFixtures.pipeline(
            authenticator = authenticator(authenticated(claims())),
            engine = CoSecEngine,
            views = localViews,
        ) {
            memberships(provider)
        }
        val localChecker = AuthorizationChecker(localPipeline)
        val security = localPipeline.evaluate(facts("/orders/1")).security!!
        val control = AppId("cosec-control")
        val approve = Action("cosec", "approve")
        val target = Resource("doc", "tenant/a", emptyMap())
        val approver = AuthenticatedPrincipal(
            PrincipalId("ada"),
            PipelineFixtures.TENANT,
            MembershipSource.Provider.UNCAPPED,
        )
        val allowPolicy = PolicyId("attach-allow")
        val denyPolicy = PolicyId("attach-deny")

        // 1. Approver did NOT hold `attach-allow` when approving, gained it afterwards -> MUST DENY.
        val thenWithoutAllow = Memberships(Memberships.Source.PROVIDER, emptyMap(), emptyList())
        current = Memberships(Memberships.Source.PROVIDER, emptyMap(), listOf(allowPolicy))
        localChecker.decideAs(security, approver, thenWithoutAllow, control, approve, target)
            .assert().isEqualTo(Decision.Deny(null))

        // 2. Approver held `attach-allow` both then and now -> PERMIT.
        val thenWithAllow = Memberships(Memberships.Source.PROVIDER, emptyMap(), listOf(allowPolicy))
        current = Memberships(Memberships.Source.PROVIDER, emptyMap(), listOf(allowPolicy))
        localChecker.decideAs(security, approver, thenWithAllow, control, approve, target)
            .assert().isInstanceOf(Decision.Permit::class.java)

        // 3. Approver held `attach-allow` then, lost it now -> DENY.
        current = Memberships(Memberships.Source.PROVIDER, emptyMap(), emptyList())
        localChecker.decideAs(security, approver, thenWithAllow, control, approve, target)
            .assert().isEqualTo(Decision.Deny(null))

        // 4. Approver still holds `attach-allow`, and also gained `attach-deny` -> DENY (second check on `now`).
        current = Memberships(Memberships.Source.PROVIDER, emptyMap(), listOf(allowPolicy, denyPolicy))
        localChecker.decideAs(security, approver, thenWithAllow, control, approve, target)
            .assert().isInstanceOf(Decision.Deny::class.java)
    }
}
