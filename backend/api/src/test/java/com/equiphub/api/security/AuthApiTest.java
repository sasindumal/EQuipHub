package com.equiphub.api.security;

import com.equiphub.api.config.JwtConfig;
import com.equiphub.api.model.User;
import com.equiphub.api.support.ApiIntegrationTest;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Map;

import static com.equiphub.api.model.User.Role.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AuthApiTest extends ApiIntegrationTest {

    @Autowired private JwtConfig jwtConfig;

    /** An access token issued {@code age} ago that expired one second ago. */
    private String expiredToken(User user, Duration age, String secret) {
        return Jwts.builder().subject(user.getEmail())
                .claim("userId", user.getUserId().toString()).claim("role", user.getRole().name())
                .issuedAt(Date.from(Instant.now().minus(age)))
                .expiration(Date.from(Instant.now().minusSeconds(1)))
                .signWith(Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8)))
                .compact();
    }

    private Duration withinWindow() {
        return Duration.ofMillis(jwtConfig.getRefreshExpiration() / 2);
    }

    @Test
    void expiredTokenCanBeRefreshedButNotUsedElsewhere() throws Exception {
        User student = user(STUDENT, department());
        String expired = expiredToken(student, withinWindow(), jwtConfig.getSecret());

        callWithToken(expired, HttpMethod.GET, "/auth/me", null).andExpect(status().isUnauthorized());
        String fresh = read(callWithToken(expired, HttpMethod.POST, "/auth/refresh", null)
                .andExpect(status().isOk())).get("token").asText();
        callWithToken(fresh, HttpMethod.GET, "/auth/me", null).andExpect(status().isOk());
    }

    @Test
    void refreshIsRefusedOutsideTheRefreshWindow() throws Exception {
        String old = expiredToken(user(STUDENT, department()),
                Duration.ofMillis(jwtConfig.getRefreshExpiration()).plusMinutes(1), jwtConfig.getSecret());

        callWithToken(old, HttpMethod.POST, "/auth/refresh", null).andExpect(status().isUnauthorized());
    }

    @Test
    void refreshIsRefusedForAForgedSignature() throws Exception {
        String forged = expiredToken(user(SYSTEMADMIN, null), withinWindow(), "x".repeat(64));

        callWithToken(forged, HttpMethod.POST, "/auth/refresh", null).andExpect(status().isUnauthorized());
        callWithToken(null, HttpMethod.POST, "/auth/refresh", null).andExpect(status().isUnauthorized());
    }

    @Test
    void suspendedUserCanNeitherUseNorRefreshAToken() throws Exception {
        User student = user(STUDENT, department());
        String token = jwtUtils.generateTokenFromUserDetails(student.getUserId(), student.getEmail(), "STUDENT");
        student.setStatus(User.Status.SUSPENDED);
        users.save(student);

        callWithToken(token, HttpMethod.GET, "/auth/me", null).andExpect(status().isUnauthorized());
        callWithToken(token, HttpMethod.POST, "/auth/refresh", null).andExpect(status().isUnauthorized());
    }

    @Test
    void refreshedTokenCarriesTheUsersCurrentRole() throws Exception {
        User staff = user(LECTURER, department());
        String token = jwtUtils.generateTokenFromUserDetails(staff.getUserId(), staff.getEmail(), "SYSTEMADMIN");

        String fresh = read(callWithToken(token, HttpMethod.POST, "/auth/refresh", null)).get("token").asText();

        assertThat(jwtUtils.getRoleFromToken(fresh)).isEqualTo("LECTURER");
    }

    @Test
    void loginResponseIncludesTheDepartmentClientsNeedToCreateRequests() throws Exception {
        User student = user(STUDENT, department());

        var body = read(post(null, "/auth/login", Map.of("email", student.getEmail(), "password", PASSWORD))
                .andExpect(status().isOk()));

        assertThat(body.path("departmentId").asText())
                .isEqualTo(student.getDepartment().getDepartmentId().toString());
    }

    @Test
    void resendCodeAcceptsTheEmailInTheBodyOrTheQuery() throws Exception {
        User one = unverified();
        User two = unverified();

        post(null, "/auth/resend-code", Map.of("email", one.getEmail())).andExpect(status().isOk());
        post(null, "/auth/resend-code?email=" + two.getEmail(), null).andExpect(status().isOk());
        post(null, "/auth/resend-code", null).andExpect(status().isBadRequest());
    }

    private User unverified() {
        User user = user(STUDENT, department());
        user.setEmailVerified(false);
        return users.save(user);
    }
}
