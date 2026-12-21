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

package me.ahoo.cosec.gateway.server

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isExecutable
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Verifies `cosec-gateway-server`'s generic external plugin directory loading (`$APP_HOME/plugins`, overridable via
 * `COSEC_PLUGINS_DIR`):
 * - `COSEC_PLUGINS_DIR` is consumed and unset before Java launches so Spring Boot's `UnknownProperties` (`SNP-9`) never
 *   sees it.
 * - When the plugin directory is missing or contains no `*.jar` files, `CLASSPATH` stays byte-for-byte unchanged so the
 *   JDK 25 AOT cache (`-XX:AOTMode=on`) matches.
 * - When external plugin jars are present, they are appended deterministically (including paths with spaces and symlinks)
 *   and Spring Boot discovers their `@AutoConfiguration` through `AutoConfiguration.imports`.
 */
class GatewayServerPluginLoadingTest {

    private val distDir: Path = Path.of(
        requireNotNull(System.getProperty("cosec.gateway.dist.dir")) {
            "System property cosec.gateway.dist.dir is not set; run tests through Gradle."
        }
    )

    private val unixStartScript: Path = distDir.resolve("bin/cosec-gateway-server")
    private val windowsStartScript: Path = distDir.resolve("bin/cosec-gateway-server.bat")
    private val isWindows: Boolean = System.getProperty("os.name").lowercase().contains("win")

