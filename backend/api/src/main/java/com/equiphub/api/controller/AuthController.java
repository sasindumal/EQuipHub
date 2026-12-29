package com.equiphub.api.controller;

import org.springframework.security.authentication.AccountStatusException;
import jakarta.servlet.http.HttpServletRequest;
import com.equiphub.api.service.PasswordResetService;
import com.equiphub.api.service.AuditService;
import com.equiphub.api.security.AuthRateLimits;
import com.equiphub.api.model.AuditLog.AuditAction;
import com.equiphub.api.dto.auth.ResetForgottenPasswordRequest;
import com.equiphub.api.dto.auth.ForgotPasswordRequest;
import org.springframework.security.authentication.CredentialsExpiredException;
import io.jsonwebtoken.Claims;
import com.equiphub.api.dto.auth.AuthResponse;
import com.equiphub.api.dto.auth.LoginRequest;
import com.equiphub.api.dto.auth.RegisterRequest;
import com.equiphub.api.dto.auth.ResendCodeRequest;
import com.equiphub.api.dto.auth.VerifyEmailRequest;
import com.equiphub.api.model.User;
import com.equiphub.api.repository.UserRepository;
import com.equiphub.api.security.CustomUserDetails;
import com.equiphub.api.security.jwt.JwtUtils;
import com.equiphub.api.service.EmailVerificationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.UUID;

@Slf4j
@RestController
@RequestMapping("/auth")
@RequiredArgsConstructor
@Tag(name = "Authentication", description = "Authentication and registration endpoints")
public class AuthController {

    private final AuthenticationManager authenticationManager;
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtUtils jwtUtils;
    private final EmailVerificationService emailVerificationService;
    private final PasswordResetService passwordResetService;
    private final AuditService auditService;
    private final AuthRateLimits rateLimits;

