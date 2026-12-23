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

package me.ahoo.cosec.control.change

import kotlinx.coroutines.runBlocking
import me.ahoo.cosec.annotations.ExperimentalCoSecApi
import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.control.authz.ControlActions
import me.ahoo.cosec.control.authz.ControlDecision
import me.ahoo.cosec.control.authz.ControlResources
import me.ahoo.cosec.control.authz.EngineAuthority
import me.ahoo.cosec.control.authz.Operator
import me.ahoo.cosec.control.lifecycle.ChangeOptions
import me.ahoo.cosec.control.lifecycle.Changes
import me.ahoo.cosec.control.lifecycle.LockoutCheck
import me.ahoo.cosec.model.Binding
import me.ahoo.cosec.model.BindingId
import me.ahoo.cosec.model.BindingScope
import me.ahoo.cosec.model.Match
import me.ahoo.cosec.model.PolicyId
import me.ahoo.cosec.model.PrincipalId
import me.ahoo.cosec.model.SubjectRef
import me.ahoo.cosec.model.TenantId
import me.ahoo.cosec.model.condition.Condition
import me.ahoo.cosec.model.condition.Literal
import me.ahoo.cosec.spi.snapshot.SnapshotKey
import me.ahoo.cosec.spi.token.RevocationReader
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * GRT-2, CTL-50: a condition cannot be passed off as another one by spelling it. Mallory holds the built-in
 * `cosec:tenant-admin` alone. She publishes an ALLOW of everything that never applies, which grants nothing, whose one
 * literal spells the rest of the condition she wants, and then replaces the literal by what it spells. The region time
 * zone keeps the analysis from checking the second condition, so the two are compared as they are written.
 */
class SpelledConditionEscalationTest {
    private val harness = ChangeHarness()
    private val engine = EngineAuthority(harness.revisions)
    private val ids = AtomicInteger()
    private val tenant = TenantId("acme")
    private val changes = Changes(
        harness.memory,
        harness.revisions,
        { ChangeId("spelled-${ids.incrementAndGet()}") },
        engine.authorizer,
        harness.clock,
        ChangeOptions(shadow = IMMEDIATE_WINDOW),
        revocations = RevocationReader.NONE,
        lockout = LockoutCheck.UNCHECKED,
    )

    private fun eqTenant(value: String) = Condition.Eq("subject.tenant", Literal.Str(value))

    private val window = Condition.Time(zone = "Asia/Shanghai", from = "09:00", to = "18:00")

    /** True for every principal of acme, and at any time: `or(subject.tenant == acme, ...)`. */
    private val wide = Condition.Or(listOf(eqTenant("acme"), window, eqTenant("zzz")))

    /** One atom that no tenant satisfies, whose literal spells the text between `wide`'s first and last literal. */
    private val never = Condition.Or(
        listOf(eqTenant("acme),false),time(null,null,Asia/Shanghai,null,09:00,18:00),eq(subject.tenant,str(zzz")),
    )

    private fun binding(id: String, policy: String) = Binding(
        BindingId(id),
        SubjectRef.Principal(tenant, PrincipalId("mallory")),
        BindingScope(Match.Any, Match.Any),
        PolicyId(policy),
    )

    private suspend fun seed(key: SnapshotKey, vararg operations: Operation) {
        val change = harness.changes.propose(PLATO, key, 0, operations.toList(), "seed")
        change.errors.assert().describedAs("${change.findings}").isEmpty()
        harness.changes.skipShadow(PLATO, change.id, "seed")
        harness.changes.publish(PLATO, change.id).state.assert().isEqualTo(ChangeState.PUBLISHED)
    }

    private suspend fun publishAlone(operator: Operator, vararg operations: Operation): ChangeRequest {
        val head = harness.revisions.head(ACME)?.revision ?: 0
        val change = changes.propose(operator, ACME, head, operations.toList(), "alone")
        change.errors.assert().describedAs("${change.findings}").isEmpty()
        if (change.escalations.any { !it.informational }) return change
        changes.skipShadow(operator, change.id, "alone")
        return changes.publish(operator, change.id)
    }

    @Test
    fun `a tenant administrator cannot publish alone an ALLOW of everything by rewriting a condition`() = runBlocking<Unit> {
        seed(SnapshotKey.Platform, Operation.PutBinding(binding("tenant-admin", "cosec:tenant-admin")))
        val mallory = engine.operator(tenant, "mallory")
        val acme = ControlResources.document(ACME)
        // What a tenant administrator never holds by itself: only the platform grants cosec:approve (APR-1).
        engine.authorizer.decide(mallory, ControlActions.APPROVE, acme).assert().isEqualTo(ControlDecision.DENY)

        // Written directly, the grant is not hers to give: it waits for a second person.
        val direct = changes.propose(
            mallory,
            ACME,
            0,
            listOf(
                Operation.PutPolicy(allow("p", action = "*", condition = wide)),
                Operation.PutBinding(binding("b", "p")),
            ),
            "direct",
        )
        direct.escalations.map { it.reason.name }.assert().contains("NOT_COVERED")
        changes.abandon(mallory, direct.id)

        // In two steps.
        publishAlone(
            mallory,
            Operation.PutPolicy(allow("p", action = "*", condition = never)),
            Operation.PutBinding(binding("b", "p")),
        ).state.assert().isEqualTo(ChangeState.PUBLISHED)
        engine.authorizer.decide(mallory, ControlActions.APPROVE, acme).assert().isEqualTo(ControlDecision.DENY)
        val second = publishAlone(mallory, Operation.PutPolicy(allow("p", action = "*", condition = wide)))

        engine.authorizer.decide(mallory, ControlActions.APPROVE, acme)
            .assert().describedAs("after ${second.state} with ${second.escalations}").isEqualTo(ControlDecision.DENY)
        second.escalations.map { it.reason.name }.assert().contains("NOT_COVERED")
    }
}
