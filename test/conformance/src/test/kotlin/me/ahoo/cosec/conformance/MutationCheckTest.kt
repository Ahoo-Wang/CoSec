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
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.Path
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.readText

class MutationCheckTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `every mutant names its rules, what it breaks and the tests that must catch it`() {
        val mutants = Mutant.all(Path("mutants"))
        mutants.assert().isNotEmpty()
        for (mutant in mutants) {
            mutant.rules.assert().describedAs(mutant.name).isNotEmpty()
            mutant.description.assert().describedAs(mutant.name).isNotBlank()
            mutant.tests.assert().describedAs(mutant.name).isNotEmpty()
            mutant.compileTasks.assert().describedAs(mutant.name).isNotEmpty()
            Files.readString(mutant.patch).assert().contains("diff --git")
        }
    }

    @Test
    fun `every mutant references only active registered rules and existing test classes`() {
        val rules = Corpus.ofModule().rules().associateBy { it.id }
        val projects = SourceTestIndex.parse(
            checkNotNull(System.getProperty(SourceTestIndex.PROJECTS)) { "The build sets ${SourceTestIndex.PROJECTS}." }
        )
        val classesByProject = HashMap<String, Set<String>>()
        val problems = ArrayList<String>()
        for (mutant in Mutant.all(Path("mutants"))) {
            problems += validateMutantRules(mutant, rules)
            problems += validateMutantTests(mutant, projects, classesByProject)
        }
        problems.assert().describedAs("mutant header errors").isEmpty()
    }

    /**
     * A mutant that no longer applies guards nothing, and `mutationCheck` is not part of `check`: a refactoring that
     * strands one would show only at the RC gate. So every patch must apply to the working tree as it is
     * (`git apply --check`, which changes nothing). When one does not, rewrite it to break the same property where the
     * code now lives; the header says what it was for.
     */
    @Test
    fun `every mutant applies to the working tree`() {
        val root = Path(requireNotNull(System.getProperty("cosec.repository.root")) { "cosec.repository.root" })
        val stranded = Mutant.all(Path("mutants")).filter { mutant ->
            val check = ProcessBuilder(
                GIT,
                "apply",
                "--check",
                "--whitespace=nowarn",
                mutant.patch.toAbsolutePath().toString(),
            ).directory(root.toFile()).redirectErrorStream(true).start()
            val output = check.inputStream.bufferedReader().readText()
            val applies = check.waitFor(APPLY_TIMEOUT_SECONDS, TimeUnit.SECONDS) && check.exitValue() == 0
            if (!applies) {
                check.destroyForcibly()
                println("${mutant.name}: $output")
            }
            !applies
        }
        stranded.map { it.name }.assert().describedAs("mutants that no longer apply").isEmpty()
    }

    /**
     * A build that fails for a reason of its own (a dependency that Maven Central refused with a 429 while many jobs
     * resolved at once) is neither a mutant that does not compile nor one that survived: the first full run on CI
     * reported such failures as `DOES_NOT_COMPILE` and `SURVIVED`.
     */
    @Test
    fun `a failed build is told from a compile error, a kill and a survivor`() {
        val ok = Build(0, "")
        val compileError = Build(1, "e: file:///w/Engine.kt:12:5 Unresolved reference 'x'\nBUILD FAILED")
        val network = Build(1, "Could not GET 'https://repo.maven.apache.org/x.pom'. Received status code 429")
        verdict(compileError, null, 0).assert().isEqualTo(MutantResult.DOES_NOT_COMPILE)
        verdict(network, null, 0).assert().isEqualTo(MutantResult.BUILD_FAILED)
        verdict(ok, Build(1, "1 test failed"), 2).assert().isEqualTo(MutantResult.KILLED)
        verdict(ok, ok, 0).assert().isEqualTo(MutantResult.SURVIVED)
        verdict(ok, network, 0).assert().isEqualTo(MutantResult.BUILD_FAILED)
        Build(1, "src/A.java:3: error: cannot find symbol").hasCompilerErrors.assert().isTrue()
    }

    /** The verdict is read from the result files: a non-zero exit with none, or with only passing tests, is no kill. */
    @Test
    fun `only a failed test in a result file is a kill`() {
        fun results(vararg reports: String): Path {
            val worktree = Files.createTempDirectory(temp, "worktree")
            reports.forEachIndexed { index, xml ->
                val directory = Files.createDirectories(worktree.resolve("core/x/build/test-results/test"))
                Files.writeString(directory.resolve("TEST-$index.xml"), xml)
            }
            return worktree
        }
        val passing = """<testsuite tests="3" failures="0"><testcase name="a"/></testsuite>"""
        val failing = """<testsuite tests="3" failures="1"><testcase name="a"><failure message="x"/></testcase></testsuite>"""
        val crashed = Build(1, "Could not GET 'https://repo.maven.apache.org/x.pom'. Received status code 429")
        val ok = Build(0, "")

        // Non-zero exit, no result file at all: the test task never ran.
        MutationCheck.failedTests(results()).assert().isEqualTo(0)
        verdict(ok, crashed, MutationCheck.failedTests(results())).assert().isEqualTo(MutantResult.BUILD_FAILED)
        // Non-zero exit, results present and all passing: not a kill either.
        MutationCheck.failedTests(results(passing)).assert().isEqualTo(0)
        verdict(ok, crashed, MutationCheck.failedTests(results(passing))).assert().isEqualTo(MutantResult.BUILD_FAILED)
        // A clean pass is a survivor.
        verdict(ok, ok, MutationCheck.failedTests(results(passing))).assert().isEqualTo(MutantResult.SURVIVED)
        // A failed test in a result file is a kill, whatever else the build did.
        MutationCheck.failedTests(results(passing, failing)).assert().isEqualTo(1)
        verdict(
            ok,
            crashed,
            MutationCheck.failedTests(results(passing, failing))
        ).assert().isEqualTo(MutantResult.KILLED)
        // Reports outside a `test-results` directory are not test results.
        val stray = Files.createTempDirectory(temp, "stray")
        Files.writeString(Files.createDirectories(stray.resolve("build/reports")).resolve("TEST-0.xml"), failing)
        MutationCheck.failedTests(stray).assert().isEqualTo(0)
    }

    @Test
    fun `the header is read before the diff`() {
        val patch = Files.writeString(
            temp.resolve("x.patch"),
            "# Rule: ALG-1, ALG-2\n# Mutant: breaks it\n# Tests: :a:test --tests X :conformance:test\n\ndiff --git a/f b/f\n",
        )
        val mutant = Mutant.read(patch)
        mutant.name.assert().isEqualTo("x")
        mutant.rules.assert().containsExactly("ALG-1", "ALG-2")
        mutant.tests.assert().containsExactly(":a:test", "--tests", "X", ":conformance:test")
        mutant.compileTasks.assert().containsExactly(":a:testClasses", ":conformance:testClasses")
        val missing = Files.writeString(temp.resolve("y.patch"), "# Rule: ALG-1\n\ndiff --git a/f b/f\n")
        assertThrows<IllegalArgumentException> { Mutant.read(missing) }.message.assert().contains("Mutant")
    }

    @Test
    fun `stale rules and unmatched test filters are rejected`() {
        val rules = mapOf(
            "SCP-7" to RuleEntry("SCP-7", "s", "st", "engine", emptyList(), emptyList(), null, "SCP-10"),
            "SCP-10" to RuleEntry("SCP-10", "s", "st", "engine", emptyList(), emptyList(), null, null),
        )
        val mutant = Mutant(
            name = "bad",
            rules = listOf("SCP-7", "NOPE-1", "SCP-10"),
            description = "breaks something",
            tests = listOf(":runtime:test", "--tests", "me.ahoo.cosec.runtime.NoSuchTest", ":conformance:test,"),
            patch = temp.resolve("bad.patch"),
        )
        validateMutantRules(mutant, rules).assert().containsExactly(
            "bad names superseded rule SCP-7 (superseded by SCP-10)",
            "bad names unknown rule NOPE-1",
        )
        val cache = mutableMapOf("runtime" to setOf("me.ahoo.cosec.runtime.stage.MembershipResolverTest"))
        validateMutantTests(mutant, mapOf("runtime" to temp), cache).assert().containsExactly(
            "bad has --tests me.ahoo.cosec.runtime.NoSuchTest matching no test class in :runtime",
            "bad has unexpected # Tests token :conformance:test,",
        )
    }
}

