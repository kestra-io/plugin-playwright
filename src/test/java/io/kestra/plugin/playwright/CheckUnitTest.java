package io.kestra.plugin.playwright;

import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.TimeoutError;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.property.Property;
import org.junit.jupiter.api.Test;

import java.net.Proxy.Type;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CheckUnitTest {
    @Test
    void shouldAllowEmptyAndWhitespaceActionContent() {
        for (var content : List.of("", "   ")) {
            var actions = List.of(
                Check.Action.builder().action(Check.ActionType.FILL).selector("#input").value(content).build(),
                Check.Action.builder().action(Check.ActionType.ASSERT_TEXT).selector("#result").text(content).build(),
                Check.Action.builder().action(Check.ActionType.ASSERT_TITLE).title(content).build()
            );

            assertDoesNotThrow(() -> Check.validateActions(actions, null));
        }
    }

    @Test
    void shouldRejectMissingContentAndBlankActionTargets() {
        var invalidActions = List.of(
            Check.Action.builder().action(Check.ActionType.FILL).selector("#input").build(),
            Check.Action.builder().action(Check.ActionType.ASSERT_TEXT).selector("#result").build(),
            Check.Action.builder().action(Check.ActionType.ASSERT_TITLE).build(),
            Check.Action.builder().action(Check.ActionType.CLICK).selector(" ").build(),
            Check.Action.builder().action(Check.ActionType.NAVIGATE).url("").build(),
            Check.Action.builder().action(Check.ActionType.ASSERT_URL).url("").build(),
            Check.Action.builder().action(Check.ActionType.SCREENSHOT).name("").build(),
            Check.Action.builder().action(Check.ActionType.PRESS).selector("#input").key("").build()
        );

        for (var action : invalidActions) {
            var exception = assertThrows(IllegalArgumentException.class,
                () -> Check.validateActions(List.of(action), null));
            assertThat(exception.getMessage(), containsString("is required"));
        }
    }

    @Test
    void shouldSummarizeFailuresWithoutExposingSdkMessages() {
        var secretUrl = "ws://user:private-password@example.com/?token=private-token";
        var reasons = Map.of(
            "getaddrinfo ENOTFOUND " + secretUrl, "DNS resolution failed",
            "getaddrinfo EAI_AGAIN " + secretUrl, "DNS resolution failed",
            "connect ECONNREFUSED " + secretUrl, "connection refused",
            "connect ETIMEDOUT " + secretUrl, "operation timed out",
            "Playwright version mismatch at " + secretUrl, "Playwright client/server version mismatch"
        );
        for (var entry : reasons.entrySet()) {
            var summary = Check.shortMessage(new RuntimeException(entry.getKey()));

            assertThat(summary, is("RuntimeException: " + entry.getValue()));
        }
        assertThat(Check.shortMessage(new RuntimeException("Filled value 'private-value'")), is("RuntimeException"));
        assertThat(Check.shortMessage(new RuntimeException()), is("RuntimeException"));
        assertThat(Check.shortMessage(new RuntimeException("Private endpoint", new UnknownHostException(secretUrl))),
            is("UnknownHostException: DNS resolution failed"));
        assertThat(Check.shortMessage(new TimeoutError("Private filled value")),
            is("TimeoutError: operation timed out"));
    }

    @Test
    void shouldResolveRelativeNavigationUrls() {
        assertThat(Check.resolveUrl("/login", "https://example.com/app/"), is("https://example.com/login"));
        assertThat(Check.resolveUrl("next", "https://example.com/app/"), is("https://example.com/app/next"));
        assertThat(Check.resolveUrl("data:text/html,hello", null), is("data:text/html,hello"));
    }

    @Test
    void shouldRejectRelativeUrlWithoutBaseUrl() {
        var exception = assertThrows(IllegalArgumentException.class, () -> Check.resolveUrl("/login", null));

        assertThat(exception.getMessage(), containsString("baseUrl is required"));
    }

    @Test
    void shouldRejectUnsafeNavigationSchemesAndNameInvalidUrls() {
        assertThat(assertThrows(IllegalArgumentException.class, () -> Check.resolveUrl("file:///etc/passwd", null)).getMessage(),
            containsString("http, https, or data"));
        assertThat(assertThrows(IllegalArgumentException.class, () -> Check.resolveUrl("http://bad host", null)).getMessage(),
            containsString("url for NAVIGATE must be a valid HTTP or HTTPS URL"));
        assertThrows(IllegalArgumentException.class, () -> Check.resolveUrl("ja\nvascript:alert(1)", "https://example.com/"));
        assertThrows(IllegalArgumentException.class, () -> Check.resolveUrl("  javascript:alert(1)", "https://example.com/"));
    }

    @Test
    void shouldAcceptBrowserUrlsWithBracketsSpacesAndUnicode() {
        assertThat(Check.resolveUrl("https://example.com/?filter[status]=open", null),
            is("https://example.com/?filter%5Bstatus%5D=open"));
        assertThat(Check.resolveUrl("/search?q=a b", "https://example.com/app/"),
            is("https://example.com/search?q=a%20b"));
        assertThat(Check.resolveUrl("https://example.com/café?value={a|b}", null),
            is("https://example.com/café?value=%7Ba%7Cb%7D"));
        assertThat(Check.resolveUrl("?q=a b", "https://example.com/app/page?old=1#old"),
            is("https://example.com/app/page?q=a%20b"));
        assertThat(Check.resolveUrl("http://[::1]:3000/a?b=1", null), is("http://[::1]:3000/a?b=1"));
        assertThat(Check.resolveUrl("login", "https://example.com"), is("https://example.com/login"));
    }

    @Test
    void shouldRedactSensitivePartsOfUrls() {
        assertThat(Check.safeUrl("https://user:password@example.com/path?code=secret#fragment"), is("https://example.com/path"));
        assertThat(Check.safeUrl("/login?token=secret#fragment"), is("/login"));
        assertThat(Check.safeUrl("data:text/html,secret"), is("data:<redacted>"));
    }

    @Test
    void shouldExcludeFillValuesFromGeneratedStrings() {
        var action = Check.Action.builder()
            .action(Check.ActionType.FILL)
            .selector("#password")
            .value("highly-sensitive-value")
            .build();
        var task = Check.builder()
            .id("secret-check")
            .type(Check.class.getName())
            .actions(Property.ofValue(List.of(action)))
            .build();

        assertThat(action.toString(), not(containsString("highly-sensitive-value")));
        assertThat(task.toString(), not(containsString("highly-sensitive-value")));
    }

    @Test
    void shouldMatchPlaywrightClientVersionOnClasspath() {
        assertThat(Check.PLAYWRIGHT_VERSION, is(Playwright.class.getPackage().getImplementationVersion()));
    }

    @Test
    void shouldRejectUnsafeScreenshotNames() {
        for (var name : List.of(".", "..", "../capture.png", "folder/capture.png", "folder\\capture.png")) {
            assertThrows(IllegalArgumentException.class, () -> Check.screenshotName(name));
        }
        assertThat(Check.screenshotName("capture.png"), is("capture.png"));
        assertThat(Check.screenshotName("a..png"), is("a..png"));
    }

    @Test
    void shouldKeepTaskTimeoutSeparateFromActionTimeout() {
        var task = Check.builder()
            .id("timeout-check")
            .type(Check.class.getName())
            .actions(Property.ofValue(List.of(Check.Action.builder().action(Check.ActionType.ASSERT_TITLE).title("Ready").build())))
            .build();

        assertThat(task.getTimeout(), nullValue());
        assertThat(task.getActionTimeout(), is(Property.ofValue(Check.DEFAULT_ACTION_TIMEOUT)));

        var boundedTask = Check.builder()
            .id("bounded-check")
            .type(Check.class.getName())
            .timeout(Property.ofValue(Duration.ofMinutes(5)))
            .actionTimeout(Property.ofValue(Duration.ofSeconds(2)))
            .build();

        assertThat(boundedTask.getTimeout(), is(Property.ofValue(Duration.ofMinutes(5))));
        assertThat(boundedTask.getActionTimeout(), is(Property.ofValue(Duration.ofSeconds(2))));
    }

    @Test
    void shouldRequireWebSocketServerUrlWithoutEchoingCredentials() {
        assertThat(Check.validateServerUrl("ws://localhost:3000/"), is("ws://localhost:3000/"));
        assertThat(Check.validateServerUrl("wss://example.com/playwright"), is("wss://example.com/playwright"));
        for (var url : List.of("http://example.com/", "file:///tmp/socket", "ws://user:secret@bad host/")) {
            var exception = assertThrows(IllegalArgumentException.class, () -> Check.validateServerUrl(url));
            assertThat(exception.getMessage(), containsString("ws:// or wss://"));
            assertThat(exception.getMessage(), not(containsString("secret")));
        }
    }

    @Test
    void shouldMapHttpProxyWithAndWithoutCredentials() {
        var anonymous = Check.playwrightProxy(Type.HTTP, "proxy.example.com", 3128, null, null).orElseThrow();
        assertThat(anonymous.server, is("http://proxy.example.com:3128"));
        assertThat(anonymous.username, nullValue());
        assertThat(anonymous.password, nullValue());

        var authenticated = Check.playwrightProxy(Type.HTTP, "proxy.example.com", 3128, "user", "p@ss").orElseThrow();
        assertThat(authenticated.server, is("http://proxy.example.com:3128"));
        assertThat(authenticated.username, is("user"));
        assertThat(authenticated.password, is("p@ss"));
    }

    @Test
    void shouldMapSocksProxy() {
        var proxy = Check.playwrightProxy(Type.SOCKS, "127.0.0.1", 1080, null, null).orElseThrow();
        assertThat(proxy.server, is("socks5://127.0.0.1:1080"));
    }

    @Test
    void shouldReturnNoProxyForDirectWithoutSettings() {
        assertThat(Check.playwrightProxy(Type.DIRECT, null, null, null, null).isPresent(), is(false));
    }

    @Test
    void shouldRejectDirectProxyWithSettings() {
        var calls = List.<Runnable>of(
            () -> Check.playwrightProxy(Type.DIRECT, "proxy.example.com", 3128, null, null),
            () -> Check.playwrightProxy(Type.DIRECT, null, null, "user", "s3cr3t-pass"),
            () -> Check.playwrightProxy(Type.DIRECT, null, null, null, "s3cr3t-pass")
        );

        for (var call : calls) {
            var exception = assertThrows(IllegalArgumentException.class, call::run);
            assertThat(exception.getMessage(), is(Check.DIRECT_WITH_SETTINGS));
            assertThat(exception.getMessage(), not(containsString("s3cr3t-pass")));
        }
    }

    @Test
    void shouldBracketIpv6ProxyAddress() {
        assertThat(Check.playwrightProxy(Type.HTTP, "2001:db8::1", 8080, null, null).orElseThrow().server,
            is("http://[2001:db8::1]:8080"));
        assertThat(Check.playwrightProxy(Type.HTTP, "[2001:db8::1]", 8080, null, null).orElseThrow().server,
            is("http://[2001:db8::1]:8080"));
    }

    @Test
    void shouldRejectMalformedIpv6ProxyAddresses() {
        for (var address : List.of("1.2.3.4:80:", "[]", "[1.2.3.4]", "fe80::1%eth0", "[fe80::1%eth0]", "::g")) {
            assertThrows(IllegalArgumentException.class,
                () -> Check.playwrightProxy(Type.HTTP, address, 8080, null, null), address);
        }
        var zone = assertThrows(IllegalArgumentException.class,
            () -> Check.playwrightProxy(Type.HTTP, "fe80::1%eth0", 8080, null, null));
        assertThat(zone.getMessage(), containsString("zone id"));
    }

    @Test
    void shouldReportEveryTraceRiskWhenSeveralApply() {
        assertThat(Check.traceRisks(false, false).isEmpty(), is(true));
        assertThat(Check.skippedReason(Check.traceRisks(true, false)), is("FILL or PRESS runs"));
        assertThat(Check.skippedReason(Check.traceRisks(false, true)), is("runs with proxy credentials"));
        assertThat(Check.skippedReason(Check.traceRisks(true, true)),
            is("FILL or PRESS runs and runs with proxy credentials"));
        assertThat(Check.traceRisks(true, true).size(), is(2));
    }

    @Test
    void shouldRejectInvalidProxyWithoutExposingCredentials() {
        var invalid = Map.<String, Runnable>of(
            "proxy.address", () -> Check.playwrightProxy(Type.HTTP, " ", 3128, null, null),
            "proxy.address must be a host name or IP address without scheme", () -> Check.playwrightProxy(Type.HTTP, "http://proxy.example.com", 3128, null, null),
            "without path or credentials", () -> Check.playwrightProxy(Type.HTTP, "proxy.example.com/path", 3128, null, null),
            "set the port with proxy.port", () -> Check.playwrightProxy(Type.HTTP, "proxy.example.com:3128", 3128, null, null),
            "proxy.port", () -> Check.playwrightProxy(Type.HTTP, "proxy.example.com", null, null, null),
            "proxy.port is required and must be between 1 and 65535", () -> Check.playwrightProxy(Type.HTTP, "proxy.example.com", 0, null, null),
            "must be set together", () -> Check.playwrightProxy(Type.HTTP, "proxy.example.com", 3128, "user", null),
            "only for HTTP proxies", () -> Check.playwrightProxy(Type.SOCKS, "proxy.example.com", 1080, "user", "s3cr3t-pass")
        );

        invalid.forEach((expected, call) -> {
            var exception = assertThrows(IllegalArgumentException.class, call::run);
            assertThat(exception.getMessage(), containsString(expected));
            assertThat(exception.getMessage(), not(containsString("s3cr3t-pass")));
        });
        assertThrows(IllegalArgumentException.class,
            () -> Check.playwrightProxy(Type.HTTP, "proxy.example.com", 65536, null, null));
    }

    @Test
    void shouldNotExposeProxyPasswordInToString() {
        var task = Check.builder()
            .proxy(ProxyConfiguration.builder()
                .address(Property.ofValue("proxy.example.com"))
                .password(Property.ofValue("s3cr3t-pass"))
                .build())
            .build();

        assertThat(task.toString(), not(containsString("s3cr3t-pass")));
    }
}
