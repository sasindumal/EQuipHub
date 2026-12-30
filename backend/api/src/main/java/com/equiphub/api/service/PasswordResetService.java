package com.equiphub.api.service;

import com.equiphub.api.exception.BadRequestException;
import com.equiphub.api.model.AuditLog.AuditAction;
import com.equiphub.api.model.User;
import com.equiphub.api.repository.UserRepository;
import com.equiphub.api.security.CustomUserDetails;
import com.equiphub.api.security.jwt.JwtUtils;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.UUID;

/**
 * Lets people replace a forgotten password through an emailed link. The link
 * lasts an hour and stops working once the password changes, so it can be
 * used only once and nothing has to be stored.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PasswordResetService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtUtils jwtUtils;
    private final NotificationService notificationService;
    private final AuditService auditService;

    @Value("${app.frontend-url}")
    private String frontendUrl;

    /** Does nothing, without telling the caller, if no active account has this email. */
    @Transactional(readOnly = true)
    public void emailResetLink(String email) {
        userRepository.findByEmail(email).filter(User::isActive).ifPresent(user -> {
            String token = jwtUtils.generatePasswordResetToken(CustomUserDetails.build(user));
            notificationService.notifyPasswordReset(user, frontendUrl + "/reset-password?token=" + token);
        });
    }

    /** @return the email of the account whose password was replaced */
    @Transactional
    public String resetPassword(String token, String newPassword) {
        User user = findUserByToken(token);
        user.setPasswordHash(passwordEncoder.encode(newPassword));
        user.setEmailVerified(true); // the link could only be read in that mailbox
        userRepository.save(user);
        auditService.recordAs(user.getUserId(), AuditAction.UPDATE, "User", user.getUserId(),
                Map.of("password", "reset by email link"));
        log.info("[PASSWORD_RESET] {} used an emailed link", user.getEmail());
        return user.getEmail();
    }

    private User findUserByToken(String token) {
        try {
            Claims claims = jwtUtils.getPasswordResetClaims(token);
            return userRepository.findById(UUID.fromString(claims.getSubject()))
                    .filter(User::isActive)
                    .filter(user -> jwtUtils.matchesCurrentPassword(claims, CustomUserDetails.build(user)))
                    .orElseThrow(this::invalidLink);
        } catch (JwtException | IllegalArgumentException ex) {
            throw invalidLink();
        }
    }

    private BadRequestException invalidLink() {
        return new BadRequestException("This reset link is invalid, has expired or was already used");
    }
}