private const val APPLY_TIMEOUT_SECONDS = 60L
private val PACKAGE_DECLARATION = Regex("^\\s*package\\s+([\\w.]+)", RegexOption.MULTILINE)
private val CLASS_DECLARATION = Regex(
    "^\\s*(?:(?:public|internal|open|abstract|sealed|data|inner|final)\\s+)*class\\s+(\\w+)",
    RegexOption.MULTILINE,
)

private fun validateMutantRules(mutant: Mutant, rules: Map<String, RuleEntry>): List<String> =
    mutant.rules.mapNotNull { id ->
        val rule = rules[id]
        when {
            rule == null -> "${mutant.name} names unknown rule $id"
            rule.superseded != null -> "${mutant.name} names superseded rule $id (superseded by ${rule.superseded})"
            else -> null
        }
    }

private fun validateMutantTests(
    mutant: Mutant,
    projects: Map<String, Path>,
    classesByProject: MutableMap<String, Set<String>>,
): List<String> {
    val problems = ArrayList<String>()
    var currentProject: String? = null
    var index = 0
    while (index < mutant.tests.size) {
        val token = mutant.tests[index]
        when {
            token.startsWith(":") && token.endsWith(":test") -> {
                val project = token.removePrefix(":").removeSuffix(":test")
                if (project !in projects) {
                    problems += "${mutant.name} names unknown test project $token"
                    currentProject = null
                } else {
                    currentProject = project
                }
            }
            token == "--tests" && index + 1 < mutant.tests.size -> {
                val filter = mutant.tests[++index]
                val project = currentProject
                if (project == null) {
                    problems += "${mutant.name} has --tests $filter without a preceding :<project>:test task"
                } else {
                    val classes = classesByProject.getOrPut(project) { testClassesIn(projects.getValue(project)) }
                    if (!matchesAnyTestClass(filter, classes)) {
                        problems += "${mutant.name} has --tests $filter matching no test class in :$project"
                    }
                }
            }
            else -> problems += "${mutant.name} has unexpected # Tests token $token"
        }
        index++
    }
    return problems
}

