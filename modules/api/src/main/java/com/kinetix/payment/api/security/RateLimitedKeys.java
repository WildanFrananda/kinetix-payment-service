package com.kinetix.payment.api.security;

import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKMatcher;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.source.JWKSetUnavailableException;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.jwk.source.RateLimitReachedException;
import com.nimbusds.jose.jwk.source.URLBasedJWKSetSource;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.util.DefaultResourceRetriever;
import java.net.MalformedURLException;
import java.net.URI;
import java.time.Duration;
import java.util.List;

public final class RateLimitedKeys implements JWKSource<SecurityContext> {
    public static final Duration UNKNOWN_KEY_REFRESH = Duration.ofSeconds(10);

    private final JWKSource<SecurityContext> keys;

    private final ObservedKeySetSource fetched;

    private RateLimitedKeys(JWKSource<SecurityContext> keys, ObservedKeySetSource fetched) {
        this.keys = keys;
        this.fetched = fetched;
    }

    public static RateLimitedKeys fetchedFrom(String jwksUri) {
        ObservedKeySetSource fetched;
        try {
            fetched = new ObservedKeySetSource(
                new URLBasedJWKSetSource<>(
                    URI.create(jwksUri).toURL(),
                    new DefaultResourceRetriever(2_000, 5_000, 51_200)
                )
            );
        } catch (MalformedURLException invalid) {
            throw new IllegalStateException("the JWKS URI is not a URL: " + jwksUri, invalid);
        }

        return new RateLimitedKeys(
            JWKSourceBuilder.create(fetched)
                .rateLimited(UNKNOWN_KEY_REFRESH.toMillis())
                .build(),
            fetched
        );
    }

    public int prefetch() throws KeySourceException {
        List<JWK> loaded = get(new JWKSelector(new JWKMatcher.Builder().build()), null);
        return loaded == null ? 0 : loaded.size();
    }

    @Override
    public List<JWK> get(JWKSelector selector, SecurityContext context) throws KeySourceException {
        try {
            return keys.get(selector, context);
        } catch (RateLimitReachedException limited) {
            if (fetched.lastFetchFailed()) {
                throw new JWKSetUnavailableException(
                    "identity's key set could not be fetched, and asking again is rate limited"
                );
            }

            return List.of();
        }
    }
}
