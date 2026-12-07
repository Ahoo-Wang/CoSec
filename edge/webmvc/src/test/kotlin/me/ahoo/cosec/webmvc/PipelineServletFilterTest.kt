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

package me.ahoo.cosec.webmvc

import jakarta.servlet.AsyncContext
import jakarta.servlet.AsyncEvent
import jakarta.servlet.AsyncListener
import jakarta.servlet.http.HttpServletRequest
import me.ahoo.cosec.annotations.ExperimentalCoSecApi
import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.api.context.SecurityContext
import me.ahoo.cosec.engine.CompiledDocument
import me.ahoo.cosec.engine.Engine
import me.ahoo.cosec.engine.EngineRequest
import me.ahoo.cosec.engine.Evaluation
import me.ahoo.cosec.engine.SnapshotView
import me.ahoo.cosec.engine.TraceLevel
import me.ahoo.cosec.model.AppId
import me.ahoo.cosec.model.BindingId
import me.ahoo.cosec.model.PolicyId
import me.ahoo.cosec.model.decision.BindingRef
import me.ahoo.cosec.model.decision.Decision
import me.ahoo.cosec.model.decision.DocumentKind
import me.ahoo.cosec.model.decision.StatementRef
import me.ahoo.cosec.model.scope.HostScope
import me.ahoo.cosec.runtime.AuthorizationChecker
import me.ahoo.cosec.runtime.Pipeline
import me.ahoo.cosec.runtime.snapshot.SnapshotViews
import me.ahoo.cosec.runtime.snapshot.SuspendingSnapshotSource
import me.ahoo.cosec.runtime.snapshot.ViewKey
import me.ahoo.cosec.spi.authn.Authenticator
import me.ahoo.cosec.spi.authn.AuthnResult
import me.ahoo.cosec.webmvc.ServletRequests.securityContextOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockAsyncContext
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import java.util.Collections
import java.util.concurrent.CompletableFuture

/** The servlet bridge (RFC 0006 §7.3): writes the outcome it is given and always clears the holder. */
class PipelineServletFilterTest {
    private object Views : SnapshotViews {
        override fun peek(key: ViewKey): SnapshotView = SnapshotView(
            CompiledDocument.platform(emptyList(), emptyList()),
            key.app?.let { CompiledDocument.app(it, emptyList(), emptyList()) },
            key.tenant?.let { CompiledDocument.tenant(it, emptyList(), emptyList()) },
        )

        override fun load(key: ViewKey): CompletableFuture<SnapshotView> = CompletableFuture.completedFuture(peek(key))
    }

    private val permit = Decision.Permit(
        StatementRef.Policy(PolicyId("p"), 0, "s", BindingRef.Bound(BindingId("g"), DocumentKind.PLATFORM))
    )

    private fun pipeline(decision: Decision) = Pipeline.builder(
        Authenticator { AuthnResult.Anonymous },
        SuspendingSnapshotSource(Views),
    )
        .engine(object : Engine {
            override fun evaluate(request: EngineRequest, snapshot: SnapshotView, trace: TraceLevel) =
                Evaluation(decision, null)
        })
        .build()