    // University email pattern: 20xxExxx@eng.jfn.ac.lk
    private static final Pattern UNIVERSITY_EMAIL_PATTERN = 
        Pattern.compile("^20\\d{2}[A-Za-z]\\d{3}@eng\\.jfn\\.ac\\.lk$");

@PostMapping("/register")
@Operation(
    summary = "Student registration",
    description = "Self-registration for students only. University email required."
)
    public ResponseEntity<Map<String, Object>> register(
            @Valid @RequestBody RegisterRequest registerRequest,
            HttpServletRequest httpRequest) {
        rateLimits.beforeAccountRequest(httpRequest.getRemoteAddr());
        try {
            log.info("Registration attempt for email: {}", registerRequest.getEmail());

            // 1. Validate university email format
            if (!UNIVERSITY_EMAIL_PATTERN.matcher(registerRequest.getEmail()).matches()) {
                return ResponseEntity.badRequest().body(Map.of(
                    "error", "Invalid email format",
                    "message", "Email must be in format: 20xxExxx@eng.jfn.ac.lk (e.g., 2021E001@eng.jfn.ac.lk)"
                ));
            }

            // 2. Check if email already exists
            if (userRepository.existsByEmail(registerRequest.getEmail())) {
                return ResponseEntity.badRequest().body(Map.of(
                    "error", "Registration failed",
                    "message", "Email is already registered!"
                ));
            }

            // 3. Check if index number already exists
            if (userRepository.existsByIndexNumber(registerRequest.getIndexNumber())) {
                return ResponseEntity.badRequest().body(Map.of(
                    "error", "Registration failed",
                    "message", "Index number is already registered!"
                ));
            }

            // 4. Create new STUDENT user — role is hardcoded, never from request
            User user = new User();
            user.setEmail(registerRequest.getEmail());
            user.setPasswordHash(passwordEncoder.encode(registerRequest.getPassword()));
            user.setFirstName(registerRequest.getFirstName());
            user.setLastName(registerRequest.getLastName());
            user.setRole(User.Role.STUDENT);           // ✅ Always STUDENT
            user.setStatus(User.Status.ACTIVE);
            user.setEmailVerified(false);
            user.setSemesterYear(registerRequest.getSemesterYear());
            user.setIndexNumber(registerRequest.getIndexNumber().toUpperCase());

            userRepository.save(user);
            auditService.recordAs(user.getUserId(), AuditAction.CREATE, "User", user.getUserId(),
                Map.of("role", "STUDENT"));

            // 5. Send verification email
            emailVerificationService.generateAndSendVerificationCode(user);

            log.info("Student registered successfully: {}", registerRequest.getEmail());

            return ResponseEntity.status(HttpStatus.CREATED).body(Map.of(
                "message", "Registration successful! Please check your email for verification code.",
                "email", user.getEmail(),
                "userId", user.getUserId().toString(),
                "role", "STUDENT",
                "nextStep", "Verify your email using the code sent to " + user.getEmail()
            ));

        } catch (Exception e) {
            log.error("Registration failed: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of(
                "error", "Registration failed",
                "message", "Something went wrong. Please try again."
            ));
        }
    }


    @PostMapping("/verify-email")
    @Operation(summary = "Verify email", description = "Verify email with 6-digit code")
    public ResponseEntity<?> verifyEmail(@Valid @RequestBody VerifyEmailRequest request,
                                         HttpServletRequest httpRequest) {
        rateLimits.beforeAccountRequest(httpRequest.getRemoteAddr());

        // One answer for every failure: a different one would reveal which accounts exist
        boolean verified = userRepository.findByEmail(request.getEmail())
            .filter(user -> !user.getEmailVerified())
            .map(user -> emailVerificationService.verifyCode(user, request.getCode()))
            .orElse(false);
        if (!verified) {
            return ResponseEntity.badRequest().body(Map.of(
                "error", "Verification failed",
                "message", "Invalid or expired verification code. Request a new code, or log in if you have already verified."
            ));
        }
        log.info("Email verified successfully for: {}", request.getEmail());
        return ResponseEntity.ok(Map.of(
            "message", "Email verified successfully! You can now login.",
            "verified", true
        ));
    }

    @PostMapping("/resend-code")
    @Operation(summary = "Resend verification code",
        description = "Always succeeds, so that it does not reveal which accounts exist. " +
                      "At most one code is sent every 2 minutes.")
    public ResponseEntity<?> resendVerificationCode(
            @RequestParam(name = "email", required = false) String emailParam,
            @RequestBody(required = false) ResendCodeRequest body,
            HttpServletRequest httpRequest) {
        String email = body != null && body.getEmail() != null ? body.getEmail() : emailParam;
        if (email == null || email.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of(
                "error", "Failed to resend code",
                "message", "Email is required"
            ));
        }
        rateLimits.beforeAccountRequest(httpRequest.getRemoteAddr());

        userRepository.findByEmail(email)
            .filter(user -> !user.getEmailVerified())
            .ifPresent(emailVerificationService::resendVerificationCode);
        return ResponseEntity.ok(Map.of(
            "message", "If this account still needs verifying, a code is on its way. " +
                       "Wait 2 minutes before asking for another one.",
            "email", email
        ));
    }

    @PostMapping("/forgot-password")
    @Operation(summary = "Email a password reset link",
        description = "Always succeeds, so that it does not reveal which accounts exist. The link lasts 1 hour.")
    public ResponseEntity<?> forgotPassword(@Valid @RequestBody ForgotPasswordRequest request,
                                            HttpServletRequest httpRequest) {
        rateLimits.beforeAccountRequest(httpRequest.getRemoteAddr());
        if (rateLimits.mayEmailResetLink(request.getEmail())) {
            passwordResetService.emailResetLink(request.getEmail());
        }
        return ResponseEntity.ok(Map.of(
            "message", "If an account uses this email, a reset link is on its way. It works for 1 hour."
        ));
    }

    @PostMapping("/reset-password")
    @Operation(summary = "Set a new password", description = "Uses the token from the emailed link. Ends all sessions.")
    public ResponseEntity<?> resetPassword(@Valid @RequestBody ResetForgottenPasswordRequest request,
                                           HttpServletRequest httpRequest) {
        String address = httpRequest.getRemoteAddr();
        rateLimits.beforeAccountRequest(address);
        String email = passwordResetService.resetPassword(request.getToken(), request.getNewPassword());
        rateLimits.passwordReset(email, address);
        return ResponseEntity.ok(Map.of("message", "Password changed. You can now log in."));
    }

    @PostMapping("/login")
    @Operation(summary = "User login", description = "Authenticate user and return JWT token")
    public ResponseEntity<?> login(@Valid @RequestBody LoginRequest loginRequest, HttpServletRequest httpRequest) {
        String address = httpRequest.getRemoteAddr();
        rateLimits.beforeLogin(loginRequest.getEmail(), address);
        try {
            log.info("Login attempt for user: {}", loginRequest.getEmail());

            // Authenticate user
            Authentication authentication = authenticationManager.authenticate(
                new UsernamePasswordAuthenticationToken(
                    loginRequest.getEmail(),
                    loginRequest.getPassword()
                )
            );

            CustomUserDetails userDetails = (CustomUserDetails) authentication.getPrincipal();
            rateLimits.loginSucceeded(loginRequest.getEmail(), address);

            if (!userDetails.isEmailVerified()) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                    "error", "Email not verified",
                    "message", "Please verify your email before logging in",
                    "email", userDetails.getEmail()
                ));
            }

            SecurityContextHolder.getContext().setAuthentication(authentication);

            // Generate JWT token
            String jwt = jwtUtils.generateToken(authentication);
            User user = userRepository.findById(userDetails.getUserId()).orElseThrow();

            log.info("User {} logged in successfully", loginRequest.getEmail());

            // Return response
            AuthResponse response = new AuthResponse();
            response.setToken(jwt);
            response.setTokenType("Bearer");
            response.setUserId(userDetails.getUserId());
            response.setEmail(userDetails.getEmail());
            response.setFirstName(userDetails.getFirstName());
            response.setLastName(userDetails.getLastName());
            response.setRole(userDetails.getRole().name());
            response.setDepartmentId(userDetails.getDepartmentId());
            response.setIndexNumber(user.getIndexNumber());
            response.setStatus(userDetails.getStatus().name());
            response.setExpiresIn(jwtUtils.getExpirationDateFromToken(jwt));

            return ResponseEntity.ok(response);

        } catch (AccountStatusException e) {
            log.error("Account disabled for user: {}", loginRequest.getEmail());
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                "error", "Account disabled",
                "message", "Your account has been disabled. Please contact administrator."
            ));
        } catch (Exception e) {
            log.error("Login failed for user {}: {}", loginRequest.getEmail(), e.getMessage());

            Map<String, String> error = new HashMap<>();
            error.put("error", "Authentication failed");
            error.put("message", "Invalid email or password");
            error.put("timestamp", LocalDateTime.now().toString());

            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(error);
        }
    }

    @GetMapping("/me")
    @Operation(
        summary = "Get current user", 
        description = "Get currently authenticated user details. Requires valid JWT token."
    )
    @SecurityRequirement(name = "bearerAuth") // ← Add this annotation
    public ResponseEntity<?> getCurrentUser(Authentication authentication) {
        try {
            // Check authentication
            if (authentication == null || !authentication.isAuthenticated()) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of(
                        "error", "User not authenticated",
                        "message", "Please login and provide a valid JWT token",
                        "hint", "Click 'Authorize' button and enter: Bearer YOUR_TOKEN"
                    ));
            }

            // Check if principal is anonymous
            if (authentication.getPrincipal() instanceof String 
                && "anonymousUser".equals(authentication.getPrincipal())) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of(
                        "error", "Anonymous user",
                        "message", "Please login first"
                    ));
            }

            CustomUserDetails userDetails = (CustomUserDetails) authentication.getPrincipal();

            Map<String, Object> response = new HashMap<>();
            response.put("userId", userDetails.getUserId());
            response.put("email", userDetails.getEmail());
            response.put("firstName", userDetails.getFirstName());
            response.put("lastName", userDetails.getLastName());
            response.put("role", userDetails.getRole().name());
            response.put("status", userDetails.getStatus().name());
            response.put("departmentId", userDetails.getDepartmentId());
            response.put("emailVerified", userDetails.isEmailVerified());

            return ResponseEntity.ok(response);
            
        } catch (ClassCastException e) {
            log.error("Invalid principal type: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(Map.of(
                    "error", "Invalid authentication",
                    "message", "Please login again"
                ));
        } catch (Exception e) {
            log.error("Error getting current user: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Map.of("error", "Server error", "message", e.getMessage()));
        }
    }


    @PostMapping("/refresh")
    @Operation(summary = "Refresh JWT token", 
    description = "Exchange a token for a new one. Accepts an expired token within the refresh window. " +
                  "Pass token in Authorization header.")
    @SecurityRequirement(name = "bearerAuth")
    public ResponseEntity<?> refreshToken(@RequestHeader(value = "Authorization", required = false) String authHeader) {
        try {
            String token = jwtUtils.extractTokenFromHeader(authHeader);

            if (token == null) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of(
                    "error", "Missing Authorization Header",
                    "message", "Please provide Authorization header with Bearer token",
                    "example", "Authorization: Bearer YOUR_JWT_TOKEN"
                ));
            }

            // Reload the user so a suspension or role change takes effect on refresh
            Claims claims = jwtUtils.getRefreshableClaims(token);
            CustomUserDetails user = userRepository.findById(UUID.fromString(claims.get("userId", String.class)))
                .map(CustomUserDetails::build)
                .filter(CustomUserDetails::isEnabled)
                .orElseThrow(() -> new DisabledException("Account is not active"));
            if (!jwtUtils.matchesCurrentPassword(claims, user)) {
                throw new CredentialsExpiredException("Password changed since login");
            }

            String newToken = jwtUtils.generateToken(user, jwtUtils.getSessionStart(claims));

            Map<String, Object> response = new HashMap<>();
            response.put("token", newToken);
            response.put("tokenType", "Bearer");
            response.put("expiresIn", jwtUtils.getExpirationDateFromToken(newToken));

            return ResponseEntity.ok(response);

        } catch (Exception e) {
            log.error("Token refresh failed: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(Map.of("error", "Token refresh failed", "message", e.getMessage()));
        }
    }
}
