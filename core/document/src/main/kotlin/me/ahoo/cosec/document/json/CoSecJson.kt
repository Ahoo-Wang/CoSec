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

package me.ahoo.cosec.document.json

import me.ahoo.cosec.annotations.InternalCoSecApi
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.jsonMapper

/**
 * The one JSON mapper of CoSec: Kotlin support and the modules on the classpath, among them [CoSecModule]. Every
 * stored format (snapshot documents, control records, shadow reports, memberships, API keys, revocations, audit
 * records) is written and read with it, so one configuration decides their bytes. It builds the mapper and nothing else
 * (RFC 0011 D3, §5).
 *
 * Every read refuses an object with a duplicate key (`DOC-5`, RC1-44): `{"roles":["viewer"],…,"roles":null}` would
 * otherwise read as its last value, an API key without its cap, whichever value the writer meant. Trailing tokens after
 * the root JSON value are refused as well.
 */
@InternalCoSecApi
object CoSecJson {
    val mapper: JsonMapper = jsonMapper {
        findAndAddModules()
        enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    }
}
