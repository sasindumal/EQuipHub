package com.equiphub.api.service;

import com.equiphub.api.model.AuditLog;
import com.equiphub.api.model.AuditLog.AuditAction;
import com.equiphub.api.repository.AuditLogRepository;
import com.equiphub.api.security.CustomUserDetails;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.domain.Example;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

/**
 * Records who changed what. An entry joins the caller's transaction, so a
 * change that is rolled back leaves none. Never pass passwords or tokens.
 */
@Service
@RequiredArgsConstructor
public class AuditService {

    private static final int SEVEN_YEARS_IN_DAYS = 2555;

    private final AuditLogRepository auditLogRepository;
    private final ObjectMapper objectMapper;

    /** Records a change made by the logged-in user, or by the system when nobody is logged in. */
    @Transactional
    public void record(AuditAction action, String entityType, Object entityId, Map<String, ?> changes) {
        recordAs(currentUserId(), action, entityType, entityId, changes);
    }

    /** For changes people make to their own account before they can log in. */
    @Transactional
    public void recordAs(UUID userId, AuditAction action, String entityType, Object entityId, Map<String, ?> changes) {
        AuditLog.AuditLogBuilder entry = AuditLog.builder()
                .userId(userId)
                .action(action)
                .entityType(entityType)
                .entityId(entityId.toString())
                .changesJson(toJson(changes))
                .timestamp(LocalDateTime.now())
                .retentionDays(SEVEN_YEARS_IN_DAYS);
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            HttpServletRequest request = attributes.getRequest();
            entry.ipAddress(request.getRemoteAddr())
                    .userAgent(StringUtils.truncate(request.getHeader("User-Agent"), 500));
        }
        auditLogRepository.save(entry.build());
    }

    /** Newest first; a null filter matches everything. */
    @Transactional(readOnly = true)
    public Page<AuditLog> find(UUID userId, String entityType, String entityId, int page, int size) {
        AuditLog filter = new AuditLog();
        filter.setRetentionDays(null); // has a default, which would become a filter
        filter.setUserId(userId);
        filter.setEntityType(entityType);
        filter.setEntityId(entityId);
        return auditLogRepository.findAll(Example.of(filter),
                PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "auditId")));
    }

    private UUID currentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null && authentication.getPrincipal() instanceof CustomUserDetails user
                ? user.getUserId() : null;
    }

    private String toJson(Map<String, ?> changes) {
        try {
            return objectMapper.writeValueAsString(changes);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Audit details cannot be written as JSON", ex);
        }
    }
}
