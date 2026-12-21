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

dependencies {
    // What the public filters name: PipelineGatewayFilter extends webflux's ReactivePipelineBridge, takes runtime's
    // Pipeline, and the filters implement Spring Cloud Gateway's GlobalFilter. A consumer that reads the API variant
    // needs them all to compile a call.
    api(project(":webflux"))
    api(project(":runtime"))
    api("org.springframework.cloud:spring-cloud-gateway-server-webflux")
    testImplementation("org.springframework:spring-test")
    // CookieTokenPropertyTest decodes forwarded Cookie headers with the server's own decoder; managed by the Boot BOM.
    testImplementation("io.netty:netty-codec-http")
    // GatewayEdgeContractTest runs ReactiveLoadBalancerClientFilter and RequestData; managed by the Cloud BOM.
    testImplementation("org.springframework.cloud:spring-cloud-loadbalancer")
}
