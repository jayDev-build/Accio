package com.accio.delivery.security;

import com.accio.delivery.config.AppProperties;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;

@Service
public class JwtService {

    private final SecretKey key;
    private final long expirationSeconds;

    public JwtService(AppProperties properties) {
        String rawSecret = properties.jwt().secret();
        byte[] keyBytes = rawSecret.getBytes(StandardCharsets.UTF_8);
        if (keyBytes.length < 32) {
            try {
                keyBytes = MessageDigest.getInstance("SHA-256").digest(keyBytes);
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 unavailable", e);
            }
        }
        this.key = Keys.hmacShaKeyFor(keyBytes);
        this.expirationSeconds = properties.jwt().expirationSeconds();
    }

    public String generateToken(String id, String email, Role role) {
        Instant now = Instant.now();
        return Jwts.builder()
                .subject(id)
                .claim("email", email)
                .claim("role", role.name())
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(expirationSeconds)))
                .signWith(key)
                .compact();
    }

    public Optional<AuthPrincipal> parseToken(String token) {
        try {
            Claims claims = Jwts.parser()
                    .verifyWith(key)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
            String id = claims.getSubject();
            String email = claims.get("email", String.class);
            String roleStr = claims.get("role", String.class);
            if (id == null || roleStr == null) {
                return Optional.empty();
            }
            return Optional.of(new AuthPrincipal(id, email, Role.valueOf(roleStr)));
        } catch (JwtException | IllegalArgumentException ex) {
            return Optional.empty();
        }
    }
}
