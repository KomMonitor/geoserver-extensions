/* SPDX-License-Identifier: GPL-2.0-or-later */
package org.kommonitor.geoserver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionEvent;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.geoserver.security.oauth2.login.GeoServerOAuth2LoginAuthenticationFilterBuilder;
import org.geoserver.security.oauth2.login.OAuth2ClientRegistrationRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientProvider;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientProviderBuilder;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.endpoint.OAuth2AccessTokenResponseClient;
import org.springframework.security.oauth2.client.endpoint.OAuth2RefreshTokenGrantRequest;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.security.oauth2.core.endpoint.OAuth2AccessTokenResponse;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.web.authentication.logout.LogoutSuccessHandler;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;

@ExtendWith(MockitoExtension.class)
class BrowserBridgeTest {
    private static final String REGISTRATION_ID = "browser";

    @Mock
    private OAuth2AccessTokenResponseClient<OAuth2RefreshTokenGrantRequest> endpoint;

    private final ClientRegistration registration = ClientRegistration.withRegistrationId(REGISTRATION_ID)
            .clientId("test-client")
            .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
            .redirectUri("https://client.example.test/login")
            .authorizationUri("https://issuer.example.test/authorize")
            .tokenUri("https://issuer.example.test/token")
            .build();

    private final OAuth2AuthenticationToken reader = authentication("reader");

    private BrowserBridge bridge;

    private GeoServerOAuth2LoginAuthenticationFilterBuilder builder;

    private OAuth2AuthorizedClientService clients;

    @BeforeEach
    void setUp() {
        OAuth2AuthorizedClientProvider provider = OAuth2AuthorizedClientProviderBuilder.builder()
                .refreshToken(refresh -> refresh.accessTokenResponseClient(endpoint))
                .build();
        OAuth2ClientRegistrationRegistry registry = new OAuth2ClientRegistrationRegistry();
        registry.replaceFilterRegistrations("browser-filter", List.of(registration));
        bridge = new BrowserBridge(registry, provider);
        builder = new GeoServerOAuth2LoginAuthenticationFilterBuilder();
        builder.setLogoutSuccessHandler((request, response, authentication) -> {});
        bridge.accept(builder);
        clients = builder.getAuthorizedClientService();
    }

    @ParameterizedTest
    @ValueSource(longs = {-5, 15})
    void expiredOrNearlyExpiredAccessTokenIsRefreshedBySpring(long secondsUntilExpiry) {
        OAuth2AuthorizedClient original = client(reader, secondsUntilExpiry, true);
        clients.saveAuthorizedClient(original, reader);
        when(endpoint.getTokenResponse(any())).thenReturn(refreshedToken());

        assertEquals("renewed", BrowserBridge.token(reader));
        assertEquals("renewed", BrowserBridge.token(reader));
        ArgumentCaptor<OAuth2RefreshTokenGrantRequest> request =
                ArgumentCaptor.forClass(OAuth2RefreshTokenGrantRequest.class);
        verify(endpoint).getTokenResponse(request.capture());
        assertSame(original.getRefreshToken(), request.getValue().getRefreshToken());
        OAuth2AuthorizedClient stored = clients.loadAuthorizedClient(REGISTRATION_ID, reader.getName());
        assertEquals("renewed", stored.getAccessToken().getTokenValue());
    }

    @Test
    void concurrentRequestsShareOneRefreshAndBothReceiveTheRotatedToken() throws Exception {
        CountDownLatch refreshing = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        clients.saveAuthorizedClient(client(reader, -5, true), reader);
        when(endpoint.getTokenResponse(any())).thenAnswer(call -> {
            refreshing.countDown();
            assertTrue(finish.await(10, TimeUnit.SECONDS));
            return refreshedToken();
        });
        FutureTask<String> first = new FutureTask<>(() -> BrowserBridge.token(reader));
        FutureTask<String> second = new FutureTask<>(() -> BrowserBridge.token(reader));
        Thread leader = new Thread(first);
        Thread follower = new Thread(second);
        leader.start();
        try {
            assertTrue(refreshing.await(5, TimeUnit.SECONDS));
            follower.start();
            assertTrue(waitsFor(follower, leader));
            OAuth2AuthenticationToken other = authentication("other");
            clients.saveAuthorizedClient(client(other, 300, true), other);
            assertEquals("original", BrowserBridge.token(other));
        } finally {
            finish.countDown();
        }
        assertEquals("renewed", first.get(5, TimeUnit.SECONDS));
        assertEquals("renewed", second.get(5, TimeUnit.SECONDS));
        verify(endpoint).getTokenResponse(any());
    }

