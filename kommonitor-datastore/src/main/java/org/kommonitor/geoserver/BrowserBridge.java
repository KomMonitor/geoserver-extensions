/* SPDX-License-Identifier: GPL-2.0-or-later */
package org.kommonitor.geoserver;

import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionListener;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import org.geoserver.security.oauth2.login.GeoServerOAuth2LoginAuthenticationFilterBuilder;
import org.geoserver.security.oauth2.login.OAuth2ClientRegistrationRegistry;
import org.geoserver.security.oauth2.login.OAuth2LoginCustomizers;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.oauth2.client.AuthorizedClientServiceOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientProvider;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientProviderBuilder;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.web.authentication.logout.LogoutSuccessHandler;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;

/** Reuses Spring Security's configured OAuth2 client and refresh-token provider. */
public final class BrowserBridge implements OAuth2LoginCustomizers.FilterBuilderCustomizer, HttpSessionListener {
    private static final int MAX_CLIENTS = 256;

    private static final Duration REFRESH_SKEW = Duration.ofSeconds(60);

    // The datastore factory is loaded through GeoTools SPI, outside the Spring context.
    private static volatile BrowserBridge active;

    private final BoundedAuthorizedClientService service = new BoundedAuthorizedClientService(MAX_CLIENTS);

    private final OAuth2AuthorizedClientManager manager;

    public BrowserBridge(OAuth2ClientRegistrationRegistry registry) {
        this(
                registry,
                OAuth2AuthorizedClientProviderBuilder.builder()
                        .refreshToken(refresh -> refresh.clockSkew(REFRESH_SKEW))
                        .build());
    }

    BrowserBridge(OAuth2ClientRegistrationRegistry registry, OAuth2AuthorizedClientProvider provider) {
        AuthorizedClientServiceOAuth2AuthorizedClientManager configured =
                new AuthorizedClientServiceOAuth2AuthorizedClientManager(registry, service);
        configured.setAuthorizedClientProvider(provider);
        // Refresh can finish after logout or a new login. Apply results only to the client used for refresh.
        configured.setAuthorizationSuccessHandler((client, principal, attributes) -> {});
        configured.setAuthorizationFailureHandler((failure, principal, attributes) -> {});
        manager = configured;
        active = this;
    }

    @Override
    public void accept(GeoServerOAuth2LoginAuthenticationFilterBuilder builder) {
        builder.setAuthorizedClientService(service);
        LogoutSuccessHandler delegate = builder.getLogoutSuccessHandler();
        builder.setLogoutSuccessHandler((request, response, authentication) -> {
            removeClient(authentication);
            if (delegate != null) {
                delegate.onLogoutSuccess(request, response, authentication);
            }
        });
    }

    @Override
    public void sessionDestroyed(HttpSessionEvent event) {
        Object context =
                event.getSession().getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
        if (context instanceof SecurityContext securityContext) {
            removeClient(securityContext.getAuthentication());
        }
    }

    private void removeClient(Authentication authentication) {
        if (authentication instanceof OAuth2AuthenticationToken oidc) {
            service.removeAuthorizedClient(oidc.getAuthorizedClientRegistrationId(), oidc.getName());
        }
    }

    static String token(OAuth2AuthenticationToken authentication) {
        BrowserBridge bridge = active;
        if (bridge == null || authentication == null || !authentication.isAuthenticated()) {
            return null;
        }
        return bridge.authorize(authentication);
    }

    private String authorize(OAuth2AuthenticationToken authentication) {
        String registrationId = authentication.getAuthorizedClientRegistrationId();
        String principal = authentication.getName();
        StoredClient stored = service.entry(registrationId, principal);
        if (stored == null) {
            return null;
        }
        // Only requests sharing this login wait for its rotating refresh token.
        synchronized (stored) {
            if (stored != service.entry(registrationId, principal)) {
                return null;
            }
            return authorize(authentication, stored.client);
        }
    }

    private String authorize(OAuth2AuthenticationToken authentication, OAuth2AuthorizedClient original) {
        String registrationId = authentication.getAuthorizedClientRegistrationId();
        String principal = authentication.getName();
        try {
            OAuth2AuthorizedClient authorized = manager.authorize(OAuth2AuthorizeRequest.withAuthorizedClient(original)
                    .principal(authentication)
                    .build());
            if (authorized == null) {
                return null;
            }
            OAuth2AccessToken accessToken = authorized.getAccessToken();
            Instant deadline = Instant.now();
            if (authorized == original) {
                deadline = deadline.plus(REFRESH_SKEW);
            }
            if (accessToken == null
                    || accessToken.getExpiresAt() == null
                    || !accessToken.getExpiresAt().isAfter(deadline)) {
                return null;
            }
            return service.replaceIfCurrent(registrationId, principal, original, authorized)
                    ? accessToken.getTokenValue()
                    : null;
        } catch (OAuth2AuthorizationException failure) {
            if (OAuth2ErrorCodes.INVALID_GRANT.equals(failure.getError().getErrorCode())) {
                service.replaceIfCurrent(registrationId, principal, original, null);
            }
            return null;
        } catch (RuntimeException failure) {
            return null;
        }
    }

    private static final class StoredClient {
        private OAuth2AuthorizedClient client;

        StoredClient(OAuth2AuthorizedClient client) {
            this.client = client;
        }
    }

    static final class BoundedAuthorizedClientService implements OAuth2AuthorizedClientService {
        private final int limit;

        private final LinkedHashMap<ClientKey, StoredClient> clients = new LinkedHashMap<>(16, 0.75f, true);

        BoundedAuthorizedClientService(int limit) {
            this.limit = limit;
        }

        @Override
        @SuppressWarnings("unchecked")
        public synchronized <T extends OAuth2AuthorizedClient> T loadAuthorizedClient(
                String registrationId, String principal) {
            StoredClient stored = entry(registrationId, principal);
            return stored == null ? null : (T) stored.client;
        }

        private synchronized StoredClient entry(String registrationId, String principal) {
            return clients.get(new ClientKey(registrationId, principal));
        }

        @Override
        public synchronized void saveAuthorizedClient(OAuth2AuthorizedClient client, Authentication principal) {
            clients.put(
                    new ClientKey(client.getClientRegistration().getRegistrationId(), principal.getName()),
                    new StoredClient(client));
            while (clients.size() > limit) {
                clients.remove(clients.keySet().iterator().next());
            }
        }

        @Override
        public synchronized void removeAuthorizedClient(String registrationId, String principal) {
            clients.remove(new ClientKey(registrationId, principal));
        }

        synchronized boolean replaceIfCurrent(
                String registrationId,
                String principal,
                OAuth2AuthorizedClient original,
                OAuth2AuthorizedClient replacement) {
            ClientKey key = new ClientKey(registrationId, principal);
            StoredClient stored = clients.get(key);
            if (stored == null || stored.client != original) {
                return false;
            }
            if (replacement == null) {
                clients.remove(key);
            } else {
                stored.client = replacement;
            }
            return true;
        }

        private record ClientKey(String registrationId, String principal) {}
    }
}
