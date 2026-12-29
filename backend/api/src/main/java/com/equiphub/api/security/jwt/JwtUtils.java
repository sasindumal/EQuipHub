package com.equiphub.api.security.jwt;

import java.time.Duration;
import java.util.Base64;
import java.util.Arrays;
import java.time.Instant;
import java.security.GeneralSecurityException;
import javax.crypto.spec.SecretKeySpec;
import javax.crypto.Mac;
import com.equiphub.api.config.JwtConfig;
import com.equiphub.api.security.CustomUserDetails;
import io.jsonwebtoken.*;
import io.jsonwebtoken.security.Keys;
import io.jsonwebtoken.security.SignatureException;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.UUID;

@Slf4j
@Component
@RequiredArgsConstructor
public class JwtUtils {

    private static final String SESSION_START = "sessionStart";
    private static final String PASSWORD_FINGERPRINT = "pwd";
    private static final Duration PASSWORD_RESET_VALIDITY = Duration.ofHours(1);

    private final JwtConfig jwtConfig;
    private SecretKey key;
    private SecretKey passwordResetKey;

    /**
     * Generate secret key from configuration
     */
    @PostConstruct
    public void init() {
        // Ensure key is at least 256 bits for HS256
        this.key = Keys.hmacShaKeyFor(jwtConfig.getSecret().getBytes(StandardCharsets.UTF_8));
        // A separate key, so that a reset token can never be used as a session token or the reverse
        this.passwordResetKey = Keys.hmacShaKeyFor(hmac("password-reset"));
        log.info("JWT signing key initialized");
    }

    /** Token for a user who has just logged in. */
    public String generateToken(Authentication authentication) {
        return generateToken((CustomUserDetails) authentication.getPrincipal(), Instant.now());
    }

    /** Token belonging to the session that began at {@code sessionStart}. */
    public String generateToken(CustomUserDetails user, Instant sessionStart) {
        Date now = new Date();

        return Jwts.builder()
                .subject(user.getEmail()) // Use email as subject
                .claim("userId", user.getUserId().toString())
                .claim("email", user.getEmail())
                .claim("role", user.getRole().name())
                .claim("firstName", user.getFirstName())
                .claim("lastName", user.getLastName())
                .claim(SESSION_START, sessionStart.getEpochSecond())
                .claim(PASSWORD_FINGERPRINT, passwordFingerprint(user))
                .issuedAt(now)
                .expiration(new Date(now.getTime() + jwtConfig.getExpiration()))
                .issuer(jwtConfig.getIssuer())
                .signWith(key)
                .compact();
    }

    /** False once the user's password has changed since the token was issued. */
    public boolean matchesCurrentPassword(Claims claims, CustomUserDetails user) {
        return passwordFingerprint(user).equals(claims.get(PASSWORD_FINGERPRINT, String.class));
    }

    /** Changes with the password. Keyed, so it says nothing about the stored hash. */
    private String passwordFingerprint(CustomUserDetails user) {
        byte[] digest = hmac("password:" + user.getPassword());
        return Base64.getUrlEncoder().withoutPadding().encodeToString(Arrays.copyOf(digest, 12));
    }