    @Test
    fun `distribution includes an empty plugins directory and both start scripts clear COSEC_PLUGINS_DIR`() {
        val pluginsDir = distDir.resolve("plugins")
        pluginsDir.exists().assert().isTrue()
        pluginsDir.isDirectory().assert().isTrue()
        pluginsDir.listDirectoryEntries().assert().isEmpty()

        unixStartScript.exists().assert().isTrue()
        val unixContent = unixStartScript.readText()
        unixContent.assert()
            .contains("""COSEC_PLUGINS_DIR:-"${'$'}APP_HOME/plugins"""")
            .contains("unset COSEC_PLUGINS_DIR")

        windowsStartScript.exists().assert().isTrue()
        val windowsContent = windowsStartScript.readText()
        windowsContent.assert()
            .contains("""set "PLUGINS_DIR=%COSEC_PLUGINS_DIR%"""")
            .contains("""set "PLUGINS_DIR=%APP_HOME%\plugins"""")
            .contains("""set "COSEC_PLUGINS_DIR="""")
            .contains("""endlocal & setlocal & set "COSEC_PLUGINS_DIR=" & "%JAVA_EXE%"""")

        if (!isWindows) {
            unixStartScript.isExecutable().assert().isTrue()
            val syntaxCheck = runProcess(listOf("sh", "-n", unixStartScript.toString()), distDir)
            syntaxCheck.exitCode.assert().describedAs("sh -n output: ${syntaxCheck.output}").isEqualTo(0)
        }
    }

    @Test
    fun `start script keeps CLASSPATH byte-for-byte identical without plugin jars and appends jars safely`(
        @TempDir tempDir: Path
    ) {
        assumeFalse(isWindows, "Unix start script execution test runs on POSIX hosts.")

        val fakeJavaHome = createJavaArgInspectShim(tempDir.resolve("fake-java-home"))
        val workDir = prepareWorkDir(tempDir.resolve("work"))

        // 1. Default empty $APP_HOME/plugins establishes the exact baseline CLASSPATH.
        val baseline = runStartScriptWithShim(fakeJavaHome, workDir, pluginsDirEnv = null)
        baseline.pluginsDirEnvValue.assert().isEqualTo("<UNSET>")
        baseline.classpath.assert().isNotBlank()

        // 2. Empty COSEC_PLUGINS_DIR falls back to $APP_HOME/plugins, unsets the var, and preserves CLASSPATH.
        val emptyEnv = runStartScriptWithShim(fakeJavaHome, workDir, pluginsDirEnv = "")
        emptyEnv.pluginsDirEnvValue.assert().isEqualTo("<UNSET>")
        emptyEnv.classpath.assert().isEqualTo(baseline.classpath)

        // 3. Missing COSEC_PLUGINS_DIR preserves CLASSPATH byte-for-byte.
        val missingDir = tempDir.resolve("does-not-exist")
        val missingResult = runStartScriptWithShim(fakeJavaHome, workDir, pluginsDirEnv = missingDir.toString())
        missingResult.pluginsDirEnvValue.assert().isEqualTo("<UNSET>")
        missingResult.classpath.assert().isEqualTo(baseline.classpath)

        // 4. Directory with only non-jar files and a directory named '*.jar' preserves CLASSPATH byte-for-byte.
        val noJarsDir = tempDir.resolve("no-jars").createDirectories()
        noJarsDir.resolve("README.txt").writeText("not a jar")
        noJarsDir.resolve("directory-not-a-file.jar").createDirectories()
        val noJarsResult = runStartScriptWithShim(fakeJavaHome, workDir, pluginsDirEnv = noJarsDir.toString())
        noJarsResult.pluginsDirEnvValue.assert().isEqualTo("<UNSET>")
        noJarsResult.classpath.assert().isEqualTo(baseline.classpath)

        // 5. Directory with spaces, trailing slash, regular jars, symlinked jar, and non-jar files.
        val populatedDir = tempDir.resolve("my plugins dir").createDirectories()
        val jarB = populatedDir.resolve("b-plugin.jar").apply { writeText("b") }
        val jarA = populatedDir.resolve("a plugin.jar").apply { writeText("a") }
        val targetJar = tempDir.resolve("external-target.jar").apply { writeText("c") }
        val jarC = Files.createSymbolicLink(populatedDir.resolve("c-link.jar"), targetJar)
        populatedDir.resolve("ignored.txt").writeText("ignored")

        val populatedResult = runStartScriptWithShim(fakeJavaHome, workDir, pluginsDirEnv = "$populatedDir/")
        populatedResult.pluginsDirEnvValue.assert().isEqualTo("<UNSET>")
        populatedResult.classpath.assert().isEqualTo(
            "${baseline.classpath}:$jarA:$jarB:$jarC"
        )
    }

    @Test
    fun `gateway server launches cleanly when plugins directory is missing`(@TempDir tempDir: Path) {
        assumeFalse(isWindows, "Unix start script execution test runs on POSIX hosts.")

        val workDir = prepareWorkDir(tempDir.resolve("work"))
        val missingPluginsDir = tempDir.resolve("missing-plugins")
        val result = launchGatewayServer(
            workDir = workDir,
            pluginsDirEnv = missingPluginsDir.toString(),
            extraJvmOpts = emptyList(),
        )

        result.exitCode.assert()
            .describedAs("Gateway startup failed with missing plugins dir:\n${result.output}")
            .isEqualTo(0)
    }

    @Test
    fun `gateway server loads external plugin jar and executes its Spring AutoConfiguration`(@TempDir tempDir: Path) {
        assumeFalse(isWindows, "Unix start script execution test runs on POSIX hosts.")

        val pluginsDir = tempDir.resolve("external plugins").createDirectories()
        val pluginJar = pluginsDir.resolve("test-external-plugin.jar")
        buildTestPluginJar(tempDir.resolve("plugin-build"), pluginJar)

        val workDir = prepareWorkDir(tempDir.resolve("work"))
        val markerFile = tempDir.resolve("plugin-loaded.marker")
        val result = launchGatewayServer(
            workDir = workDir,
            pluginsDirEnv = pluginsDir.toString(),
            extraJvmOpts = listOf("-D$PLUGIN_MARKER_PROPERTY=$markerFile"),
        )

        result.exitCode.assert()
            .describedAs("Gateway startup failed with external plugin jar:\n${result.output}")
            .isEqualTo(0)
        markerFile.exists().assert()
            .describedAs("External plugin AutoConfiguration did not create marker file:\n${result.output}")
            .isTrue()
        markerFile.readText().assert().isEqualTo(PLUGIN_MARKER_CONTENT)
    }

    private fun launchGatewayServer(
        workDir: Path,
        pluginsDirEnv: String,
        extraJvmOpts: List<String>,
    ): ProcessResult {
        val jvmOpts = buildList {
            add("-Xms256M")
            add("-Xmx512M")
            add("-Dcocache.backend=memory")
            add("-Dserver.port=0")
            add("-Dmanagement.server.port=0")
            add("-Dspring.context.exit=onRefresh")
            addAll(extraJvmOpts)
        }.joinToString(" ") { "\"$it\"" }

        return runProcess(
            command = listOf(unixStartScript.toString()),
            workDir = workDir,
            env = mapOf(
                "JAVA_HOME" to System.getProperty("java.home"),
                "COSEC_PLUGINS_DIR" to pluginsDirEnv,
                "COSEC_JWT_SECRET" to "plugin-test-only-not-a-secret-0123456789",
                "SPRING_DATA_REDIS_URL" to "redis://127.0.0.1:1",
                "JAVA_OPTS" to jvmOpts,
            ),
            timeoutSeconds = 120,
        )
    }

    private fun runStartScriptWithShim(
        fakeJavaHome: Path,
        workDir: Path,
        pluginsDirEnv: String?,
    ): ShimInvocation {
        val env = buildMap {
            put("JAVA_HOME", fakeJavaHome.toString())
            if (pluginsDirEnv != null) {
                put("COSEC_PLUGINS_DIR", pluginsDirEnv)
            }
        }
        val result = runProcess(
            command = listOf(unixStartScript.toString()),
            workDir = workDir,
            env = env,
            removedEnv = if (pluginsDirEnv == null) setOf("COSEC_PLUGINS_DIR") else emptySet(),
        )
        result.exitCode.assert().describedAs("Shim invocation failed:\n${result.output}").isEqualTo(0)

        val lines = result.output.lines()
        val classpath = lines.firstOrNull { it.startsWith("CLASSPATH=") }?.removePrefix("CLASSPATH=")
        val envLine = lines.firstOrNull { it.startsWith("COSEC_PLUGINS_DIR=") }?.removePrefix("COSEC_PLUGINS_DIR=")
        classpath.assert().describedAs("Shim output missing CLASSPATH:\n${result.output}").isNotNull()
        envLine.assert().describedAs("Shim output missing COSEC_PLUGINS_DIR:\n${result.output}").isNotNull()
        return ShimInvocation(classpath = classpath!!, pluginsDirEnvValue = envLine!!)
    }

    private fun createJavaArgInspectShim(javaHome: Path): Path {
        val binDir = javaHome.resolve("bin").createDirectories()
        val javaBin = binDir.resolve("java")
        javaBin.writeText(
            """
            #!/bin/sh
            set -eu
            if [ "${'$'}{COSEC_PLUGINS_DIR+SET}" = "SET" ]; then
                printf 'COSEC_PLUGINS_DIR=%s\n' "${'$'}COSEC_PLUGINS_DIR"
            else
                printf 'COSEC_PLUGINS_DIR=<UNSET>\n'
            fi
            prev=""
            for arg in "${'$'}@"; do
                if [ "${'$'}prev" = "-classpath" ]; then
                    printf 'CLASSPATH=%s\n' "${'$'}arg"
                    break
                fi
                prev="${'$'}arg"
            done
            """.trimIndent() + "\n"
        )
        javaBin.toFile().setExecutable(true, false)
        return javaHome
    }

    private fun buildTestPluginJar(buildDir: Path, targetJar: Path) {
        val srcDir = buildDir.resolve("src/test/cosec/plugin").createDirectories()
        val classesDir = buildDir.resolve("classes").createDirectories()
        val sourceFile = srcDir.resolve("$PLUGIN_SIMPLE_NAME.java")
        sourceFile.writeText(testPluginJavaSource())

        val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler()) {
            "JDK compiler is required to compile the test plugin jar."
        }
        val stderr = ByteArrayOutputStream()
        val exitCode = compiler.run(
            null,
            null,
            stderr,
            "-classpath",
            System.getProperty("java.class.path"),
            "-d",
            classesDir.toString(),
            sourceFile.toString(),
        )
        exitCode.assert()
            .describedAs("Failed to compile test plugin jar:\n${stderr.toString(StandardCharsets.UTF_8)}")
            .isEqualTo(0)

        val classEntryPath = "${PLUGIN_PACKAGE.replace('.', '/')}/$PLUGIN_SIMPLE_NAME.class"
        val compiledClass = classesDir.resolve(classEntryPath)
        JarOutputStream(Files.newOutputStream(targetJar)).use { jar ->
            jar.putNextEntry(JarEntry(classEntryPath))
            jar.write(Files.readAllBytes(compiledClass))
            jar.closeEntry()

            jar.putNextEntry(JarEntry(AUTO_CONFIGURATION_IMPORTS))
            jar.write("$PLUGIN_CLASS_NAME\n".toByteArray(StandardCharsets.UTF_8))
            jar.closeEntry()
        }
    }

    private fun testPluginJavaSource(): String =
        """
        package $PLUGIN_PACKAGE;

        import java.io.IOException;
        import java.io.UncheckedIOException;
        import java.nio.charset.StandardCharsets;
        import java.nio.file.Files;
        import java.nio.file.Path;
        import org.springframework.boot.autoconfigure.AutoConfiguration;
        import org.springframework.context.annotation.Bean;

        @AutoConfiguration
        public class $PLUGIN_SIMPLE_NAME {

            @Bean
            public String testExternalPluginMarker() {
                String markerFile = System.getProperty("$PLUGIN_MARKER_PROPERTY");
                if (markerFile != null && !markerFile.isEmpty()) {
                    try {
                        Files.writeString(Path.of(markerFile), "$PLUGIN_MARKER_CONTENT", StandardCharsets.UTF_8);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }
                return "$PLUGIN_MARKER_CONTENT";
            }
        }
        """.trimIndent() + "\n"

    private fun prepareWorkDir(workDir: Path): Path {
        workDir.resolve("logs").createDirectories()
        workDir.resolve("data").createDirectories()
        return workDir
    }

    private fun runProcess(
        command: List<String>,
        workDir: Path,
        env: Map<String, String> = emptyMap(),
        removedEnv: Set<String> = emptySet(),
        timeoutSeconds: Long = 30,
    ): ProcessResult {
        val builder = ProcessBuilder(command)
            .directory(workDir.toFile())
            .redirectErrorStream(true)
        builder.environment().apply {
            removedEnv.forEach(::remove)
            putAll(env)
        }
        val process = builder.start()
        val output = process.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            error("Process timed out after ${timeoutSeconds}s: $command\n$output")
        }
        return ProcessResult(process.exitValue(), output)
    }

    private data class ProcessResult(
        val exitCode: Int,
        val output: String,
    )

    private data class ShimInvocation(
        val classpath: String,
        val pluginsDirEnvValue: String,
    )

    private companion object {
        const val PLUGIN_PACKAGE = "test.cosec.plugin"
        const val PLUGIN_SIMPLE_NAME = "TestExternalPluginAutoConfiguration"
        const val PLUGIN_CLASS_NAME = "$PLUGIN_PACKAGE.$PLUGIN_SIMPLE_NAME"
        const val PLUGIN_MARKER_PROPERTY = "test.plugin.marker.file"
        const val PLUGIN_MARKER_CONTENT = "loaded:test-external-plugin"
        const val AUTO_CONFIGURATION_IMPORTS =
            "META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports"
    }
}
