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

    /** The user's token, re-signed as if they logged in {@code sessionAge} ago and it expired a second ago. */
    private String expiredToken(User user, Duration sessionAge, String secret) {
        return resign(token(user), sessionAge, Instant.now().minusSeconds(1), secret);
    }

    private String resign(String token, Duration sessionAge, Instant expiry, String secret) {
        Instant login = Instant.now().minus(sessionAge);
        return Jwts.builder().claims(jwtUtils.getClaimsFromToken(token))
                .issuedAt(Date.from(login)).claim("sessionStart", login.getEpochSecond())
                .expiration(Date.from(expiry))
                .signWith(Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8)))
                .compact();
    }

    private String login(User user) throws Exception {
        return read(post(null, "/auth/login", Map.of("email", user.getEmail(), "password", PASSWORD))
                .andExpect(status().isOk())).get("token").asText();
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
    void refreshingDoesNotExtendTheSession() throws Exception {
        String original = resign(login(user(STUDENT, department())), withinWindow(),
                Instant.now().plusSeconds(60), jwtConfig.getSecret());

        String fresh = read(callWithToken(original, HttpMethod.POST, "/auth/refresh", null)
                .andExpect(status().isOk())).get("token").asText();

        assertThat(jwtUtils.getClaimsFromToken(fresh).get("sessionStart"))
                .isEqualTo(jwtUtils.getClaimsFromToken(original).get("sessionStart"));
    }

    @Test
    void passwordResetEndsExistingSessions() throws Exception {
        User student = user(STUDENT, department());
        String token = login(student);
        callWithToken(token, HttpMethod.GET, "/auth/me", null).andExpect(status().isOk());

        post(user(SYSTEMADMIN, null), "/users/" + student.getUserId() + "/reset-password",
                Map.of("newPassword", "Changed#123")).andExpect(status().isOk());

        callWithToken(token, HttpMethod.GET, "/auth/me", null).andExpect(status().isUnauthorized());
        callWithToken(token, HttpMethod.POST, "/auth/refresh", null).andExpect(status().isUnauthorized());
    }

    @Test
    void suspendedUserCanNeitherUseNorRefreshAToken() throws Exception {
        User student = user(STUDENT, department());
        String token = token(student);
        student.setStatus(User.Status.SUSPENDED);
        users.save(student);

        callWithToken(token, HttpMethod.GET, "/auth/me", null).andExpect(status().isUnauthorized());
        callWithToken(token, HttpMethod.POST, "/auth/refresh", null).andExpect(status().isUnauthorized());
    }

    @Test
    void refreshedTokenCarriesTheUsersCurrentRole() throws Exception {
        User staff = user(SYSTEMADMIN, department());
        String token = token(staff);
        staff.setRole(LECTURER);
        users.save(staff);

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
