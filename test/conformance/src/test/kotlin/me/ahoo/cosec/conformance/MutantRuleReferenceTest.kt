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

package me.ahoo.cosec.conformance

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.Path

class MutantRuleReferenceTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `every mutant references only active registered rules`() {
        val rules = Corpus.ofModule().rules().associateBy { it.id }
        val problems = Mutant.all(Path("mutants")).flatMap { validateMutantRules(it, rules) }
        problems.assert().describedAs("mutants whose # Rule header names an unknown or superseded rule").isEmpty()
    }

    @Test
    fun `unknown and superseded rules in a mutant header are rejected`() {
        val rules = mapOf(
            "SCP-7" to RuleEntry("SCP-7", "s", "st", "engine", emptyList(), emptyList(), null, "SCP-10"),
            "SCP-10" to RuleEntry("SCP-10", "s", "st", "engine", emptyList(), emptyList(), null, null),
        )
        val mutant = Mutant(
            name = "bad",
            rules = listOf("SCP-7", "NOPE-1", "SCP-10"),
            description = "breaks something",
            tests = listOf(":runtime:test"),
            patch = temp.resolve("bad.patch"),
        )
        validateMutantRules(mutant, rules).assert().containsExactly(
            "bad names superseded rule SCP-7 (superseded by SCP-10)",
            "bad names unknown rule NOPE-1",
        )
    }
}

private fun validateMutantRules(mutant: Mutant, rules: Map<String, RuleEntry>): List<String> =
    mutant.rules.mapNotNull { id ->
        val rule = rules[id]
        when {
            rule == null -> "${mutant.name} names unknown rule $id"
            rule.superseded != null -> "${mutant.name} names superseded rule $id (superseded by ${rule.superseded})"
            else -> null
        }
    }
