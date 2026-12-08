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

@file:OptIn(ExperimentalCoSecApi::class)

package me.ahoo.cosec.testkit

import kotlinx.coroutines.runBlocking
import me.ahoo.cosec.annotations.ExperimentalCoSecApi
import me.ahoo.cosec.document.route.RouteMapCodec
import me.ahoo.cosec.model.Memberships
import me.ahoo.cosec.model.PrincipalId
import me.ahoo.cosec.model.RoleId
import me.ahoo.cosec.model.SpaceId
import me.ahoo.cosec.model.TenantId
import me.ahoo.cosec.runtime.AuthorizationChecker
import me.ahoo.cosec.runtime.event.DecisionEvent
import me.ahoo.cosec.runtime.event.DecisionListener
import me.ahoo.cosec.runtime.event.Delivery
import me.ahoo.cosec.runtime.http.ProblemType
import me.ahoo.cosec.spi.authn.AuthenticatedPrincipal
import me.ahoo.cosec.spi.authn.Authenticator
import me.ahoo.cosec.spi.authn.AuthnResult
import me.ahoo.cosec.spi.identity.Identity
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createDirectory
import kotlin.io.path.writeText

class PipelineFixtureTest {
    private val anyone = """{"policies":[{"id":"public","statements":[{"effect":"allow","action":"http:GET","resource":"http:path:/public/**"}]}],""" +
        """"bindings":[{"id":"public","subject":"*","app":"*","space":"*","policy":"public"}]}"""

    private val tenant = """{"policies":[{"id":"reads","statements":[{"effect":"allow","action":"http:GET","resource":"http:path:/orders/**"}]}],""" +
        """"bindings":[{"id":"reads","subject":{"role":"reader"},"app":"*","space":"*","policy":"reads"}]}"""

    private fun fixture() = PipelineFixture.of(platform = anyone, tenants = mapOf("acme" to tenant))

    private val reader = PipelineFixture.Principal("alice", tenant = "acme", roles = setOf("reader"))

    @Test
    fun `an anonymous request is decided by the platform document`() = runBlocking<Unit> {
        fixture().use {
            it.evaluate(it.request("GET", "/public/x")).proceed.assert().isTrue()
            val denied = it.evaluate(it.request("GET", "/orders/1"))
            denied.proceed.assert().isFalse()
            denied.status.assert().isEqualTo(401)
        }
    }

    @Test
    fun `a principal's roles are decided by its tenant's document`() = runBlocking<Unit> {
        fixture().use {
            it.evaluate(it.request("GET", "/orders/1", reader)).status.assert().isEqualTo(200)
            val stranger = PipelineFixture.Principal("bob", tenant = "acme")
            it.evaluate(it.request("GET", "/orders/1", stranger)).status.assert().isEqualTo(403)
        }
    }

    @Test
    fun `request rejects credential headers case-insensitively when principal is supplied`() {
        fixture().use {
            for (name in listOf("Authorization", "authorization", "AUTHORIZATION", "x-api-key", "cosec-identity")) {
                assertThrownBy<IllegalArgumentException> {
                    it.request("GET", "/orders/1", reader, headers = mapOf(name to "Bearer custom"))
                }.hasMessageContaining(name)
            }
            // Anonymous requests (principal == null) may carry raw credential headers for negative tests.
            it.request("GET", "/orders/1", headers = mapOf("authorization" to "Bearer custom"))
                .headers.values("Authorization").assert().containsExactly("Bearer custom")
        }
    }