    @Test
    fun aPermitProceedsBoundToTheHolderUntilTheRequestCompletes() {
        val pipeline = pipeline(permit)
        val request = MockHttpServletRequest("GET", "/orders")
        val response = MockHttpServletResponse()
        var bound: SecurityContext? = null
        var fromRequest: SecurityContext? = null
        var answers: List<Boolean>? = null
        PipelineServletFilter(pipeline, host = HostScope(AppId("order"))).doFilter(request, response) { req, _ ->
            bound = CoSecSecurityContextHolder.requireSecurityContext()
            fromRequest = (req as MockHttpServletRequest).securityContextOrNull()
            val checker = AuthorizationChecker(pipeline)
            answers = listOf(
                checker.checkBlocking(bound!!, "http:GET", "/orders/1"),
                checker.checkBlocking(bound!!, "GET", "/orders/1"),
            )
        }
        bound!!.scope.appId.assert().isEqualTo("order")
        fromRequest.assert().isSameAs(bound)
        CoSecSecurityContextHolder.securityContextOrNull().assert().isNull()
        response.getHeader("CoSec-Request-Id").assert().isNotNull()
        answers.assert().isEqualTo(listOf(true, false))
        // PIP-26: the request has completed, and a check of its context is denied.
        AuthorizationChecker(pipeline).checkBlocking(bound!!, "http:GET", "/orders/1").assert().isFalse()
        // Never on a non-blocking thread: there it would stall an event loop.
        val context = bound!!
        val onEventLoop = java.util.concurrent.CompletableFuture<Throwable?>()
        reactor.core.scheduler.Schedulers.parallel().schedule {
            onEventLoop.complete(
                runCatching {
                    AuthorizationChecker(
                        pipeline
                    ).checkBlocking(context, "http:GET", "/o")
                }.exceptionOrNull()
            )
        }
        onEventLoop.get().assert().isInstanceOf(IllegalStateException::class.java)
    }

    /**
     * `PIP-26`: an async request (`DeferredResult`, `StreamingResponseBody`, a `suspend` handler) is in progress until
     * the container reports it complete, after the filter has returned; then a check of it is denied. So is one after a
     * timeout or an error, and a new async cycle keeps it listening.
     */
    @Test
    fun anAsyncRequestEndsWhenItCompletesNotWhenTheFilterReturns() {
        val pipeline = pipeline(permit)
        val checker = AuthorizationChecker(pipeline)
        for (end in listOf("complete", "timeout", "error", "restarted")) {
            val request = MockHttpServletRequest("GET", "/orders").apply { isAsyncSupported = true }
            var bound: SecurityContext? = null
            PipelineServletFilter(pipeline).doFilter(request, MockHttpServletResponse()) { req, _ ->
                bound = (req as HttpServletRequest).securityContextOrNull()
                req.startAsync()
            }
            checker.checkBlocking(bound!!, "http:GET", "/orders/1").assert().isTrue()
            val async = request.asyncContext as MockAsyncContext
            val event = AsyncEvent(async)
            when (end) {
                "complete" -> async.complete()
                "timeout" -> async.listeners.forEach { it.onTimeout(event) }
                "error" -> async.listeners.forEach { it.onError(event) }
                "restarted" -> {
                    val listeners = async.listeners.toList()
                    async.listeners.clear()
                    listeners.forEach { it.onStartAsync(event) }
                    checker.checkBlocking(bound!!, "http:GET", "/orders/1").assert().isTrue()
                    async.complete()
                }
            }
            checker.checkBlocking(bound!!, "http:GET", "/orders/1").assert().isFalse()
        }
    }

    /**
     * `PIP-26`: if an async handler finishes before the filter registers its `AsyncListener`, the container throws
     * `IllegalStateException` from `addListener`; the bridge still ends the request's security and lets neither a
     * normal return nor a handler error be masked.
     */
    @Test
    fun anAsyncRequestThatAlreadyCompletedStillEndsItsSecurity() {
        val pipeline = pipeline(permit)
        val checker = AuthorizationChecker(pipeline)

        fun completedAsyncRequest(): MockHttpServletRequest = object : MockHttpServletRequest("GET", "/orders") {
            init {
                isAsyncSupported = true
            }

            override fun getAsyncContext(): AsyncContext = object : MockAsyncContext(this, MockHttpServletResponse()) {
                override fun addListener(listener: AsyncListener) {
                    throw IllegalStateException("async already completed")
                }
            }
        }

        val normal = completedAsyncRequest()
        var boundNormal: SecurityContext? = null
        PipelineServletFilter(pipeline).doFilter(normal, MockHttpServletResponse()) { req, _ ->
            boundNormal = (req as HttpServletRequest).securityContextOrNull()
            req.startAsync()
        }
        checker.checkBlocking(boundNormal!!, "http:GET", "/orders/1").assert().isFalse()

        val failing = completedAsyncRequest()
        var boundFailing: SecurityContext? = null
        assertThrownBy<IllegalArgumentException> {
            PipelineServletFilter(pipeline).doFilter(failing, MockHttpServletResponse()) { req, _ ->
                boundFailing = (req as HttpServletRequest).securityContextOrNull()
                req.startAsync()
                throw IllegalArgumentException("handler failed")
            }
        }.hasMessageContaining("handler failed")
        checker.checkBlocking(boundFailing!!, "http:GET", "/orders/1").assert().isFalse()
    }

