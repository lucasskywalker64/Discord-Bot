package com.github.lucasskywalker64.installation;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class OAuthCallbackUrlsSecurityTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   ",
            "http://evil.example",
            "http://evil.example:8080",
            "//evil.example",
            "javascript:alert(1)",
            "https://user:pass@bot.example",
            "https://bot.example/dashboard",
            "https://bot.example?redirect=https://evil.example",
            "https://bot.example#fragment",
            "https://bot.example:0",
            "https://bot.example:99999",
            "ftp://bot.example"
    })
    void rejectsOpenRedirectAndUnsafeCallbackOrigins(String candidate) {
        assertNull(OAuthCallbackUrls.origin(candidate));
    }

    @ParameterizedTest
    @CsvSource({
            "https://bot.example, https://bot.example",
            "https://bot.example/, https://bot.example",
            "https://bot.example:8443, https://bot.example:8443",
            "http://localhost:8080, http://localhost:8080",
            "http://127.0.0.1:18080, http://127.0.0.1:18080",
            "http://[::1]:8080, http://[::1]:8080"
    })
    void acceptsHttpsAndLoopbackHttpOrigins(String input, String expected) {
        assertEquals(expected, OAuthCallbackUrls.origin(input));
    }
}
