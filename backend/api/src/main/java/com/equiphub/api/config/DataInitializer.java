package com.equiphub.api.config;
import org.springframework.beans.factory.annotation.Value;
import com.equiphub.api.model.User;
import com.equiphub.api.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;    


/** Creates the first system admin from app.first-admin.*; does nothing when that is not configured. */
@Component
@RequiredArgsConstructor
@Slf4j
public class DataInitializer implements CommandLineRunner {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;

    @Value("${app.first-admin.email:}")
    private String email;
    @Value("${app.first-admin.password:}")
    private String password;

    @Override
    public void run(String... args) {
        if (email.isBlank() || password.isBlank()) {
            return;
        }
        if (!userRepository.existsByEmail(email)) {
            User admin = User.builder()
                .email(email)
                .passwordHash(passwordEncoder.encode(password))
                .firstName("System")
                .lastName("Admin")
                .role(User.Role.SYSTEMADMIN)
                .status(User.Status.ACTIVE)
                .emailVerified(true)
                .build();
            userRepository.save(admin);
            log.info("✅ First system admin created: {}", email);
        }
    }
}