    /** The Wow drill: a suite with its own token convention adopts the fixture with its own authenticator. */
    @Test
    fun `the application's own authenticator decides who a request is`() = runBlocking<Unit> {
        val own = Authenticator { credentials ->
            val id = credentials.token?.removePrefix("Bearer wow:") ?: return@Authenticator AuthnResult.Anonymous
            val memberships = Memberships(
                Memberships.Source.CLAIMS,
                mapOf(SpaceId.DEFAULT to setOf(RoleId("reader"))),
                emptyList(),
            )
            AuthnResult.Authenticated(
                AuthenticatedPrincipal(PrincipalId(id), TenantId("acme"), memberships),
                Identity.Method("wow")
            )
        }
        PipelineFixture.of(platform = anyone, tenants = mapOf("acme" to tenant), authenticator = own).use {
            val alice = it.request("GET", "/orders/1", headers = mapOf("Authorization" to "Bearer wow:alice"))
            it.evaluate(alice).status.assert().isEqualTo(200)
            it.evaluate(it.request("GET", "/orders/1")).status.assert().isEqualTo(401)
            assertThrownBy<IllegalStateException> { it.authorization(reader) }.hasMessageContaining("own")
            assertThrownBy<IllegalStateException> { it.request("GET", "/orders/1", reader) }
        }
    }

    @Test
    fun `a permitted request has the security context a handler reads`() = runBlocking<Unit> {
        fixture().use {
            val context = it.securityContext(it.request("GET", "/orders/1", reader))
            context.principal.id.assert().isEqualTo("alice")
            context.tenantId.assert().isEqualTo("acme")
            // The context answers further checks through the same pipeline.
            val checker = AuthorizationChecker(it.pipeline)
            checker.check(context, "http:GET", "/orders/2").assert().isTrue()
            checker.check(context, "http:DELETE", "/orders/2").assert().isFalse()
        }
    }

    @Test
    fun `a refused request has no security context`() = runBlocking<Unit> {
        fixture().use {
            assertThrownBy<AssertionError> {
                runBlocking { it.securityContext(it.request("GET", "/orders/1")) }
            }.message().contains("401")
        }
    }

    @Test
    fun `a credential the fixture did not write is anonymous`() = runBlocking<Unit> {
        fixture().use {
            val forged = it.request("GET", "/orders/1", headers = mapOf("Authorization" to "Bearer fixture-1"))
            it.evaluate(forged).status.assert().isEqualTo(401)
        }
    }

    @Test
    fun `documents are read from a directory as the policy test kit reads them`(
        @TempDir directory: Path
    ) = runBlocking<Unit> {
        directory.resolve("platform.json").writeText(anyone)
        directory.resolve("tenants").createDirectory().resolve("acme.json").writeText(tenant)
        PipelineFixture.load(directory).use {
            it.evaluate(it.request("GET", "/orders/1", reader)).proceed.assert().isTrue()
            it.evaluate(it.request("GET", "/orders/1")).status.assert().isEqualTo(401)
        }
    }

    @Test
    fun `a document that does not compile fails when the fixture is built`() {
        assertThrownBy<DocumentException> {
            PipelineFixture.of(
                tenants = mapOf("acme" to """{"policies":[{"id":"bad","statements":[{"effect":"maybe"}]}]}""")
            )
        }
    }

    /**
     * The principal's attributes in a request's SecurityContext are what a further check decides on: an application
     * cannot widen that check by changing them. The map an authenticator hands over is often mutable (a JWT's
     * `attributes` claim is a HashMap).
     */
    @Test
    fun aFurtherCheckCannotBeWidenedThroughThePrincipalsAttributes() = runBlocking<Unit> {
        val finance = """{"policies":[{"id":"finance","statements":[{"effect":"allow","action":"http:GET",
            "resource":"http:path:/finance/x","condition":{"eq":["subject.attributes.department","finance"]}},
            {"effect":"allow","action":"http:GET","resource":"http:path:/public"}]}],
            "bindings":[{"id":"finance","subject":"*","app":"*","space":"*","policy":"finance"}]}"""
        PipelineFixture.of(platform = finance).use { fixture ->
            val alice = PipelineFixture.Principal(
                "alice",
                tenant = "acme",
                attributes = HashMap(mapOf("department" to "ops"))
            )
            val context = fixture.securityContext(fixture.request("GET", "/public", alice))
            val checker = AuthorizationChecker(fixture.pipeline)
            checker.check(context, "http:GET", "/finance/x").assert().isFalse()
            @Suppress("UNCHECKED_CAST")
            val attributes = context.principal.attributes as MutableMap<String, Any>
            assertThrownBy<UnsupportedOperationException> { attributes["department"] = "finance" }
            checker.check(context, "http:GET", "/finance/x").assert().isFalse()
        }
    }

