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
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Realistic external plugin smoke test against the installed `cosec-gateway-server` distribution:
 * dynamically builds an external plugin jar (placed in a read-only `COSEC_PLUGINS_DIR`) registered through
 * `AutoConfiguration.imports` using `@Configuration(proxyBeanMethods = false)` with:
 * 1. `LoadBalancerClientSpecification("default.smokeExternalPlugin", ...)` registering a custom
 *    `ReactorServiceInstanceLoadBalancer`;
 * 2. a `HttpHeadersFilter` with `Type.REQUEST`;
 * 3. a `HttpHeadersFilter` with `Type.RESPONSE`.
 *
 * Verifies clean boot (exit 0, no `NoUniqueBeanDefinitionException`, no `SNP-9` `UnknownProperties` error on
 * `COSEC_PLUGINS_DIR`), `LoadBalancerClientFactory` resolution, coexistence with CoSec's `IdentityHeadersFilter`,
 * and `-Dspring.context.exit=onRefresh` compatibility.
 */
class GatewayServerRealisticPluginSmokeTest {

    private val distDir: Path = Path.of(
        requireNotNull(System.getProperty("cosec.gateway.dist.dir")) {
            "System property cosec.gateway.dist.dir is not set; run tests through Gradle."
        }
    )

    private val unixStartScript: Path = distDir.resolve("bin/cosec-gateway-server")
    private val isWindows: Boolean = System.getProperty("os.name").lowercase().contains("win")

    @Test
    fun `realistic external plugin jar loads from read-only directory and coexists with SCG and CoSec`(
        @TempDir tempDir: Path
    ) {
        assumeFalse(isWindows, "Unix start script execution test runs on POSIX hosts.")

        val pluginsDir = tempDir.resolve("readonly plugins").createDirectories()
        val pluginJar = pluginsDir.resolve("realistic-smoke-plugin.jar")
        buildRealisticPluginJar(tempDir.resolve("plugin-build"), pluginJar)

        val workDir = tempDir.resolve("work").createDirectories()
        workDir.resolve("logs").createDirectories()
        workDir.resolve("data").createDirectories()
        val reportFile = tempDir.resolve("smoke-report.txt")

        pluginJar.toFile().setReadOnly().assert().isTrue()
        pluginsDir.toFile().setReadOnly().assert().isTrue()
        val fullResult: ProcessResult
        val onRefreshResult: ProcessResult
        try {
            // 1. Full boot: ApplicationRunner resolves LoadBalancerClientFactory child context (which calls refresh()
            // on the child context and therefore runs without spring.context.exit=onRefresh) and verifies filters.
            fullResult = launchGatewayServer(
                workDir = workDir,
                pluginsDir = pluginsDir,
                extraJvmOpts = listOf("-D$SMOKE_REPORT_PROPERTY=$reportFile"),
            )
            // 2. Refresh-exit boot (same flag used by aot-train.sh) with the same read-only plugin jar.
            onRefreshResult = launchGatewayServer(
                workDir = workDir,
                pluginsDir = pluginsDir,
                extraJvmOpts = listOf("-Dspring.context.exit=onRefresh"),
            )
        } finally {
            pluginsDir.toFile().setWritable(true, false)
            pluginJar.toFile().setWritable(true, false)
        }

        fullResult.exitCode.assert()
            .describedAs("Gateway startup failed with realistic plugin jar:\n${fullResult.output}")
            .isEqualTo(0)
        reportFile.exists().assert()
            .describedAs("Smoke verifier did not write report file:\n${fullResult.output}")
            .isTrue()

        val report = reportFile.readText()
        report.assert()
            .contains("spec=default.smokeExternalPlugin")
            .contains("loadBalancer=$PLUGIN_PACKAGE.SmokeLoadBalancerConfiguration\$SmokeExternalLoadBalancer")
            .contains("identityHeadersFilter=present")
            .contains("requestFilter=stripped-target-and-forged-identity")
            .contains("forwardedIdentity=preserved-trusted-only")
            .contains("responseFilter=stripped-target-only")

        onRefreshResult.exitCode.assert()
            .describedAs("Gateway onRefresh boot failed with realistic plugin jar:\n${onRefreshResult.output}")
            .isEqualTo(0)
    }

