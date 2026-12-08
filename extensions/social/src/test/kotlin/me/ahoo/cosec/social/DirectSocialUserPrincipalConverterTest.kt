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

package me.ahoo.cosec.social

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

internal class DirectSocialUserPrincipalConverterTest {

    @Test
    fun convert() = runTest {
        val authUser = SocialUser(id = "id", username = "username", provider = "provider")
        DirectSocialUserPrincipalConverter(null).convert("clientId", authUser).id.assert().isEqualTo("id@clientId")
    }

    /**
     * RC1-25: only the provider registration and the provider's user id become (signed) attributes; profile fields the
     * user edits, the raw user info and names CoSec sets for other credentials never do, and the input is left alone.
     */
    @Test
    fun onlyProviderOwnedFieldsBecomeAttributes() = runTest {
        val rawInfo = mutableMapOf<String, Any>(
            "login" to "octocat",
            "company" to "Acme",
            "bio" to "admin",
            "apiKeyId" to "k1",
            SocialUserPrincipalConverter.OAUTH_USER_ID to "forged",
        )
        val authUser = SocialUser(
            id = "583231",
            username = "octocat",
            nickname = "The Octocat",
            email = "octocat@example.com",
            rawInfo = rawInfo,
            provider = "github",
        )
        val subject = DirectSocialUserPrincipalConverter(null).convert("github", authUser)
        subject.attributes.assert().isEqualTo(
            mapOf(
                SocialUserPrincipalConverter.OAUTH_PROVIDER to "github",
                SocialUserPrincipalConverter.OAUTH_USER_ID to "583231",
            )
        )
        subject.roles.assert().isEmpty()
        subject.policies.assert().isEmpty()
        rawInfo.keys.assert().doesNotContain(SocialUserPrincipalConverter.OAUTH_PROVIDER)
    }

    @Test
    fun rejectsAmbiguousProviderNamesAndReservedUserIds() = runTest {
        val converter = DirectSocialUserPrincipalConverter(null)
        val normalUser = SocialUser(id = "alice", username = "alice", provider = "corp@oidc")

        assertThrows<SocialAuthenticationException> { converter.convert("corp@oidc", normalUser) }
        assertThrows<SocialAuthenticationException> { converter.convert("", normalUser) }

        for (reserved in listOf("", "(0)", "(platform)", "(")) {
            val user = SocialUser(id = reserved, username = "u", provider = "github")
            assertThrows<SocialAuthenticationException> { converter.convert("github", user) }
        }

        // User IDs containing '@' or non-leading '(' remain unambiguous once provider cannot contain '@'.
        val emailUser = SocialUser(id = "alice@corp", username = "alice", provider = "oidc")
        converter.convert("oidc", emailUser).id.assert().isEqualTo("alice@corp@oidc")
        val parenUser = SocialUser(id = "a(b)", username = "ab", provider = "github")
        converter.convert("github", parenUser).id.assert().isEqualTo("a(b)@github")
    }
}