    private val routed = """{"policies":[{"id":"reads","statements":[{"effect":"allow","action":"order:read","resource":"order/*"}]}],""" +
        """"bindings":[{"id":"reads","subject":{"role":"reader"},"app":"*","space":"*","policy":"reads"}]}"""

    private val routes = RouteMapCodec.load(
        listOf(
            "routes.json" to
                """{"service":"order","routes":[{"method":"GET","path":"/orders/{id}","action":"order:read","resource":"order/{id}"}]}"""
                    .toByteArray(),
        ),
    )

    @Test
    fun `with a route map a request has the route's action and resource`() = runBlocking<Unit> {
        PipelineFixture.of(platform = anyone, tenants = mapOf("acme" to routed), routes = routes).use {
            it.evaluate(it.request("GET", "/orders/7", reader)).status.assert().isEqualTo(200)
            // Without the route map, the same request is `http:GET` on its path, which nothing permits.
            PipelineFixture.of(platform = anyone, tenants = mapOf("acme" to routed)).use { plain ->
                plain.evaluate(plain.request("GET", "/orders/7", reader)).status.assert().isEqualTo(403)
            }
        }
    }

    /** Drill 2, finding 25: documents that cannot be read refuse every request with 503, and never permit one. */
    @Test
    fun `documents that cannot be read answer 503 and permit nothing`() = runBlocking<Unit> {
        val required = Recording(Delivery.REQUIRED)
        PipelineFixture.unreadable(routes = routes, listeners = listOf(required)).use {
            val requests = listOf(
                it.request("GET", "/public/x"),
                it.request("GET", "/orders/7", reader),
                it.request("GET", "/orders/7", PipelineFixture.Principal("root", roles = setOf("admin"))),
            )
            for (request in requests) {
                val outcome = it.evaluate(request)
                outcome.status.assert().isEqualTo(503)
                outcome.proceed.assert().isFalse()
                outcome.security.assert().isNull()
                outcome.problem!!.type.assert().isEqualTo(ProblemType.UNAVAILABLE)
            }
            val refused = it.request("GET", "/orders/7", reader)
            assertThrownBy<AssertionError> { runBlocking { it.securityContext(refused) } }
            required.events.assert().isNotEmpty()
        }
        // Without a route map or listeners, a request is `http:<METHOD>` on its path, refused all the same.
        PipelineFixture.unreadable().use {
            it.evaluate(it.request("GET", "/orders/7", reader)).status.assert().isEqualTo(503)
        }
    }

    private class Recording(override val delivery: Delivery) : DecisionListener {
        val events = CopyOnWriteArrayList<DecisionEvent>()
        override val name: String = "recording-$delivery"

        override suspend fun onDecision(event: DecisionEvent) {
            events += event
        }
    }

    @Test
    fun `listeners receive the events the pipeline makes`() {
        val required = Recording(Delivery.REQUIRED)
        val bestEffort = Recording(Delivery.BEST_EFFORT)
        val fixture = PipelineFixture.of(
            platform = anyone,
            tenants = mapOf("acme" to tenant),
            listeners = listOf(required, bestEffort),
        )
        fixture.use {
            runBlocking { it.evaluate(it.request("GET", "/orders/1", reader)) }
            // A REQUIRED listener has the event before the response.
            required.events.single().outcome.status.assert().isEqualTo(200)
            required.events.single().subject.id.assert().isEqualTo("alice")
        }
        // A BEST_EFFORT one by the time the fixture is closed.
        bestEffort.events.single().outcome.status.assert().isEqualTo(200)
    }
}