    private fun launchGatewayServer(
        workDir: Path,
        pluginsDir: Path,
        extraJvmOpts: List<String>,
    ): ProcessResult {
        val jvmOpts = buildList {
            add("-Xms256M")
            add("-Xmx512M")
            if (Runtime.version().feature() >= 25) {
                add("-XX:AOTMode=auto")
            }
            add("-Dcocache.backend=memory")
            add("-Dserver.port=0")
            add("-Dmanagement.server.port=0")
            addAll(extraJvmOpts)
        }.joinToString(" ") { "\"$it\"" }

        val builder = ProcessBuilder(unixStartScript.toString())
            .directory(workDir.toFile())
            .redirectErrorStream(true)
        builder.environment().putAll(
            mapOf(
                "JAVA_HOME" to System.getProperty("java.home"),
                "COSEC_PLUGINS_DIR" to pluginsDir.toString(),
                "COSEC_JWT_SECRET" to "realistic-plugin-smoke-not-a-secret-0123456789",
                "SPRING_DATA_REDIS_URL" to "redis://127.0.0.1:1",
                "JAVA_OPTS" to jvmOpts,
            )
        )
        val process = builder.start()
        val output = process.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        val finished = process.waitFor(120, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            error("Gateway process timed out after 120s:\n$output")
        }
        return ProcessResult(process.exitValue(), output)
    }

    private fun buildRealisticPluginJar(buildDir: Path, targetJar: Path) {
        val srcDir = buildDir.resolve("src/${PLUGIN_PACKAGE.replace('.', '/')}").createDirectories()
        val classesDir = buildDir.resolve("classes").createDirectories()
        val sources = mapOf(
            "SmokeExternalPluginConfiguration.java" to PLUGIN_CONFIGURATION_SOURCE,
            "SmokeLoadBalancerConfiguration.java" to LOAD_BALANCER_CONFIGURATION_SOURCE,
            "SmokePluginVerifier.java" to PLUGIN_VERIFIER_SOURCE,
        ).map { (name, content) ->
            srcDir.resolve(name).apply { writeText(content) }.toString()
        }

        val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler()) {
            "JDK compiler is required to compile the smoke plugin jar."
        }
        val stderr = ByteArrayOutputStream()
        val args = buildList {
            add("-classpath")
            add(System.getProperty("java.class.path"))
            add("-d")
            add(classesDir.toString())
            addAll(sources)
        }
        val exitCode = compiler.run(null, null, stderr, *args.toTypedArray())
        exitCode.assert()
            .describedAs("Failed to compile smoke plugin jar:\n${stderr.toString(StandardCharsets.UTF_8)}")
            .isEqualTo(0)

