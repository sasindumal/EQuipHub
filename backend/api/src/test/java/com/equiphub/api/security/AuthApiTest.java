package com.equiphub.api.security;

import com.equiphub.api.config.JwtConfig;
import com.equiphub.api.model.User;
import com.equiphub.api.support.ApiIntegrationTest;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.equiphub.api.model.User.Role.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AuthApiTest extends ApiIntegrationTest {

    private static final String NEW_PASSWORD = newPassword();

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

    // ── Email verification ───────────────────────────────────────

    @Test
    void loginNeedsAVerifiedEmail() throws Exception {
        User user = unverified();

        var refused = post(null, "/auth/login", Map.of("email", user.getEmail(), "password", PASSWORD))
                .andExpect(status().isForbidden());
        assertThat(read(refused).get("error").asText()).isEqualTo("Email not verified");
        // Without the password, the answer says nothing about the account
        post(null, "/auth/login", Map.of("email", user.getEmail(), "password", "wrong"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void suspensionIsReportedOnlyToSomeoneWhoKnowsThePassword() throws Exception {
        User user = user(STUDENT, department());
        user.setStatus(User.Status.SUSPENDED);
        users.save(user);

        post(null, "/auth/login", Map.of("email", user.getEmail(), "password", PASSWORD))
                .andExpect(status().isForbidden());
        post(null, "/auth/login", Map.of("email", user.getEmail(), "password", "wrong"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void verificationEndpointsDoNotRevealWhichAccountsExist() throws Exception {
        String unknown = unique() + "@eng.jfn.ac.lk";
        String verified = user(STUDENT, department()).getEmail();
        String unverified = unverified().getEmail();

        String expected = resend(unknown);
        assertThat(resend(verified)).isEqualTo(expected);
        assertThat(resend(unverified)).isEqualTo(expected);
        assertThat(resend(unverified)).as("asked again too soon").isEqualTo(expected);

        expected = failedVerification(unknown);
        assertThat(failedVerification(verified)).isEqualTo(expected);
        assertThat(failedVerification(unverified)).isEqualTo(expected);
    }

    private String resend(String email) throws Exception {
        return read(post(null, "/auth/resend-code", Map.of("email", email)).andExpect(status().isOk()))
                .get("message").asText();
    }

    private String failedVerification(String email) throws Exception {
        return read(post(null, "/auth/verify-email", Map.of("email", email, "code", "000000"))
                .andExpect(status().isBadRequest())).get("message").asText();
    }

    @Test
    void theEmailedCodeVerifiesTheAccount() throws Exception {
        User user = unverified();
        resend(user.getEmail());
        ArgumentCaptor<String> code = ArgumentCaptor.forClass(String.class);
        verify(emailService).sendVerificationEmail(eq(user.getEmail()), anyString(), code.capture());

        post(null, "/auth/verify-email", Map.of("email", user.getEmail(), "code", code.getValue()))
                .andExpect(status().isOk());

        login(user);
    }

    // ── Rate limiting ────────────────────────────────────────────

    private ResultActions loginFrom(String address, String email, String password) throws Exception {
        return mvc.perform(MockMvcRequestBuilders.post("/api/v1/auth/login").contextPath("/api/v1")
                .with(request -> {
                    request.setRemoteAddr(address);
                    return request;
                })
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("email", email, "password", password))));
    }

    @Test
    void repeatedWrongPasswordsBlockThatAccountForThatAddressOnly() throws Exception {
        User user = user(STUDENT, department());
        for (int i = 0; i < 10; i++) {
            loginFrom("203.0.113.1", user.getEmail(), "wrong").andExpect(status().isUnauthorized());
        }

        loginFrom("203.0.113.1", user.getEmail().toUpperCase(), PASSWORD)
                .andExpect(status().isTooManyRequests()).andExpect(header().exists("Retry-After"));
        loginFrom("203.0.113.2", user.getEmail(), PASSWORD).andExpect(status().isOk());
    }

    // ── Forgotten password ───────────────────────────────────────

    private ResultActions forgot(String email) throws Exception {
        return post(null, "/auth/forgot-password", Map.of("email", email)).andExpect(status().isOk());
    }

    private ResultActions reset(String token, String password) throws Exception {
        return post(null, "/auth/reset-password", Map.of("token", token, "newPassword", password));
    }

    private String emailedResetToken(User user) throws Exception {
        forgot(user.getEmail());
        ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
        verify(emailService).sendEmail(eq(user.getEmail()), contains("Reset"), html.capture());
        Matcher link = Pattern.compile("http://localhost:3000/reset-password\\?token=([\\w.-]+)").matcher(html.getValue());
        assertThat(link.find()).as("the email links to the web app").isTrue();
        return link.group(1);
    }

    @Test
    void forgottenPasswordIsReplacedThroughTheEmailedLinkOnce() throws Exception {
        User user = user(STUDENT, department());
        String oldSession = login(user);
        String token = emailedResetToken(user);

        reset(token, "tooweak").andExpect(status().isBadRequest());
        reset(token, NEW_PASSWORD).andExpect(status().isOk());

        post(null, "/auth/login", Map.of("email", user.getEmail(), "password", NEW_PASSWORD)).andExpect(status().isOk());
        callWithToken(oldSession, HttpMethod.GET, "/auth/me", null).andExpect(status().isUnauthorized());
        reset(token, "Another#1a").andExpect(status().isBadRequest());
    }

    @Test
    void resettingThePasswordAlsoVerifiesTheEmail() throws Exception {
        User user = unverified();

        reset(emailedResetToken(user), NEW_PASSWORD).andExpect(status().isOk());

        assertThat(users.findById(user.getUserId()).orElseThrow().getEmailVerified()).isTrue();
    }

    @Test
    void sessionTokensAndResetTokensAreNotInterchangeable() throws Exception {
        User user = user(STUDENT, department());

        reset(token(user), NEW_PASSWORD).andExpect(status().isBadRequest());
        callWithToken(emailedResetToken(user), HttpMethod.GET, "/auth/me", null).andExpect(status().isUnauthorized());
    }

    @Test
    void forgotPasswordDoesNotRevealWhetherTheAccountExists() throws Exception {
        String unknown = unique() + "@eng.jfn.ac.lk";
        User suspended = user(STUDENT, department());
        suspended.setStatus(User.Status.SUSPENDED);
        users.save(suspended);

        String expected = read(forgot(user(STUDENT, department()).getEmail())).get("message").asText();
        assertThat(read(forgot(unknown)).get("message").asText()).isEqualTo(expected);
        assertThat(read(forgot(suspended.getEmail())).get("message").asText()).isEqualTo(expected);
        verify(emailService, never()).sendEmail(eq(unknown), anyString(), anyString());
        verify(emailService, never()).sendEmail(eq(suspended.getEmail()), anyString(), anyString());
    }

    private User unverified() {
        User user = user(STUDENT, department());
        user.setEmailVerified(false);
        return users.save(user);
    }
}
