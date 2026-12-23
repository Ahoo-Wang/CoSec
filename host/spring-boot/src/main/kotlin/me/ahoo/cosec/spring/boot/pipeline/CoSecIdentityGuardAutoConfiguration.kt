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

package me.ahoo.cosec.spring.boot.pipeline

import me.ahoo.cosec.annotations.InternalCoSecApi
import me.ahoo.cosec.gateway.CallerCacheKeyGenerator
import me.ahoo.cosec.gateway.IdentityHeadersFilter
import me.ahoo.cosec.gateway.IdentityStripFilter
import me.ahoo.cosec.runtime.Pipeline
import me.ahoo.cosec.spring.boot.StartupTask
import me.ahoo.cosec.spring.boot.StartupTaskExclusion
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.cloud.gateway.filter.factory.cache.keygenerator.CacheKeyGenerator
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.core.Ordered
import org.springframework.core.PriorityOrdered
import org.springframework.util.ClassUtils

/**
 * What holds whatever else is configured, `cosec.enabled=false` included:
 *
 * - `cosec.pipeline.mode` is bound and checked on every host, so a value that is neither `enforce` nor `gateway` fails
 *   startup instead of wiring no pipeline at all; and `gateway` on a Spring Cloud Gateway host fails startup: a gateway
 *   always decides with policies, and in `gateway` mode it would forward every request unchecked.
 * - On a gateway host, the client's `CoSec-Identity` is stripped from every request ([IdentityStripFilter]) and the
 *   routing filters send only what the pipeline forwarded ([IdentityHeadersFilter]): stripping a reserved header is
 *   never wrong, and without these a gateway with the pipeline off would pass a client's identity to every backend.
 *   Where a pipeline decides, other spellings of the headers it answers for are removed as well.
 */
@AutoConfiguration
@EnableConfigurationProperties(PipelineProperties::class)
@Import(StartupTaskExclusion::class)
internal class CoSecIdentityGuardAutoConfiguration {
    @Bean
    fun cosecPipelineModeCheck(properties: PipelineProperties): StartupTask = StartupTask.OnCreation {
        val believes = properties.mode == PipelineProperties.Mode.GATEWAY ||
            properties.caller == PipelineProperties.Caller.FORWARDED_IDENTITY
        check(!believes || !ClassUtils.isPresent(GATEWAY_GLOBAL_FILTER, null)) {
            "${PipelineProperties.MODE_KEY}=gateway or ${PipelineProperties.CALLER_KEY}=forwarded-identity on a " +
                "Spring Cloud Gateway host: a gateway decides with policies on the credentials it verifies " +
                "(enforce), and strips and forwards the identity the services behind it read."
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = ["me.ahoo.cosec.gateway.IdentityStripFilter", GATEWAY_GLOBAL_FILTER])
    class Gateway {
        @Bean
        @ConditionalOnMissingBean
        fun cosecIdentityStripFilter(): IdentityStripFilter = IdentityStripFilter()

        @Bean
        @ConditionalOnMissingBean
        fun cosecIdentityHeadersFilter(pipelines: ObjectProvider<Pipeline>): IdentityHeadersFilter {
            // The pipeline's own answer: an application's Pipeline bean need not take the header from the property.
            val read = pipelines.map { it.credentialHeaders }
            return IdentityHeadersFilter(if (read.isEmpty()) null else read.flatten().toSet())
        }

        companion object {
            /**
             * Static, as a post-processor's must be, and declared as what it is: Spring reads its order from the type before
             * it makes one.
             */
            @Bean
            @JvmStatic
            fun cosecCacheKeyGenerators(): CallerCacheKeys = CallerCacheKeys()
        }

        /**
         * Spring Cloud Gateway makes its key generator whatever the application declares, so the bean is wrapped. Among the
         * first post-processors, so that no other one has the generator made before this one is there to wrap it.
         */
        class CallerCacheKeys : BeanPostProcessor, PriorityOrdered {
            override fun getOrder(): Int = Ordered.HIGHEST_PRECEDENCE

            override fun postProcessAfterInitialization(bean: Any, beanName: String): Any =
                when (bean) {
                    is CallerCacheKeyGenerator -> bean
                    is CacheKeyGenerator -> CallerCacheKeyGenerator(bean)
                    else -> bean
                }
        }
    }
}
