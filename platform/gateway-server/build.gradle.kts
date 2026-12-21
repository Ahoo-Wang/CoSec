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

import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.jvm.application.tasks.CreateStartScripts
import org.gradle.process.CommandLineArgumentProvider

plugins {
    application
    alias(libs.plugins.kotlin)
    alias(libs.plugins.kotlin.spring)
}

kotlin {
    jvmToolchain(21)
}
// The image's defaults are src/main/resources/application.yaml, in the jar. A ./config/application.yaml the operator
// mounts (Spring Boot's default locations include file:./config/, the start script's working directory) is read in
// addition and wins key by key: replacing the file never drops a default (UB-21).
tasks.jar.configure {
    manifest {
        attributes(
            "Implementation-Title" to application.applicationName,
            "Implementation-Version" to archiveVersion,
        )
    }
}
application {
    mainClass.set("me.ahoo.cosec.gateway.server.GatewayServerKt")
    // The project is :gateway-server (RFC 0011 D1); the distribution, its script and the image paths keep the old name.
    applicationName = "cosec-gateway-server"
    applicationDefaultJvmArgs = listOf(
        "-Xms2048M",
        "-Xmx2048M",
        "-XX:MaxMetaspaceSize=256M",
        "-XX:MaxDirectMemorySize=512M",
        "-Xss1m",
        "-server",
        "-XX:+UseZGC",
        "-Xlog:gc*:file=logs/$applicationName-gc.log:time,tags:filecount=10,filesize=32M",
        "-XX:+HeapDumpOnOutOfMemoryError",
        "-XX:HeapDumpPath=data",
        // No JMX agent (UB-2): whoever wants one sets it in JAVA_OPTS, bound to loopback (operations/deployment).
    )
}

// `run` reads what the image reads: from src/dist, as the distribution's home, its ./config/ and ./logs/ are the image's.
tasks.named<JavaExec>("run") {
    workingDir = file("src/dist")
}

// External plugin directory loading ($APP_HOME/plugins, overridable via COSEC_PLUGINS_DIR).
// COSEC_PLUGINS_DIR is read into a local variable and unset before launching Java so Spring Boot's UnknownProperties
// (SNP-9) never sees it. When the directory is missing or contains no *.jar files, CLASSPATH stays byte-for-byte
// unchanged so the JDK 25 AOT cache (-XX:AOTCache / -XX:AOTMode=on) continues to match.
tasks.named<CreateStartScripts>("startScripts") {
    val unixPluginsSnippet = """
        plugins_dir=${'$'}{COSEC_PLUGINS_DIR:-"${'$'}APP_HOME/plugins"}
        unset COSEC_PLUGINS_DIR
        if [ -d "${'$'}plugins_dir" ] ; then
            for plugin_jar in "${'$'}{plugins_dir%/}"/*.jar ; do
                if [ -f "${'$'}plugin_jar" ] ; then
                    CLASSPATH=${'$'}CLASSPATH:${'$'}plugin_jar
                fi
            done
        fi
    """.trimIndent()
    val windowsPluginsSnippet = listOf(
        """set "PLUGINS_DIR=%COSEC_PLUGINS_DIR%"""",
        """if "%PLUGINS_DIR%"=="" set "PLUGINS_DIR=%APP_HOME%\plugins"""",
        """set "COSEC_PLUGINS_DIR="""",
        """if exist "%PLUGINS_DIR%\*.jar" for %%i in ("%PLUGINS_DIR%\*.jar") do call set "CLASSPATH=%%CLASSPATH%%;%%~fi"""",
    ).joinToString("\r\n")

    inputs.property("unixPluginsSnippet", unixPluginsSnippet)
    inputs.property("windowsPluginsSnippet", windowsPluginsSnippet)

    doLast {
        val unixContent = unixScript.readText()
        val unixClasspathRegex = Regex("(?m)^CLASSPATH=.*$")
        val unixMatches = unixClasspathRegex.findAll(unixContent).toList()
        check(unixMatches.size == 1) {
            "Expected exactly one CLASSPATH= line in ${unixScript.name}, found ${unixMatches.size}."
        }
        val unixMatch = unixMatches.single()
        val patchedUnix = buildString(unixContent.length + unixPluginsSnippet.length + 2) {
            append(unixContent, 0, unixMatch.range.last + 1)
            append("\n\n")
            append(unixPluginsSnippet)
            append(unixContent, unixMatch.range.last + 1, unixContent.length)
        }
        unixScript.writeText(patchedUnix)

        val windowsContent = windowsScript.readText()
        val windowsClasspathRegex = Regex("(?m)^set CLASSPATH=[^\\r\\n]*")
        val windowsMatches = windowsClasspathRegex.findAll(windowsContent).toList()
        check(windowsMatches.size == 1) {
            "Expected exactly one 'set CLASSPATH=' line in ${windowsScript.name}, found ${windowsMatches.size}."
        }
        val windowsMatch = windowsMatches.single()
        val withWindowsPlugins = buildString(windowsContent.length + windowsPluginsSnippet.length + 4) {
            append(windowsContent, 0, windowsMatch.range.last + 1)
            append("\r\n\r\n")
            append(windowsPluginsSnippet)
            append(windowsContent, windowsMatch.range.last + 1, windowsContent.length)
        }
        val endlocalAnchor = """endlocal & "%JAVA_EXE%""""
        val anchorCount = withWindowsPlugins.split(endlocalAnchor).size - 1
        check(anchorCount == 1) {
            "Expected exactly one '$endlocalAnchor' anchor in ${windowsScript.name}, found $anchorCount."
        }
        val patchedWindows = withWindowsPlugins.replace(
            endlocalAnchor,
            """endlocal & setlocal & set "COSEC_PLUGINS_DIR=" & "%JAVA_EXE%""""
        )
        windowsScript.writeText(patchedWindows)
    }
}

tasks.named<Test>("test") {
    useJUnitPlatform()
    testLogging {
        exceptionFormat = TestExceptionFormat.FULL
    }
    dependsOn(tasks.named("installDist"))
    val installDistDir = layout.buildDirectory.dir("install/${application.applicationName}")
    inputs.dir(installDistDir)
        .withPropertyName("gatewayServerInstallDist")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            listOf("-Dcosec.gateway.dist.dir=${installDistDir.get().asFile.absolutePath}")
        }
    )
}

dependencies {
    implementation(platform(project(":dependencies")))
    implementation("io.netty:netty-all")
    implementation(project(":cocache"))
    implementation(project(":webflux"))
    implementation(project(":gateway"))
    implementation(project(":opentelemetry"))
    implementation(project(":spring-boot"))
    implementation(project(":kafka"))
    implementation("org.springframework.boot:spring-boot-starter-kafka")
    implementation(project(":ip2region"))
    // cosec.authorization, cosec.snapshot.* and the listener meters, scraped from the management port (UB-8, UB-2).
    implementation(project(":micrometer"))
    implementation(libs.micrometer.registry.prometheus)
    implementation("me.ahoo.cocache:cocache-spring-boot-starter")
    implementation("com.github.ben-manes.caffeine:caffeine")
    implementation("org.springframework.boot:spring-boot-starter-cache")
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    implementation("org.springframework.cloud:spring-cloud-starter-gateway-server-webflux")
    implementation("org.springframework.cloud:spring-cloud-starter-loadbalancer")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    testImplementation(platform(libs.junit.bom))
    testImplementation("me.ahoo.test:fluent-assert-core")
    testImplementation("org.junit.jupiter:junit-jupiter-api")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine")
    testImplementation("io.projectreactor:reactor-test")
}