    private static boolean waitsFor(Thread follower, Thread leader) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            ThreadInfo state = ManagementFactory.getThreadMXBean().getThreadInfo(follower.getId());
            if (state != null && state.getLockOwnerId() == leader.getId()) {
                return true;
            }
            Thread.sleep(5);
        }
        return false;
    }

    @Test
    void refreshFailureReturnsNoTokenAndInvalidGrantRemovesTheClient() {
        clients.saveAuthorizedClient(client(reader, -5, true), reader);
        when(endpoint.getTokenResponse(any()))
                .thenThrow(new OAuth2AuthorizationException(new OAuth2Error(OAuth2ErrorCodes.INVALID_GRANT)));

        assertNull(BrowserBridge.token(reader));
        assertNull(clients.loadAuthorizedClient(REGISTRATION_ID, reader.getName()));
    }

    @Test
    void expiredClientWithoutARefreshTokenCannotSupplyAnAccessToken() {
        clients.saveAuthorizedClient(client(reader, -5, false), reader);

        assertNull(BrowserBridge.token(reader));
        verifyNoInteractions(endpoint);
    }

    @Test
    void missingClientReturnsNoToken() {
        assertNull(BrowserBridge.token(reader));
        verifyNoInteractions(endpoint);
    }

    @Test
    void logoutRemovesTheClientAndRetainsTheOriginalLogoutHandler() throws Exception {
        LogoutSuccessHandler delegate = mock(LogoutSuccessHandler.class);
        builder.setLogoutSuccessHandler(delegate);
        bridge.accept(builder);
        clients.saveAuthorizedClient(client(reader, 300, true), reader);
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);

        builder.getLogoutSuccessHandler().onLogoutSuccess(request, response, reader);

        assertNull(BrowserBridge.token(reader));
        verify(delegate).onLogoutSuccess(request, response, reader);
    }

    @Test
    void destroyingTheSessionRemovesTheClientSharedBySessionsForThatPrincipal() {
        clients.saveAuthorizedClient(client(reader, 300, true), reader);
        OAuth2AuthenticationToken anotherSession = authentication(reader.getName());
        assertEquals("original", BrowserBridge.token(anotherSession));

        bridge.sessionDestroyed(sessionEvent(reader));

        assertNull(BrowserBridge.token(anotherSession));
    }

    @Test
    void refreshFinishingAfterSessionDestructionCannotRestoreTheClient() {
        clients.saveAuthorizedClient(client(reader, -5, true), reader);
        HttpSessionEvent event = sessionEvent(reader);
        when(endpoint.getTokenResponse(any())).thenAnswer(call -> {
            bridge.sessionDestroyed(event);
            return refreshedToken();
        });

        assertNull(BrowserBridge.token(reader));
        assertNull(clients.loadAuthorizedClient(REGISTRATION_ID, reader.getName()));
    }

    @Test
    void boundedStorageEvictsTheLeastRecentlyUsedClient() {
        OAuth2AuthorizedClientService bounded = new BrowserBridge.BoundedAuthorizedClientService(2);
        OAuth2AuthenticationToken other = authentication("other");
        OAuth2AuthenticationToken next = authentication("next");
        OAuth2AuthorizedClient firstClient = client(reader, 300, true);
        OAuth2AuthorizedClient nextClient = client(next, 300, true);
        bounded.saveAuthorizedClient(firstClient, reader);
        bounded.saveAuthorizedClient(client(other, 300, true), other);
        assertSame(firstClient, bounded.loadAuthorizedClient(REGISTRATION_ID, reader.getName()));

        bounded.saveAuthorizedClient(nextClient, next);

        assertNull(bounded.loadAuthorizedClient(REGISTRATION_ID, other.getName()));
        assertSame(firstClient, bounded.loadAuthorizedClient(REGISTRATION_ID, reader.getName()));
        assertSame(nextClient, bounded.loadAuthorizedClient(REGISTRATION_ID, next.getName()));
    }

    private OAuth2AuthorizedClient client(OAuth2AuthenticationToken authentication, long seconds, boolean refreshable) {
        Instant now = Instant.now();
        OAuth2AccessToken access = new OAuth2AccessToken(
                OAuth2AccessToken.TokenType.BEARER, "original", now.minusSeconds(600), now.plusSeconds(seconds));
        OAuth2RefreshToken refresh = refreshable ? new OAuth2RefreshToken("refresh", now.minusSeconds(600)) : null;
        return new OAuth2AuthorizedClient(registration, authentication.getName(), access, refresh);
    }

    private static OAuth2AuthenticationToken authentication(String name) {
        DefaultOAuth2User principal =
                new DefaultOAuth2User(AuthorityUtils.createAuthorityList("ROLE_USER"), Map.of("sub", name), "sub");
        return new OAuth2AuthenticationToken(principal, principal.getAuthorities(), REGISTRATION_ID);
    }

    private static HttpSessionEvent sessionEvent(OAuth2AuthenticationToken authentication) {
        HttpSession session = mock(HttpSession.class);
        when(session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY))
                .thenReturn(new SecurityContextImpl(authentication));
        return new HttpSessionEvent(session);
    }

    private static OAuth2AccessTokenResponse refreshedToken() {
        return OAuth2AccessTokenResponse.withToken("renewed")
                .tokenType(OAuth2AccessToken.TokenType.BEARER)
                .expiresIn(300)
                .refreshToken("rotated")
                .build();
    }
}
