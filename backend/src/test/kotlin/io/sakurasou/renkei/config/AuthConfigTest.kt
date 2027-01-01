package io.sakurasou.renkei.config

import kotlin.test.Test
import kotlin.test.assertFailsWith

class AuthConfigTest {
    @Test
    fun rejectsMissingAndExampleCredentials() {
        assertFailsWith<IllegalArgumentException> { AuthConfig.init(" ", "test-pass") }
        for (value in listOf("", "  ", "change-me-strong-password", " CHANGE-ME-generate-with-openssl-rand-base64-32 ")) {
            assertFailsWith<IllegalArgumentException> { AuthConfig.init("admin", value) }
            assertFailsWith<IllegalArgumentException> { JwtConfig.init(value, "issuer", "audience", "realm") }
        }
    }
}