    private byte[] hmac(String text) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getEncoded(), "HmacSHA256"));
            return mac.doFinal(text.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 is unavailable", ex);
        }
    }

    /** Token for a password reset link: valid for an hour, or until the password changes. */
    public String generatePasswordResetToken(CustomUserDetails user) {
        Instant now = Instant.now();
        return Jwts.builder()
                .subject(user.getUserId().toString())
                .claim(PASSWORD_FINGERPRINT, passwordFingerprint(user))
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plus(PASSWORD_RESET_VALIDITY)))
                .signWith(passwordResetKey)
                .compact();
    }

    /** @throws JwtException if this is not a password reset token, or it has expired */
    public Claims getPasswordResetClaims(String token) {
        return Jwts.parser().verifyWith(passwordResetKey).build().parseSignedClaims(token).getPayload();
    }

    public Instant getSessionStart(Claims claims) {
        Number start = claims.get(SESSION_START, Number.class);
        if (start == null) throw new JwtException("Token has no session start");
        return Instant.ofEpochSecond(start.longValue());
    }

    /**
     * Generate refresh token with longer expiration
     */
    public String generateRefreshToken(UUID userId, String email) {
        Date now = new Date();
        Date expiryDate = new Date(now.getTime() + jwtConfig.getRefreshExpiration());

        return Jwts.builder()
                .subject(email)
                .claim("userId", userId.toString())
                .claim("type", "refresh")
                .issuedAt(now)
                .expiration(expiryDate)
                .issuer(jwtConfig.getIssuer())
                .signWith(key)
                .compact();
    }

    /**
     * Get user ID from JWT token
     */
    public UUID getUserIdFromToken(String token) {
        Claims claims = getClaimsFromToken(token);
        return UUID.fromString(claims.get("userId", String.class));
    }

    /**
     * Get email from JWT token (from subject)
     */
    public String getEmailFromToken(String token) {
        Claims claims = getClaimsFromToken(token);
        return claims.getSubject(); // Email is in subject
    }

    /**
     * Get role from JWT token
     */
    public String getRoleFromToken(String token) {
        Claims claims = getClaimsFromToken(token);
        return claims.get("role", String.class);
    }

    /**
     * Get all claims from JWT token
     */
    public Claims getClaimsFromToken(String token) {
        return Jwts.parser()
                .verifyWith(key)
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    /**
     * Claims of a token that may be exchanged for a new one: correctly signed,
     * from a login within the refresh window, even if it has since expired.
     * Refreshing keeps the login time, so it cannot extend a session forever.
     *
     * @throws JwtException if the token is invalid or too old
     */
    public Claims getRefreshableClaims(String token) {
        Claims claims;
        try {
            claims = getClaimsFromToken(token);
        } catch (ExpiredJwtException ex) {
            claims = ex.getClaims(); // the signature is verified before expiry is checked
        }
        if (getSessionStart(claims).plusMillis(jwtConfig.getRefreshExpiration()).isBefore(Instant.now())) {
            throw new JwtException("Session is too old to refresh; log in again");
        }
        return claims;
    }

    /**
     * Validate JWT token
     */
    public boolean validateToken(String token) {
        try {
            Jwts.parser()
                    .verifyWith(key)
                    .build()
                    .parseSignedClaims(token);
            return true;
        } catch (SignatureException ex) {
            log.error("Invalid JWT signature: {}", ex.getMessage());
        } catch (MalformedJwtException ex) {
            log.error("Invalid JWT token: {}", ex.getMessage());
        } catch (ExpiredJwtException ex) {
            log.error("Expired JWT token: {}", ex.getMessage());
        } catch (UnsupportedJwtException ex) {
            log.error("Unsupported JWT token: {}", ex.getMessage());
        } catch (IllegalArgumentException ex) {
            log.error("JWT claims string is empty: {}", ex.getMessage());
        }
        return false;
    }

    /**
     * Check if token is expired
     */
    public boolean isTokenExpired(String token) {
        try {
            Claims claims = getClaimsFromToken(token);
            return claims.getExpiration().before(new Date());
        } catch (ExpiredJwtException ex) {
            return true;
        }
    }

    /**
     * Get token expiration date
     */
    public Date getExpirationDateFromToken(String token) {
        Claims claims = getClaimsFromToken(token);
        return claims.getExpiration();
    }

    /**
     * Extract token from Authorization header
     */
    public String extractTokenFromHeader(String header) {
        if (header != null && header.startsWith(jwtConfig.getTokenPrefix())) {
            return header.substring(jwtConfig.getTokenPrefix().length());
        }
        return null;
    }
}