    /** IDN-9, RC1-18: the handler of an enforcing host never sees a `CoSec-Identity` a client sent. */
    @Test
    fun aPermitHandsOnNoClientIdentity() {
        val request = MockHttpServletRequest("GET", "/orders")
        request.addHeader("CoSec-Identity", "forged")
        request.addHeader("X-Other", "kept")
        var handed: HttpServletRequest? = null
        PipelineServletFilter(pipeline(permit)).doFilter(request, MockHttpServletResponse()) { req, _ ->
            handed = req as HttpServletRequest
        }
        val seen = handed!!
        seen.getHeader("cosec-identity").assert().isNull()
        Collections.list(seen.getHeaders("CoSec-Identity")).assert().isEmpty()
        Collections.list(seen.headerNames).map { it.lowercase() }.assert().contains("x-other")
            .doesNotContain("cosec-identity")
        seen.getHeader("X-Other").assert().isEqualTo("kept")
        seen.getIntHeader("CoSec-Identity").assert().isEqualTo(-1)
        seen.getDateHeader("CoSec-Identity").assert().isEqualTo(-1)
        seen.securityContextOrNull().assert().isNotNull()
        // Without one, the request is handed on as it came: nothing to wrap.
        val plain = MockHttpServletRequest("GET", "/orders")
        PipelineServletFilter(pipeline(permit)).doFilter(plain, MockHttpServletResponse()) { req, _ ->
            handed = req as HttpServletRequest
        }
        handed.assert().isSameAs(plain)
    }

    /** What the wrapper answers for a header the gate sets, which no gate of CoSec does on a servlet host today. */
    @Test
    fun aForwardedValueReplacesTheClients() {
        val request = MockHttpServletRequest("GET", "/orders")
        request.addHeader("X-Set", "client")
        request.addHeader("X-Number", "1")
        val wrapped = PermittedServletRequest.of(
            request,
            mapOf("x-set" to "gate", "X-Number" to "2", "X-New" to "n"),
            null
        )
        wrapped.getHeader("X-Set").assert().isEqualTo("gate")
        Collections.list(wrapped.getHeaders("X-Set")).assert().containsExactly("gate")
        wrapped.getIntHeader("x-number").assert().isEqualTo(2)
        wrapped.getHeader("X-New").assert().isEqualTo("n")
        Collections.list(wrapped.headerNames).map { it.lowercase() }.sorted().assert()
            .containsExactly("x-new", "x-number", "x-set")
        assertThrownBy<IllegalArgumentException> { wrapped.getDateHeader("X-Set") }
        wrapped.getHeader("X-Absent").assert().isNull()
    }

    @Test
    fun aDenyWritesTheEncodedProblemAndStops() {
        val response = MockHttpServletResponse()
        var called = false
        PipelineServletFilter(pipeline(Decision.Deny(null)))
            .doFilter(MockHttpServletRequest("GET", "/orders?a=1"), response) { _, _ -> called = true }
        called.assert().isFalse()
        response.status.assert().isEqualTo(401)
        response.contentType.assert().isEqualTo("application/problem+json")
        response.contentAsString.assert().contains("\"code\":\"UNAUTHORIZED\"")
    }
}
