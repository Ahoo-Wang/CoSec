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

import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.model.PrincipalId
import me.ahoo.cosec.model.TenantId
import me.ahoo.cosec.spi.identity.Identity
import me.ahoo.cosec.spi.token.TokenSession
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import org.junit.jupiter.api.Test
import java.time.Instant

class AuthenticatedPrincipalTest {

    /** The attributes every further check of the request decides on cannot be changed through the principal. */
    @Test
    fun attributesAreReadOnly() {
        val handedOver = HashMap<String, Any>(mapOf("department" to "ops"))
        val principal = AuthenticatedPrincipal(
            PrincipalId("alice"),
            TenantId("acme"),
            MembershipSource.Provider.UNCAPPED,
            attributes = handedOver,
        )

        @Suppress("UNCHECKED_CAST")
        val cast = principal.attributes as MutableMap<String, Any>
        assertThrownBy<UnsupportedOperationException> { cast["department"] = "finance" }
        assertThrownBy<UnsupportedOperationException> { cast.remove("department") }
        assertThrownBy<UnsupportedOperationException> { cast.entries.first().setValue("finance") }
        principal.attributes.assert().isEqualTo(mapOf("department" to "ops"))
    }

    private fun principal(
        method: Identity.Method?,
        apiKeyCredential: Boolean = false,
        kind: Identity.Credential.Kind? = null,
    ) = AuthenticatedPrincipal(
        PrincipalId("svc-iam"),
        TenantId.PLATFORM,
        MembershipSource.Provider.UNCAPPED,
        emptyMap(),
        method?.let { Identity.Credential(it, kind ?: kindOf(it), "c1", null) },
        breakGlass = method == Identity.Method.JWT && (kind ?: kindOf(method)) == Identity.Credential.Kind.PERSON,
        issuedAt = null,
        apiKeyCredential = apiKeyCredential,
        app = null,
        session = null,
    )

    /**
     * IDN-34, IDN-44: a workload is a principal whose credential declares itself a workload's (an API key's and a
     * service's own are by construction), one CoSec's API key authenticator proved, or one with no credential; the
     * method decides nothing. `apiKey` keeps its meaning.
     */
    @Test
    fun `a workload is what its credential declares, an API key by provenance, or a principal with no credential - IDN-44`() {
        principal(Identity.Method.SERVICE).let {
            it.workload.assert().isTrue()
            it.apiKey.assert().isFalse()
        }
        principal(Identity.Method.API_KEY).workload.assert().isTrue()
        principal(Identity.Method("service-key"), apiKeyCredential = true).workload.assert().isTrue()
        principal(Identity.Method.JWT).workload.assert().isFalse()
        principal(Identity.Method("ldap")).workload.assert().isFalse()
        // The method decides nothing: a credential of any name is what it declares.
        principal(Identity.Method("ldap"), kind = Identity.Credential.Kind.WORKLOAD).workload.assert().isTrue()
        // No credential is no person's: the restrictive reading.
        principal(null).workload.assert().isTrue()
        Identity.Method.SERVICE.value.assert().isEqualTo("service")
    }

    @Test
    fun `a credential named api-key or service cannot be declared a person's - IDN-44`() {
        listOf(Identity.Method.API_KEY, Identity.Method.SERVICE).forEach { method ->
            assertThrownBy<IllegalArgumentException> {
                Identity.Credential(method, Identity.Credential.Kind.PERSON, "c1", null)
            }.hasMessageContaining("is a workload's")
        }
    }

    /** BRK-8 (RC1-26): another authenticator never names CoSec's token's method, a person's or a workload's. */
    @Test
    fun `the public constructors refuse the method jwt, whatever the kind - BRK-8`() {
        Identity.Credential.Kind.entries.forEach { kind ->
            val jwt = Identity.Credential(Identity.Method.JWT, kind, "c1", null)
            assertThrownBy<IllegalArgumentException> {
                AuthenticatedPrincipal(
                    PrincipalId("bob"),
                    TenantId("acme"),
                    MembershipSource.Provider.UNCAPPED,
                    credential = jwt
                )
            }.hasMessageContaining("is CoSec's own token's")
            assertThrownBy<IllegalArgumentException> {
                AuthenticatedPrincipal(PrincipalId("bob"), TenantId("acme"), memberships = null, credential = jwt)
            }.hasMessageContaining("is CoSec's own token's")
        }
        // Another method of either kind is accepted.
        AuthenticatedPrincipal(
            PrincipalId("bob"),
            TenantId("acme"),
            MembershipSource.Provider.UNCAPPED,
            credential = Identity.Credential(Identity.Method("ldap"), Identity.Credential.Kind.WORKLOAD, "c1", null),
        ).workload.assert().isTrue()
    }

    /** IDN-34: a service's credential has neither break-glass nor a session, which are CoSec's own token's alone. */
    @Test
    fun `a service's credential has no break-glass and no session - IDN-34`() {
        val service = Identity.Credential(
            Identity.Method.SERVICE,
            Identity.Credential.Kind.WORKLOAD,
            "service:svc-iam",
            null
        )
        assertThrownBy<IllegalArgumentException> {
            AuthenticatedPrincipal(
                PrincipalId("svc-iam"),
                TenantId.PLATFORM,
                MembershipSource.Provider.UNCAPPED,
                emptyMap(),
                service,
                breakGlass = true,
                issuedAt = null,
                apiKeyCredential = false,
                app = null,
                session = null,
            )
        }
        assertThrownBy<IllegalArgumentException> {
            service.copy(session = TokenSession("s1", Instant.EPOCH, 1))
        }
    }

    /** `IDN-12` & `SCP-13`: public constructors reject empty/reserved principal ids and invalid tenant ids. */
    @Test
    fun publicConstructorsEnforcePrincipalAndTenantInvariants() {
        for (id in listOf("", " ", "(0)", "(platform)", "(custom)")) {
            assertThrownBy<IllegalArgumentException> {
                AuthenticatedPrincipal(PrincipalId(id), TenantId("acme"), MembershipSource.Provider.UNCAPPED)
            }
            assertThrownBy<IllegalArgumentException> {
                AuthenticatedPrincipal(PrincipalId(id), TenantId("acme"), null)
            }
        }
        for (tenant in listOf("", " ", "*", "acme/other", "acme:other", "acme\nother", "x".repeat(129))) {
            assertThrownBy<IllegalArgumentException> {
                AuthenticatedPrincipal(PrincipalId("alice"), TenantId(tenant), MembershipSource.Provider.UNCAPPED)
            }
            assertThrownBy<IllegalArgumentException> {
                AuthenticatedPrincipal(PrincipalId("alice"), TenantId(tenant), null)
            }
        }
        // CoSec's reserved tenant ids remain valid document owners.
        AuthenticatedPrincipal(PrincipalId("alice"), TenantId.DEFAULT, null).tenant.assert().isEqualTo(TenantId.DEFAULT)
        AuthenticatedPrincipal(PrincipalId("alice"), TenantId.PLATFORM, MembershipSource.Provider.UNCAPPED).tenant
            .assert().isEqualTo(TenantId.PLATFORM)
    }

    /** The kind a credential named [method] is declared with: a workload's for the names that are one by construction. */
    private fun kindOf(method: Identity.Method) =
        if (method == Identity.Method.API_KEY || method == Identity.Method.SERVICE) {
            Identity.Credential.Kind.WORKLOAD
        } else {
            Identity.Credential.Kind.PERSON
        }
}