        JarOutputStream(Files.newOutputStream(targetJar)).use { jar ->
            Files.walk(classesDir).use { paths ->
                paths.filter { it.isRegularFile() }.sorted().forEach { classFile ->
                    val entryName = classesDir.relativize(classFile).toString().replace('\\', '/')
                    jar.putNextEntry(JarEntry(entryName))
                    jar.write(Files.readAllBytes(classFile))
                    jar.closeEntry()
                }
            }
            jar.putNextEntry(JarEntry(AUTO_CONFIGURATION_IMPORTS))
            jar.write("$PLUGIN_PACKAGE.SmokeExternalPluginConfiguration\n".toByteArray(StandardCharsets.UTF_8))
            jar.closeEntry()
        }
    }

    private data class ProcessResult(
        val exitCode: Int,
        val output: String,
    )

    private companion object {
        const val PLUGIN_PACKAGE = "test.cosec.plugin.smoke"
        const val SMOKE_REPORT_PROPERTY = "test.plugin.smoke.report.file"
        const val AUTO_CONFIGURATION_IMPORTS =
            "META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports"

        val PLUGIN_CONFIGURATION_SOURCE =
            """
            package $PLUGIN_PACKAGE;

            import org.springframework.boot.ApplicationRunner;
            import org.springframework.boot.SpringApplication;
            import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
            import org.springframework.cloud.loadbalancer.annotation.LoadBalancerClientSpecification;
            import org.springframework.context.ConfigurableApplicationContext;
            import org.springframework.context.annotation.Bean;
            import org.springframework.context.annotation.Configuration;
            import org.springframework.http.HttpHeaders;
            import org.springframework.web.server.ServerWebExchange;

            @Configuration(proxyBeanMethods = false)
            public class SmokeExternalPluginConfiguration {

                static final String SPEC_NAME = "default.smokeExternalPlugin";
                static final String STRIP_REQ_HEADER = "X-Plugin-Strip-Req";
                static final String STRIP_RESP_HEADER = "X-Plugin-Strip-Resp";

                @Bean
                public LoadBalancerClientSpecification smokeExternalPluginLoadBalancerSpecification() {
                    return new LoadBalancerClientSpecification(
                        SPEC_NAME,
                        new Class<?>[] { SmokeLoadBalancerConfiguration.class }
                    );
                }

                @Bean
                public HttpHeadersFilter smokeRequestHeadersFilter() {
                    return new SmokeRequestHeadersFilter();
                }

                @Bean
                public HttpHeadersFilter smokeResponseHeadersFilter() {
                    return new SmokeResponseHeadersFilter();
                }

                @Bean
                public ApplicationRunner smokeExternalPluginVerifier(ConfigurableApplicationContext context) {
                    return args -> {
                        String reportPath = System.getProperty("$SMOKE_REPORT_PROPERTY");
                        if (reportPath != null && !reportPath.isEmpty()) {
                            SmokePluginVerifier.verifyAndWriteReport(context, reportPath);
                            System.exit(SpringApplication.exit(context, () -> 0));
                        }
                    };
                }

                static final class SmokeRequestHeadersFilter implements HttpHeadersFilter {
                    @Override
                    public HttpHeaders filter(HttpHeaders input, ServerWebExchange exchange) {
                        HttpHeaders copy = new HttpHeaders();
                        copy.putAll(input);
                        copy.remove(STRIP_REQ_HEADER);
                        return copy;
                    }

                    @Override
                    public boolean supports(Type type) {
                        return type == Type.REQUEST;
                    }
                }

                static final class SmokeResponseHeadersFilter implements HttpHeadersFilter {
                    @Override
                    public HttpHeaders filter(HttpHeaders input, ServerWebExchange exchange) {
                        HttpHeaders copy = new HttpHeaders();
                        copy.putAll(input);
                        copy.remove(STRIP_RESP_HEADER);
                        return copy;
                    }

                    @Override
                    public boolean supports(Type type) {
                        return type == Type.RESPONSE;
                    }
                }
            }
            """.trimIndent() + "\n"

        val LOAD_BALANCER_CONFIGURATION_SOURCE =
            """
            package $PLUGIN_PACKAGE;

            import org.springframework.cloud.client.ServiceInstance;
            import org.springframework.cloud.client.loadbalancer.EmptyResponse;
            import org.springframework.cloud.client.loadbalancer.Request;
            import org.springframework.cloud.client.loadbalancer.Response;
            import org.springframework.cloud.loadbalancer.core.ReactorLoadBalancer;
            import org.springframework.cloud.loadbalancer.core.ReactorServiceInstanceLoadBalancer;
            import org.springframework.cloud.loadbalancer.support.LoadBalancerClientFactory;
            import org.springframework.context.annotation.Bean;
            import org.springframework.context.annotation.Condition;
            import org.springframework.context.annotation.ConditionContext;
            import org.springframework.context.annotation.Conditional;
            import org.springframework.context.annotation.Configuration;
            import org.springframework.core.env.Environment;
            import org.springframework.core.type.AnnotatedTypeMetadata;
            import reactor.core.publisher.Mono;

            @Configuration(proxyBeanMethods = false)
            public class SmokeLoadBalancerConfiguration {

                @Bean
                @Conditional(MissingReactorLoadBalancerCondition.class)
                public ReactorLoadBalancer<ServiceInstance> smokeExternalLoadBalancer(Environment environment) {
                    return new SmokeExternalLoadBalancer(environment.getProperty(LoadBalancerClientFactory.PROPERTY_NAME));
                }

                static final class MissingReactorLoadBalancerCondition implements Condition {
                    @Override
                    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
                        if (context.getBeanFactory() == null) {
                            return true;
                        }
                        return context.getBeanFactory()
                            .getBeanNamesForType(ReactorLoadBalancer.class, false, false).length == 0;
                    }
                }

                public static final class SmokeExternalLoadBalancer implements ReactorServiceInstanceLoadBalancer {
                    private final String serviceId;

                    SmokeExternalLoadBalancer(String serviceId) {
                        this.serviceId = serviceId;
                    }

                    public String serviceId() {
                        return serviceId;
                    }

                    @Override
                    public Mono<Response<ServiceInstance>> choose(Request request) {
                        return Mono.just(new EmptyResponse());
                    }
                }
            }
            """.trimIndent() + "\n"

        val PLUGIN_VERIFIER_SOURCE =
            """
            package $PLUGIN_PACKAGE;

            import java.io.IOException;
            import java.io.UncheckedIOException;
            import java.lang.reflect.Proxy;
            import java.nio.charset.StandardCharsets;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import java.util.HashMap;
            import java.util.List;
            import java.util.Map;
            import me.ahoo.cosec.document.identity.IdentityCodec;
            import me.ahoo.cosec.gateway.IdentityHeadersFilter;
            import org.springframework.cloud.client.ServiceInstance;
            import org.springframework.cloud.client.loadbalancer.reactive.ReactiveLoadBalancer;
            import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
            import org.springframework.cloud.loadbalancer.annotation.LoadBalancerClientSpecification;
            import org.springframework.cloud.loadbalancer.support.LoadBalancerClientFactory;
            import org.springframework.context.ApplicationContext;
            import org.springframework.http.HttpHeaders;
            import org.springframework.http.server.reactive.ServerHttpRequest;
            import org.springframework.web.server.ServerWebExchange;

            final class SmokePluginVerifier {
                private static final String FORWARDED_ATTRIBUTE = "cosec.identity.forwarded";

                private SmokePluginVerifier() {
                }

                static void verifyAndWriteReport(ApplicationContext context, String reportPath) {
                    Map<String, LoadBalancerClientSpecification> specs =
                        context.getBeansOfType(LoadBalancerClientSpecification.class);
                    boolean hasSpec = specs.values().stream()
                        .anyMatch(spec -> SmokeExternalPluginConfiguration.SPEC_NAME.equals(spec.getName()));
                    if (!hasSpec) {
                        throw new IllegalStateException("Missing LoadBalancerClientSpecification");
                    }

                    LoadBalancerClientFactory factory = context.getBean(LoadBalancerClientFactory.class);
                    ReactiveLoadBalancer<ServiceInstance> loadBalancer = factory.getInstance("orders");
                    if (!(loadBalancer instanceof SmokeLoadBalancerConfiguration.SmokeExternalLoadBalancer)) {
                        throw new IllegalStateException("Unexpected load balancer: " + loadBalancer);
                    }

                    IdentityHeadersFilter identityFilter = context.getBean(IdentityHeadersFilter.class);
                    Map<String, HttpHeadersFilter> allFilters = context.getBeansOfType(HttpHeadersFilter.class);
                    HttpHeadersFilter reqFilter = allFilters.values().stream()
                        .filter(SmokeExternalPluginConfiguration.SmokeRequestHeadersFilter.class::isInstance)
                        .findFirst()
                        .orElseThrow(() -> new IllegalStateException("Missing plugin REQUEST HttpHeadersFilter"));
                    HttpHeadersFilter respFilter = allFilters.values().stream()
                        .filter(SmokeExternalPluginConfiguration.SmokeResponseHeadersFilter.class::isInstance)
                        .findFirst()
                        .orElseThrow(() -> new IllegalStateException("Missing plugin RESPONSE HttpHeadersFilter"));

                    List<HttpHeadersFilter> requestFilters = List.of(reqFilter, identityFilter);
                    HttpHeaders forgedInput = new HttpHeaders();
                    forgedInput.set(SmokeExternalPluginConfiguration.STRIP_REQ_HEADER, "internal");
                    forgedInput.set(IdentityCodec.HEADER, "forged-identity");
                    forgedInput.set("X-Keep-Req", "ok");
                    HttpHeaders forgedFiltered =
                        HttpHeadersFilter.filterRequest(requestFilters, exchange(forgedInput, Map.of()));
                    if (forgedFiltered.get(SmokeExternalPluginConfiguration.STRIP_REQ_HEADER) != null
                        || forgedFiltered.get(IdentityCodec.HEADER) != null
                        || !"ok".equals(forgedFiltered.getFirst("X-Keep-Req"))) {
                        throw new IllegalStateException("Unexpected forged request headers: " + forgedFiltered);
                    }

                    HttpHeaders trustedInput = new HttpHeaders();
                    trustedInput.set(SmokeExternalPluginConfiguration.STRIP_REQ_HEADER, "internal");
                    trustedInput.set(IdentityCodec.HEADER, "forged-identity");
                    trustedInput.set("X-Keep-Req", "ok");
                    HttpHeaders trustedFiltered = HttpHeadersFilter.filterRequest(
                        requestFilters,
                        exchange(trustedInput, Map.of(FORWARDED_ATTRIBUTE, "trusted-identity-v1"))
                    );
                    if (trustedFiltered.get(SmokeExternalPluginConfiguration.STRIP_REQ_HEADER) != null
                        || !List.of("trusted-identity-v1").equals(trustedFiltered.get(IdentityCodec.HEADER))
                        || !"ok".equals(trustedFiltered.getFirst("X-Keep-Req"))) {
                        throw new IllegalStateException("Unexpected trusted request headers: " + trustedFiltered);
                    }

                    HttpHeaders responseInput = new HttpHeaders();
                    responseInput.set(SmokeExternalPluginConfiguration.STRIP_RESP_HEADER, "internal-hint");
                    responseInput.set("X-Keep-Resp", "ok");
                    HttpHeaders responseFiltered = HttpHeadersFilter.filter(
                        List.of(respFilter, identityFilter),
                        responseInput,
                        exchange(new HttpHeaders(), Map.of()),
                        HttpHeadersFilter.Type.RESPONSE
                    );
                    if (responseFiltered.get(SmokeExternalPluginConfiguration.STRIP_RESP_HEADER) != null
                        || !"ok".equals(responseFiltered.getFirst("X-Keep-Resp"))) {
                        throw new IllegalStateException("Unexpected response headers: " + responseFiltered);
                    }

                    String report = String.join(
                        "\n",
                        "spec=" + SmokeExternalPluginConfiguration.SPEC_NAME,
                        "loadBalancer=" + loadBalancer.getClass().getName(),
                        "identityHeadersFilter=present",
                        "requestFilter=stripped-target-and-forged-identity",
                        "forwardedIdentity=preserved-trusted-only",
                        "responseFilter=stripped-target-only"
                    ) + "\n";
                    try {
                        Files.writeString(Path.of(reportPath), report, StandardCharsets.UTF_8);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }

                private static ServerWebExchange exchange(HttpHeaders headers, Map<String, Object> attrs) {
                    Map<String, Object> mutableAttrs = new HashMap<>(attrs);
                    ServerHttpRequest request = (ServerHttpRequest) Proxy.newProxyInstance(
                        ServerHttpRequest.class.getClassLoader(),
                        new Class<?>[] { ServerHttpRequest.class },
                        (proxy, method, args) -> "getHeaders".equals(method.getName()) ? headers : null
                    );
                    return (ServerWebExchange) Proxy.newProxyInstance(
                        ServerWebExchange.class.getClassLoader(),
                        new Class<?>[] { ServerWebExchange.class },
                        (proxy, method, args) -> switch (method.getName()) {
                            case "getRequest" -> request;
                            case "getAttributes" -> mutableAttrs;
                            case "getAttribute" -> mutableAttrs.get(args[0]);
                            default -> null;
                        }
                    );
                }
            }
            """.trimIndent() + "\n"
    }
}
