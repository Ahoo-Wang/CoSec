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

package me.ahoo.cosec.control.grant

import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.control.grant.GrantFixtures.ACME
import me.ahoo.cosec.control.grant.GrantFixtures.allow
import me.ahoo.cosec.control.grant.GrantFixtures.and
import me.ahoo.cosec.control.grant.GrantFixtures.bind
import me.ahoo.cosec.control.grant.GrantFixtures.grantor
import me.ahoo.cosec.control.grant.GrantFixtures.policy
import me.ahoo.cosec.control.grant.GrantFixtures.role
import me.ahoo.cosec.control.grant.GrantFixtures.snapshot
import me.ahoo.cosec.model.condition.Condition
import me.ahoo.cosec.model.condition.ConditionChecker
import me.ahoo.cosec.model.condition.Literal
import me.ahoo.cosec.model.condition.Operand
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

/**
 * CTL-50: a condition the analysis cannot check (an attribute outside its catalog, a region time zone) is compared as it
 * is written, and no text of one condition makes it another. A document's author writes the literals and most attribute
 * names, so a comparison that joins them into one text calls `["CN", "US"]` and the one value `CN), str(US` the same.
 */
class SpelledConditionTest {
    private val equality = GrantEquality(ConditionChecker())
    private val hours = Condition.Time(zone = "Asia/Shanghai", from = "09:00", to = "18:00")

    private fun str(value: String) = Literal.Str(value)

    private fun oneOf(vararg values: String) = Condition.In(COUNTRY, values.map(::str))

    /** One condition of each operator, and of each kind of operand, none of which the analysis checks: built anew. */
    private fun unchecked(): List<Condition> = listOf(
        Condition.Eq(COUNTRY, str("CN")),
        Condition.Eq(COUNTRY, str("CN"), ignoreCase = true),
        Condition.Eq(COUNTRY, str("true")),
        Condition.Eq(COUNTRY, Literal.Bool(true)),
        Condition.Eq(COUNTRY, str("subject.id")),
        Condition.Eq(COUNTRY, Operand.Attr("subject.id")),
        oneOf("CN", "US"),
        oneOf("US", "CN"),
        Condition.Contains(str("CN"), COUNTRY),
        Condition.Prefix(COUNTRY, str("CN")),
        Condition.Prefix(COUNTRY, str("CN"), ignoreCase = true),
        Condition.Cidr(COUNTRY, listOf(str("10.0.0.0/8"))),
        Condition.Cidr(COUNTRY, listOf(str("10.0.0.0/8"), str("192.168.0.0/16"))),
        Condition.Exists(COUNTRY),
        Condition.Not(Condition.Exists(COUNTRY)),
        Condition.And(listOf(Condition.Exists(COUNTRY), hours)),
        Condition.Or(listOf(Condition.Exists(COUNTRY), hours)),
        hours,
        Condition.Time(zone = "Asia/Shanghai", from = "09:00", to = "18:00", daysOfWeek = listOf("MON", "TUE")),
        Condition.Time(zone = "Asia/Shanghai", from = "09:00", to = "18:00", daysOfWeek = listOf("MON, TUE")),
        Condition.Time(notBefore = "null", zone = "Asia/Shanghai", from = "09:00", to = "18:00"),
    )

    @Test
    fun `a condition that does not check is the same as itself written again, and as no other`() {
        val written = unchecked()
        val again = unchecked()
        for ((i, one) in written.withIndex()) {
            equality.check(one).assert().describedAs("condition $i is one the analysis does not check").isNull()
            for ((j, other) in again.withIndex()) {
                equality.sameCondition(one, other).assert().describedAs("conditions $i and $j").isEqualTo(i == j)
            }
        }
    }

    /** One text beside several, for every way a list or a call is commonly joined. */
    @Test
    fun `values are not one value that spells them, whatever joins them`() {
        for (joint in listOf(", ", ",", "), str(", "),str(", "), Str(value=", "\", \"", "\",\"", "], [str, ", "|", " ", "")) {
            equality.sameCondition(oneOf("CN", "US"), oneOf("CN${joint}US")).assert()
                .describedAs("values joined by [$joint]").isFalse()
            equality.sameCondition(
                Condition.And(listOf(Condition.Exists("$NAMED.a"), Condition.Exists("$NAMED.b"), hours)),
                Condition.And(listOf(Condition.Exists("$NAMED.a${joint}exists($NAMED.b"), hours)),
            ).assert().describedAs("attribute names joined by [$joint]").isFalse()
        }
        equality.sameCondition(
            Condition.And(listOf(Condition.Exists("$NAMED.a"), Condition.Exists("$NAMED.b"), hours)),
            Condition.And(listOf(Condition.Exists("$NAMED.a),exists($NAMED.b"), hours)),
        ).assert().describedAs("one attribute name that spells two conditions").isFalse()
    }

    @Test
    fun `a condition that checks is never the same as one that does not`() {
        fun tenant(value: String) = Condition.Eq("subject.tenant", str(value))
        // One literal that spells the other's three comparisons, in the text 8.1.0 joined them into.
        val checks = Condition.Or(listOf(tenant("acme),false),exists($COUNTRY),eq(subject.tenant,str(zzz")))
        val spelled = Condition.Or(listOf(tenant("acme"), Condition.Exists(COUNTRY), tenant("zzz")))
        equality.check(checks).assert().isNotNull()
        equality.check(spelled).assert().isNull()
        equality.sameCondition(checks, spelled).assert().isFalse()
        equality.sameCondition(spelled, checks).assert().isFalse()
    }

    /** What the analysis answers for an ALLOW of a role whose condition goes from [before] to [after]. */
    private fun needsApproval(before: Condition, after: Condition): Boolean {
        fun document(condition: Condition) = GrantDocument(
            listOf(policy("refunds", allow("payment:refund", "payment/**", condition))),
            listOf(bind("clerks", role("clerk"), "refunds")),
        )
        // Writes and grants in the tenant, and holds nothing on payments.
        return GrantAnalyzer().analyze(
            grantor(roles = mapOf("" to listOf("tenant-admin"))),
            snapshot(tenant = document(before)),
            GrantChange(ACME, document(after)),
        ).needsApproval
    }

    @Test
    fun `an exclusion replaced by one value that spells it waits for an approval, as any other lift does`() {
        fun notIn(vararg values: String) = Condition.Not(oneOf(*values))
        needsApproval(notIn("CN", "US"), notIn("ZZ")).assert().isTrue()
        needsApproval(notIn("CN", "US"), notIn("CN), str(US")).assert().isTrue()
        needsApproval(and(hours, notIn("CN", "US")), and(hours, notIn("CN), str(US"))).assert().isTrue()
        // The control: written again as it was, it is unchanged.
        needsApproval(and(hours, notIn("CN", "US")), and(hours, notIn("CN", "US"))).assert().isFalse()
    }

    private companion object {
        const val COUNTRY = "ext.ip2region.country"
        const val NAMED = "request.attributes"
    }
}
