package net.legacylauncher.user;

import org.junit.jupiter.api.Test;

import java.net.URL;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ElyAuthFlowTest {
    @Test
    void authorizationRequestUsesPkceS256() {
        assertTrue(ElyAuthFlow.OAUTH2_AUTH_REQUEST.contains("code_challenge_method=S256"));
        assertTrue(ElyAuthFlow.OAUTH2_AUTH_REQUEST.contains("offline_access"));
    }

    @Test
    void authorizationUrlUsesVerifierChallenge() throws Exception {
        AtomicReference<URL> openedUrl = new AtomicReference<>();
        TestAuthFlow flow = new TestAuthFlow();
        flow.registerBrowser(url -> {
            openedUrl.set(url);
            return true;
        });

        ElyAuthCode code = flow.call();

        assertTrue(openedUrl.get().getQuery().contains("code_challenge=" + ElyAuthFlow.generateCodeChallenge(code.codeVerifier)));
        assertTrue(openedUrl.get().getQuery().contains("code_challenge_method=S256"));
        assertTrue(openedUrl.get().getQuery().contains("offline_access"));
        assertEquals(43, code.codeVerifier.length());
        assertEquals(43, queryParameter(openedUrl.get(), "state").length());
        assertFalse(queryParameter(openedUrl.get(), "state").equals(code.codeVerifier));
        assertEquals("http://127.0.0.1:12345/callback", java.net.URLDecoder.decode(queryParameter(openedUrl.get(), "redirect_uri"), "UTF-8"));
        assertFalse(code.toString().contains(code.codeVerifier));
        assertFalse(code.toString().contains(code.code));
    }

    @Test
    void s256ChallengeMatchesRfc7636Vector() {
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
                ElyAuthFlow.generateCodeChallenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"));
    }

    @Test
    void authorizationCodeExchangeUsesVerifierWithoutClientSecret() {
        assertEquals("grant_type=authorization_code&client_id=legacylauncher&code=auth+code&code_verifier=verifier+value&redirect_uri=http%3A%2F%2F127.0.0.1%3A12345%2Fcallback",
                ElyAuthCode.buildTokenExchangeRequest("auth code", "verifier value", "http://127.0.0.1:12345/callback"));
    }

    @Test
    void refreshRequestSupportsLegacySavedTokenWithoutClientSecret() {
        assertEquals("grant_type=refresh_token&client_id=legacylauncher&refresh_token=legacy+refresh+token",
                ElyUserValidator.buildTokenRefreshRequest("legacy refresh token"));
    }

    @Test
    void callbackRejectsInvalidStateAndOAuthErrors() {
        assertThrows(IllegalArgumentException.class,
                () -> PrimaryElyAuthFlow.validateState(Collections.singletonMap("state", "wrong"), "expected"));
        PrimaryElyAuthFlow.validateState(Collections.singletonMap("state", "expected"), "expected");
        Map<String, String> errorResponse = new HashMap<>();
        errorResponse.put("state", "expected");
        errorResponse.put("error", "access_denied");
        assertThrows(ElyAuthStrategyException.class,
                () -> PrimaryElyAuthFlow.validateAuthorizationResponse(errorResponse, "expected"));
    }

    @Test
    void cancellationBeforeServerStartupIsSafe() {
        new PrimaryElyAuthFlow().onCancelled();
    }

    @Test
    void watchdogTimeoutIsReported() throws Exception {
        PrimaryElyAuthFlow flow = new PrimaryElyAuthFlow();
        PrimaryElyAuthFlow.URIWatchdog watchdog = flow.createWatchdog("expected-state");

        try {
            assertThrows(ElyAuthStrategyException.class, () -> watchdog.waitForCode(1));
        } finally {
            watchdog.interrupt();
            watchdog.join(1000);
        }
        assertFalse(watchdog.isAlive());
    }

    @Test
    void watchdogStopsWhenInterrupted() throws Exception {
        PrimaryElyAuthFlow.URIWatchdog watchdog = new PrimaryElyAuthFlow().createWatchdog("expected-state");

        watchdog.interrupt();
        watchdog.join(1000);

        assertFalse(watchdog.isAlive());
    }

    private static class TestAuthFlow extends ElyAuthFlow<ElyAuthFlowListener> {
        @Override
        protected ElyAuthCode fetchCode() throws InterruptedException {
            String redirectUri = "http://127.0.0.1:12345/callback";
            openBrowser(redirectUri, generateState());
            return new ElyAuthCode("authorization-code", redirectUri, getCodeVerifier());
        }

        @Override
        protected void onCancelled() {
        }
    }

    private static String queryParameter(URL url, String key) {
        for (String part : url.getQuery().split("&")) {
            if (part.startsWith(key + "=")) {
                return part.substring(key.length() + 1);
            }
        }
        throw new AssertionError("Missing query parameter: " + key);
    }
}