private fun testClassesIn(projectDir: Path): Set<String> {
    val classes = HashSet<String>()
    for (root in listOf("src/test/kotlin", "src/test/java").map(projectDir::resolve)) {
        if (!root.isDirectory()) continue
        Files.walk(root).use { paths ->
            paths.filter { it.isRegularFile() && it.extension in setOf("kt", "java") }.forEach { file ->
                val text = file.readText()
                val pkg = PACKAGE_DECLARATION.find(text)?.groupValues?.get(1).orEmpty()
                val prefix = if (pkg.isEmpty()) "" else "$pkg."
                classes += "$prefix${file.nameWithoutExtension}"
                CLASS_DECLARATION.findAll(text).forEach { match ->
                    classes += "$prefix${match.groupValues[1]}"
                }
            }
        }
    }
    return classes
}

private fun matchesAnyTestClass(filter: String, classes: Set<String>): Boolean {
    fun matches(pattern: String): Boolean {
        val regex = Regex("^" + pattern.split('*').joinToString(".*") { Regex.escape(it) } + "$")
        return classes.any(regex::matches)
    }
    if (matches(filter)) return true
    if (!filter.endsWith(".*") && '.' in filter) {
        return matches(filter.substringBeforeLast('.'))
    }
    return false
}

/** `git` by its absolute path on the `PATH` (`git.exe` on Windows), so the test runs the binary it found. */
private val GIT: String by lazy {
    Executables.find("git")?.toString() ?: error("git is not on the PATH")
}
