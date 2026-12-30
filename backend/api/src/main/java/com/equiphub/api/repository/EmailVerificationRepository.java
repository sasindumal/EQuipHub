package com.equiphub.api.repository;

import org.springframework.data.jpa.repository.Lock;
import jakarta.persistence.LockModeType;
import com.equiphub.api.model.EmailVerification;
import com.equiphub.api.model.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface EmailVerificationRepository extends JpaRepository<EmailVerification, UUID> {
    
    Optional<EmailVerification> findByUserAndVerificationCodeAndVerifiedFalse(
        User user, 
        String verificationCode
    );
    
    /** Locks the code, so that simultaneous guesses are all counted. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<EmailVerification> findTopByUserAndVerifiedFalseOrderByCreatedAtDesc(User user);
    
    void deleteByExpiresAtBeforeAndVerifiedFalse(LocalDateTime dateTime);
    
    void deleteByUser(User user);
}
