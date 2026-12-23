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
import me.ahoo.cosec.model.Binding
import me.ahoo.cosec.model.condition.CheckResult
import me.ahoo.cosec.model.condition.CheckedCondition
import me.ahoo.cosec.model.condition.Condition
import me.ahoo.cosec.model.condition.ConditionChecker
import me.ahoo.cosec.model.condition.Literal
import me.ahoo.cosec.model.condition.Operand

/**
 * When two parts of a change are the same: bindings, statements, policies and conditions (§7.4.4). Narrowing and the
 * fragmenter both read it, with the one checker the analysis runs, so what one calls unchanged the other does.
 */
internal class GrantEquality(private val checker: ConditionChecker) {
    /** The checked form of [condition], or `null` when it does not check. */
    fun check(condition: Condition): CheckedCondition? =
        (checker.check(condition) as? CheckResult.Valid)?.condition

    fun samePolicy(a: GrantPolicy, b: GrantPolicy): Boolean =
        a.attachable == b.attachable && sameCondition(a.condition, b.condition) &&
            a.statements.size == b.statements.size &&
            a.statements.indices.all { sameStatement(a.statements[it], b.statements[it]) }

    fun sameStatement(a: GrantStatement, b: GrantStatement): Boolean =
        a.effect == b.effect && a.name == b.name && a.actions == b.actions && a.resources == b.resources &&
            a.onMissing == b.onMissing && sameCondition(a.condition, b.condition)

    /**
     * Conditions that check compare by their canonical form. One the analysis cannot check (a region time zone, an
     * attribute outside its catalog, a size over its limits) compares only by how it is written, part by part
     * ([written]), and is never the same as one that checks: what is taken as unchanged here is granted with no verdict.
     */
    fun sameCondition(a: Condition?, b: Condition?): Boolean {
        if (a == null || b == null) {
            return a == null && b == null
        }
        val x = check(a)
        val y = check(b)
        return if (x == null && y == null) written(a) == written(b) else x == y
    }

    internal companion object {
        fun same(a: Binding, b: Binding): Boolean =
            a.id == b.id && a.subject == b.subject && a.policy == b.policy && a.scope.app == b.scope.app &&
                a.scope.space == b.scope.space && a.expiresAt == b.expiresAt && a.breakGlass == b.breakGlass

        /**
         * [condition] as written, as nested lists that are equal only when the conditions are: each node is its operator
         * and its parts, never a text joined from them. A document's author chooses the literals and most attribute
         * names, so any joined text can be spelled by a single literal of another condition (`CTL-50`).
         */
        private fun written(condition: Condition): List<Any?> = when (condition) {
            is Condition.And -> listOf("and", condition.conditions.map(::written))
            is Condition.Or -> listOf("or", condition.conditions.map(::written))
            is Condition.Not -> listOf("not", written(condition.condition))
            is Condition.Eq -> listOf("eq", condition.attribute, operand(condition.value), condition.ignoreCase)
            is Condition.In -> listOf("in", condition.attribute, condition.values.map(::operand))
            is Condition.Contains -> listOf("contains", operand(condition.value), condition.attribute)
            is Condition.Prefix -> listOf("prefix", condition.attribute, operand(condition.value), condition.ignoreCase)
            is Condition.Cidr -> listOf("cidr", condition.attribute, condition.blocks.map(::operand))
            is Condition.Exists -> listOf("exists", condition.attribute)
            is Condition.Time -> with(condition) { listOf("time", notBefore, notAfter, zone, daysOfWeek, from, to) }
        }

        private fun operand(operand: Operand): List<Any> = when (operand) {
            is Operand.Attr -> listOf("attr", operand.path)
            is Literal.Str -> listOf("str", operand.value)
            is Literal.Bool -> listOf("bool", operand.value)
        }
    }
}
