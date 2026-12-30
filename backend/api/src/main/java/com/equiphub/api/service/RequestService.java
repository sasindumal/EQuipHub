package com.equiphub.api.service;

import com.equiphub.api.model.AuditLog.AuditAction;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.transaction.support.TransactionTemplate;
import org.hibernate.exception.ConstraintViolationException;
import jakarta.persistence.EntityManager;
import com.equiphub.api.exception.BadRequestException;
import com.equiphub.api.exception.ResourceNotFoundException;
import com.equiphub.api.dto.request.*;
import com.equiphub.api.model.*;
import com.equiphub.api.repository.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.equiphub.api.exception.ValidationException;

import java.time.LocalDateTime;
import java.time.Year;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class RequestService {

    private final RequestRepository         requestRepository;
    private final RequestItemRepository     requestItemRepository;
    private final RequestApprovalRepository approvalRepository;
    private final UserRepository            userRepository;
    private final DepartmentRepository      departmentRepository;
    private final CourseRepository           courseRepository;
    private final EquipmentRepository       equipmentRepository;
    private final ApprovalService           approvalService;
    private final PenaltyService            penaltyService;
    private final NotificationService       notificationService;
    private final AuditService              auditService;
    private final EntityManager             entityManager;
    private final TransactionTemplate       transactionTemplate;

    private static final int MAX_ID_ATTEMPTS = 20;
    private final Object creationLock = new Object();

    // Active statuses for overlap detection
    private static final List<Request.RequestStatus> ACTIVE_STATUSES = List.of(
            Request.RequestStatus.PENDINGAPPROVAL,
            Request.RequestStatus.PENDINGRECOMMENDATION,
            Request.RequestStatus.APPROVED,
            Request.RequestStatus.INUSE,
            Request.RequestStatus.OVERDUE
    );

    /** The student may change a request before submitting it, and again when an approver asks for changes. */
    private static final Set<Request.RequestStatus> EDITABLE_STATUSES = Set.of(
            Request.RequestStatus.DRAFT,
            Request.RequestStatus.MODIFICATIONPROPOSED
    );

    // ──────────────────────────────────────────────────────────────
    //  REQUEST ID GENERATION: REQ-YYYY-NNNNN
    // ──────────────────────────────────────────────────────────────
    private String generateRequestId() {
        String prefix = "REQ-" + Year.now().getValue() + "-";
        Optional<String> lastId = requestRepository.findLastRequestIdByPrefix(prefix);

        int nextNumber = 1;
        if (lastId.isPresent()) {
            String lastNum = lastId.get().substring(prefix.length());
            try {
                nextNumber = Integer.parseInt(lastNum) + 1;
            } catch (NumberFormatException e) {
                log.warn("Could not parse last request ID number: {}", lastId.get());
            }
        }
        return String.format("%s%05d", prefix, nextNumber);
    }

    // ──────────────────────────────────────────────────────────────
    //  CREATE REQUEST
    // ──────────────────────────────────────────────────────────────
    public RequestResponseDTO createRequest(CreateRequestDTO dto, UUID submitterId) {
        // Simultaneous callers would pick the same next ID, so this server creates one request at a
        // time. If another server takes the ID first, start again in a new transaction.
        for (int attempt = 1; ; attempt++) {
            try {
                synchronized (creationLock) {
                    return transactionTemplate.execute(status -> createRequestOnce(dto, submitterId));
                }
            } catch (RequestIdTakenException ex) {
                if (attempt == MAX_ID_ATTEMPTS) throw ex;
                LockSupport.parkNanos(ThreadLocalRandom.current().nextLong(1_000_000, 40_000_000));
            }
        }
    }

    private static class RequestIdTakenException extends RuntimeException {
        RequestIdTakenException(String requestId, Throwable cause) {
            super("Request ID already taken: " + requestId, cause);
        }
    }

    private RequestResponseDTO createRequestOnce(CreateRequestDTO dto, UUID submitterId) {
        if (!dto.getToDateTime().isAfter(dto.getFromDateTime())) {
            throw new BadRequestException("End date must be after start date");
        }

        User student = userRepository.findById(dto.getStudentId())
                .orElseThrow(() -> new ResourceNotFoundException("Student not found: " + dto.getStudentId()));

        requireBorrowingAllowed(student);

        User submitter = userRepository.findById(submitterId)
                .orElseThrow(() -> new ResourceNotFoundException("Submitter not found: " + submitterId));

        Department department = departmentRepository.findById(dto.getDepartmentId())
                .orElseThrow(() -> new ResourceNotFoundException("Department not found: " + dto.getDepartmentId()));

        requireEmergencyJustification(dto.getIsEmergency(), dto.getEmergencyJustification());

        Course course = null;
        if (dto.getCourseId() != null && !dto.getCourseId().isBlank()) {
            course = courseRepository.findById(dto.getCourseId())
                    .orElseThrow(() -> new ResourceNotFoundException("Course not found: " + dto.getCourseId()));
        }

        User supervisor = null;
        if (dto.getSupervisorId() != null) {
            supervisor = userRepository.findById(dto.getSupervisorId())
                    .orElseThrow(() -> new ResourceNotFoundException("Supervisor not found: " + dto.getSupervisorId()));
        }

        User instructor = null;
        if (dto.getInstructorId() != null) {
            instructor = userRepository.findById(dto.getInstructorId())
                    .orElseThrow(() -> new ResourceNotFoundException("Instructor not found: " + dto.getInstructorId()));
        }

        validateRequestTypeRequirements(dto);

        String requestId = generateRequestId();
        Request request = Request.builder()
                .requestId(requestId)
                .requestType(dto.getRequestType())
                .student(student)
                .submitter(submitter)
                .department(department)
                .fromDateTime(dto.getFromDateTime())
                .toDateTime(dto.getToDateTime())
                .status(Request.RequestStatus.DRAFT)
                .course(course)
                .supervisor(supervisor)
                .instructor(instructor)
                .description(dto.getDescription())
                .priorityLevel(dto.getPriorityLevel())
                .slaHours(dto.getSlaHours())
                .emergency(Boolean.TRUE.equals(dto.getIsEmergency()))
                .emergencyJustification(dto.getEmergencyJustification())
                .extensionCount(0)
                .maxExtensions(2)
                .build();

        // Not save(): with a preset ID that merges, and would overwrite a request that took the ID first
        try {
            entityManager.persist(request);
            entityManager.flush();
        } catch (ConstraintViolationException ex) {
            throw new RequestIdTakenException(requestId, ex);
        }
        log.info("[REQUEST_CREATE] {} type={} by student={} submitter={}",
                requestId, dto.getRequestType(), student.getEmail(), submitter.getEmail());

        List<RequestItem> savedItems = createRequestItems(request, dto.getItems());
        auditService.record(AuditAction.CREATE, "Request", requestId, Map.of("type", dto.getRequestType()));
        return mapToResponse(request, savedItems, Collections.emptyList());
    }

    // ──────────────────────────────────────────────────────────────
    //  SUBMIT REQUEST (DRAFT → PENDING)
    // ──────────────────────────────────────────────────────────────
    @Transactional
    public RequestResponseDTO submitRequest(String requestId, UUID submitterId) {
        equipmentRepository.lockByRequestId(requestId); // first, so everything read below is current
        Request request = findRequest(requestId);

        if (!EDITABLE_STATUSES.contains(request.getStatus())) {
            throw new BadRequestException("Only DRAFT and MODIFICATIONPROPOSED requests can be submitted. "
                    + "Current status: " + request.getStatus());
        }

        requireBorrowingAllowed(request.getStudent());
        if (request.getStatus() == Request.RequestStatus.MODIFICATIONPROPOSED) {
            acceptProposedQuantities(requestId);
        }

        // Validate equipment availability (status + quantity) for every item
        List<RequestItem> items = requestItemRepository.findByRequestRequestId(requestId);
        for (RequestItem item : items) {
            validateEquipmentAvailability(
                    item.getEquipment(),
                    item,                          // Bug-3: pass item for quantity check
                    request.getFromDateTime(),
                    request.getToDateTime());
        }

        Request.RequestStatus nextStatus = determineSubmitStatus(request.getRequestType());
        request.setStatus(nextStatus);
        request.setSubmittedAt(LocalDateTime.now());

        Request updated = requestRepository.save(request);
        auditService.record(AuditAction.UPDATE, "Request", requestId, Map.of("status", nextStatus));
        log.info("[REQUEST_SUBMIT] {} status → {} by {}", requestId, nextStatus, submitterId);

        // Eligible COURSEWORK is approved straight away; everything else waits for an approver
        boolean autoApproved = request.getRequestType() == Request.RequestType.COURSEWORK
                && approvalService.attemptAutoApproval(requestId).isAutoApproved();
        if (!autoApproved) {
            approvalService.notifyApprovers(updated);
        }

        List<RequestApproval> approvals = approvalRepository.findByRequestRequestIdOrderByDecidedAtAsc(requestId);
        return mapToResponse(updated, items, approvals);
    }

    // ──────────────────────────────────────────────────────────────
    //  GET REQUEST BY ID
    // ──────────────────────────────────────────────────────────────
    @Transactional(readOnly = true)
    public RequestResponseDTO getRequestById(String requestId) {
        Request request = findRequest(requestId);
        List<RequestItem> items = requestItemRepository.findByRequestRequestId(requestId);
        List<RequestApproval> approvals = approvalRepository.findByRequestRequestIdOrderByDecidedAtAsc(requestId);
        return mapToResponse(request, items, approvals);
    }

    // ──────────────────────────────────────────────────────────────
    //  GET MY REQUESTS (paginated)
    // ──────────────────────────────────────────────────────────────
    @Transactional(readOnly = true)
    public Page<RequestResponseDTO> getMyRequests(UUID studentId, Pageable pageable) {
        return requestRepository.findByStudentUserId(studentId, pageable)
                .map(request -> {
                    List<RequestItem> items = requestItemRepository.findByRequestRequestId(request.getRequestId());
                    List<RequestApproval> approvals = approvalRepository
                            .findByRequestRequestIdOrderByDecidedAtAsc(request.getRequestId());
                    return mapToResponse(request, items, approvals);
                });
    }

    // ──────────────────────────────────────────────────────────────
    //  GET DEPARTMENT REQUESTS (paginated)
    // ──────────────────────────────────────────────────────────────
    @Transactional(readOnly = true)
    public Page<RequestResponseDTO> getDepartmentRequests(UUID departmentId, Pageable pageable) {
        return requestRepository.findByDepartmentDepartmentId(departmentId, pageable)
                .map(request -> {
                    List<RequestItem> items = requestItemRepository.findByRequestRequestId(request.getRequestId());
                    List<RequestApproval> approvals = approvalRepository
                            .findByRequestRequestIdOrderByDecidedAtAsc(request.getRequestId());
                    return mapToResponse(request, items, approvals);
                });
    }

    // ──────────────────────────────────────────────────────────────
    //  GET REQUESTS BY STATUS (null departmentId = all departments)
    // ──────────────────────────────────────────────────────────────
    @Transactional(readOnly = true)
    public Page<RequestResponseDTO> getRequestsByStatus(Request.RequestStatus status, UUID departmentId,
                                                        Pageable pageable) {
        Page<Request> page = departmentId == null
                ? requestRepository.findByStatus(status, pageable)
                : requestRepository.findByDepartmentDepartmentIdAndStatus(departmentId, status, pageable);
        return page
                .map(request -> {
                    List<RequestItem> items = requestItemRepository.findByRequestRequestId(request.getRequestId());
                    List<RequestApproval> approvals = approvalRepository
                            .findByRequestRequestIdOrderByDecidedAtAsc(request.getRequestId());
                    return mapToResponse(request, items, approvals);
                });
    }

    // ──────────────────────────────────────────────────────────────
    //  UPDATE REQUEST (DRAFT, or returned for changes)
    // ──────────────────────────────────────────────────────────────
    @Transactional
    public RequestResponseDTO updateRequest(String requestId, UpdateRequestDTO dto, UUID updatedBy) {
        Request request = findRequest(requestId);

        if (!EDITABLE_STATUSES.contains(request.getStatus())) {
            throw new BadRequestException("Only DRAFT and MODIFICATIONPROPOSED requests can be updated. "
                    + "Current status: " + request.getStatus());
        }

        if (dto.getFromDateTime() != null)           request.setFromDateTime(dto.getFromDateTime());
        if (dto.getToDateTime() != null)             request.setToDateTime(dto.getToDateTime());
        if (dto.getDescription() != null)            request.setDescription(dto.getDescription());
        if (dto.getPriorityLevel() != null)          request.setPriorityLevel(dto.getPriorityLevel());
        if (dto.getIsEmergency() != null)            request.setEmergency(dto.getIsEmergency());
        if (dto.getEmergencyJustification() != null) request.setEmergencyJustification(dto.getEmergencyJustification());

        if (dto.getCourseId() != null && !dto.getCourseId().isBlank()) {
            Course course = courseRepository.findById(dto.getCourseId())
                    .orElseThrow(() -> new ResourceNotFoundException("Course not found: " + dto.getCourseId()));
            request.setCourse(course);
        }
        if (dto.getSupervisorId() != null) {
            User supervisor = userRepository.findById(dto.getSupervisorId())
                    .orElseThrow(() -> new ResourceNotFoundException("Supervisor not found: " + dto.getSupervisorId()));
            request.setSupervisor(supervisor);
        }
        if (dto.getInstructorId() != null) {
            User instructor = userRepository.findById(dto.getInstructorId())
                    .orElseThrow(() -> new ResourceNotFoundException("Instructor not found: " + dto.getInstructorId()));
            request.setInstructor(instructor);
        }

        requireEmergencyJustification(request.getEmergency(), request.getEmergencyJustification());

        List<RequestItem> items;
        if (dto.getItems() != null && !dto.getItems().isEmpty()) {
            requestItemRepository.deleteByRequestRequestId(requestId);
            requestItemRepository.flush(); // Hibernate would otherwise insert the new items before deleting
            items = createRequestItems(request, dto.getItems());
        } else {
            items = requestItemRepository.findByRequestRequestId(requestId);
        }

        if (request.getToDateTime() != null && request.getFromDateTime() != null
                && !request.getToDateTime().isAfter(request.getFromDateTime())) {
            throw new BadRequestException("End date must be after start date");
        }

        Request updated = requestRepository.save(request);
        auditService.record(AuditAction.UPDATE, "Request", requestId, Map.of("edited", true));
        log.info("[REQUEST_UPDATE] {} updated by {}", requestId, updatedBy);

        List<RequestApproval> approvals = approvalRepository.findByRequestRequestIdOrderByDecidedAtAsc(requestId);
        return mapToResponse(updated, items, approvals);
    }

    // ──────────────────────────────────────────────────────────────
    //  CANCEL REQUEST
    // ──────────────────────────────────────────────────────────────
    @Transactional
    public RequestResponseDTO cancelRequest(String requestId, UUID cancelledBy) {
        Request request = lockRequest(requestId);

        List<Request.RequestStatus> cancellableStatuses = List.of(
                Request.RequestStatus.DRAFT,
                Request.RequestStatus.PENDINGAPPROVAL,
                Request.RequestStatus.PENDINGRECOMMENDATION,
                Request.RequestStatus.MODIFICATIONPROPOSED,
                Request.RequestStatus.APPROVED // nothing collected yet: the first hand-over makes it INUSE
        );

        if (!cancellableStatuses.contains(request.getStatus())) {
            throw new BadRequestException("Cannot cancel request in status: " + request.getStatus());
        }

        request.setStatus(Request.RequestStatus.CANCELLED);

        List<RequestItem> items = requestItemRepository.findByRequestRequestId(requestId);
        items.forEach(item -> {
            if (item.getStatus() == RequestItem.ItemStatus.PENDING
                    || item.getStatus() == RequestItem.ItemStatus.APPROVED) {
                item.setStatus(RequestItem.ItemStatus.CANCELLED);
            }
        });
        requestItemRepository.saveAll(items);

        Request updated = requestRepository.save(request);
        auditService.record(AuditAction.UPDATE, "Request", requestId, Map.of("status", updated.getStatus()));
        log.info("[REQUEST_CANCEL] {} cancelled by {}", requestId, cancelledBy);

        List<RequestApproval> approvals = approvalRepository.findByRequestRequestIdOrderByDecidedAtAsc(requestId);
        return mapToResponse(updated, items, approvals);
    }

    // ──────────────────────────────────────────────────────────────
    //  OVERDUE LOANS (called by WorkflowScheduler)
    // ──────────────────────────────────────────────────────────────
    @Transactional(readOnly = true)
    public List<String> findNewlyOverdue() {
        return requestRepository.findIdsInUsePastReturnDate(LocalDateTime.now());
    }

    @Transactional
    public void markOverdue(String requestId) {
        Request request = lockRequest(requestId);
        // It may have been returned, or marked by another server, since the list was read
        if (request.getStatus() != Request.RequestStatus.INUSE) return;

        request.setStatus(Request.RequestStatus.OVERDUE);
        requestRepository.save(request);
        auditService.record(AuditAction.UPDATE, "Request", requestId, Map.of("status", request.getStatus()));
        notificationService.notifyOverdue(request);
        log.info("[REQUEST_OVERDUE] {} was due {}", requestId, request.getToDateTime());
    }

    // ──────────────────────────────────────────────────────────────
    //  GET EMERGENCY REQUESTS
    // ──────────────────────────────────────────────────────────────
    @Transactional(readOnly = true)
    public List<RequestResponseDTO> getEmergencyRequests(UUID departmentId) {
        List<Request> emergencyRequests = requestRepository.findEmergencyByDepartment(
                departmentId, ACTIVE_STATUSES);
        return emergencyRequests.stream().map(request -> {
            List<RequestItem> items = requestItemRepository.findByRequestRequestId(request.getRequestId());
            List<RequestApproval> approvals = approvalRepository
                    .findByRequestRequestIdOrderByDecidedAtAsc(request.getRequestId());
            return mapToResponse(request, items, approvals);
        }).collect(Collectors.toList());
    }

    // ──────────────────────────────────────────────────────────────
    //  GET SLA-BREACHED REQUESTS (null departmentId = all departments)
    // ──────────────────────────────────────────────────────────────
    @Transactional(readOnly = true)
    public List<RequestResponseDTO> getSlaBreachedRequests(UUID departmentId) {
        List<Request.RequestStatus> pendingStatuses = List.of(
                Request.RequestStatus.PENDINGAPPROVAL,
                Request.RequestStatus.PENDINGRECOMMENDATION
        );
        List<Request> breached = requestRepository.findSlaBreachedRequests(
                pendingStatuses, LocalDateTime.now());
        return breached.stream()
                .filter(request -> departmentId == null
                        || request.getDepartment().getDepartmentId().equals(departmentId))
                .map(request -> {
            List<RequestItem> items = requestItemRepository.findByRequestRequestId(request.getRequestId());
            List<RequestApproval> approvals = approvalRepository
                    .findByRequestRequestIdOrderByDecidedAtAsc(request.getRequestId());
            return mapToResponse(request, items, approvals);
        }).collect(Collectors.toList());
    }

    // ──────────────────────────────────────────────────────────────
    //  DASHBOARD STATS
    // ──────────────────────────────────────────────────────────────
    @Transactional(readOnly = true)
    public Map<String, Object> getDepartmentRequestStats(UUID departmentId) {
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("departmentId", departmentId);
        stats.put("totalRequests", requestRepository.countByDepartmentDepartmentId(departmentId));

        for (Request.RequestStatus status : Request.RequestStatus.values()) {
            stats.put("count_" + status.name(),
                    requestRepository.countByDepartmentDepartmentIdAndStatus(departmentId, status));
        }

        stats.put("generatedAt", LocalDateTime.now());
        return stats;
    }

    // ══════════════════════════════════════════════════════════════
    //  PRIVATE HELPERS
    // ══════════════════════════════════════════════════════════════

    private Request findRequest(String requestId) {
        return requestRepository.findById(requestId)
                .orElseThrow(() -> new ResourceNotFoundException("Request not found: " + requestId));
    }

    private Request lockRequest(String requestId) {
        return requestRepository.lockById(requestId)
                .orElseThrow(() -> new ResourceNotFoundException("Request not found: " + requestId));
    }

    /** Items the student replaced while editing carry no proposal, so they stay as written. */
    private void acceptProposedQuantities(String requestId) {
        for (RequestItem item : requestItemRepository.findByRequestRequestId(requestId)) {
            Integer proposed = item.getQuantityApproved();
            if (proposed == null) continue;
            if (proposed == 0) {
                requestItemRepository.delete(item);
            } else {
                item.setQuantityRequested(proposed);
                item.setQuantityApproved(null);
            }
        }
        requestItemRepository.flush();
    }

    private void requireEmergencyJustification(Boolean emergency, String justification) {
        if (Boolean.TRUE.equals(emergency) && (justification == null || justification.isBlank())) {
            throw new BadRequestException("Emergency justification is required for emergency requests");
        }
    }

    private void requireBorrowingAllowed(User student) {
        if (!penaltyService.canStudentBorrow(student.getUserId())) {
            throw new BadRequestException(
                    "Borrowing is restricted because the student has too many penalty points");
        }
    }

    private void validateRequestTypeRequirements(CreateRequestDTO dto) {
        switch (dto.getRequestType()) {
            case LABSESSION:
                if (dto.getInstructorId() == null) {
                    throw new ValidationException("Instructor is required for LABSESSION requests");
                }
                break;
            case COURSEWORK:
                if (dto.getCourseId() == null || dto.getCourseId().isBlank()) {
                    throw new ValidationException("Course is required for COURSEWORK requests");
                }
                break;
            case RESEARCH:
                if (dto.getSupervisorId() == null) {
                    throw new ValidationException("Supervisor is required for RESEARCH requests");
                }
                break;
            case EXTRACURRICULAR:
            case PERSONAL:
                break;
        }
    }

    private Request.RequestStatus determineSubmitStatus(Request.RequestType type) {
        return switch (type) {
            case LABSESSION      -> Request.RequestStatus.PENDINGRECOMMENDATION;
            case COURSEWORK      -> Request.RequestStatus.PENDINGRECOMMENDATION;
            case RESEARCH        -> Request.RequestStatus.PENDINGRECOMMENDATION;
            case EXTRACURRICULAR -> Request.RequestStatus.PENDINGAPPROVAL;
            case PERSONAL        -> Request.RequestStatus.PENDINGAPPROVAL;
        };
    }

    /**
     * Bug-3 fix: validates both equipment status AND that sufficient quantity is
     * available within the requested time window.
     *
     * Available quantity is computed as:
     *   equipment.totalQuantity  −  units held by active requests in the window
     *
     * This is safe against concurrent submissions because submitRequest() locks the
     * equipment rows until its status change is committed.
     *
     * @param equipment  the equipment entity to validate
     * @param item       the RequestItem carrying the requested quantity
     * @param from       start of the requested window
     * @param to         end of the requested window
     */
    private void validateEquipmentAvailability(Equipment equipment,
                                                RequestItem item,
                                                LocalDateTime from,
                                                LocalDateTime to) {
        // 1. Status check (unchanged)
        if (equipment.getStatus() != Equipment.EquipmentStatus.AVAILABLE) {
            throw new BadRequestException("Equipment '" + equipment.getName() +
                    "' is not available. Current status: " + equipment.getStatus());
        }
        if (Boolean.TRUE.equals(equipment.getRetired())) {
            throw new BadRequestException("Equipment '" + equipment.getName() + "' is retired");
        }

        // 2. Bug-3 fix: quantity check
        //    totalQuantity is the physical stock; committedQuantity is what is
        //    already allocated to active overlapping requests in the same window.
        int total     = equipment.getTotalQuantity() != null ? equipment.getTotalQuantity() : 0;
        int committed = requestRepository.sumCommittedQuantity(
                equipment.getEquipmentId(), ACTIVE_STATUSES, from, to, LocalDateTime.now());
        int available = total - committed;

        if (available < item.getQuantityRequested()) {
            throw new BadRequestException(
                    "Only " + available + " unit(s) of '" + equipment.getName() +
                    "' available in the requested time window (" +
                    total + " total, " + committed + " already committed), " +
                    "but " + item.getQuantityRequested() + " were requested");
        }
    }

    private List<RequestItem> createRequestItems(Request request, List<RequestItemDTO> itemDTOs) {
        List<RequestItem> items = new ArrayList<>();
        Set<UUID> listed = new HashSet<>();
        for (RequestItemDTO dto : itemDTOs) {
            Equipment equipment = equipmentRepository.findById(dto.getEquipmentId())
                    .orElseThrow(() -> new ResourceNotFoundException("Equipment not found: " + dto.getEquipmentId()));

            if (!listed.add(equipment.getEquipmentId())) {
                throw new BadRequestException("'" + equipment.getName() + "' is listed more than once");
            }
            if (!equipment.getDepartment().getDepartmentId().equals(request.getDepartment().getDepartmentId())) {
                throw new BadRequestException("'" + equipment.getName() + "' belongs to another department");
            }

            RequestItem item = RequestItem.builder()
                    .request(request)
                    .equipment(equipment)
                    .quantityRequested(dto.getQuantityRequested())
                    .status(RequestItem.ItemStatus.PENDING)
                    .notes(dto.getNotes())
                    .build();
            items.add(item);
        }
        return requestItemRepository.saveAll(items);
    }

    private boolean isSlaBreached(Request request) {
        if (request.getSubmittedAt() == null || request.getSlaHours() == null) return false;
        LocalDateTime deadline = request.getSubmittedAt().plusHours(request.getSlaHours());
        return LocalDateTime.now().isAfter(deadline)
                && ACTIVE_STATUSES.contains(request.getStatus());
    }

    // ──────────────────────────────────────────────────────────────
    //  MAPPER
    // ──────────────────────────────────────────────────────────────
    public RequestResponseDTO mapToResponse(Request r, List<RequestItem> items,
                                             List<RequestApproval> approvals) {
        List<RequestItemResponseDTO> itemResponses = items.stream()
                .map(this::mapItemToResponse)
                .collect(Collectors.toList());

        List<RequestApprovalResponseDTO> approvalResponses = approvals.stream()
                .map(this::mapApprovalToResponse)
                .collect(Collectors.toList());

        LocalDateTime slaDeadline = null;
        if (r.getSubmittedAt() != null && r.getSlaHours() != null) {
            slaDeadline = r.getSubmittedAt().plusHours(r.getSlaHours());
        }

        return RequestResponseDTO.builder()
                .requestId(r.getRequestId())
                .requestType(r.getRequestType())
                .status(r.getStatus())
                .studentId(r.getStudent() != null ? r.getStudent().getUserId() : null)
                .studentName(r.getStudent() != null
                        ? r.getStudent().getFirstName() + " " + r.getStudent().getLastName() : null)
                .studentEmail(r.getStudent() != null ? r.getStudent().getEmail() : null)
                .submitterId(r.getSubmitter() != null ? r.getSubmitter().getUserId() : null)
                .submitterName(r.getSubmitter() != null
                        ? r.getSubmitter().getFirstName() + " " + r.getSubmitter().getLastName() : null)
                .departmentId(r.getDepartment() != null ? r.getDepartment().getDepartmentId() : null)
                .departmentName(r.getDepartment() != null ? r.getDepartment().getName() : null)
                .departmentCode(r.getDepartment() != null ? r.getDepartment().getCode() : null)
                .fromDateTime(r.getFromDateTime())
                .toDateTime(r.getToDateTime())
                .description(r.getDescription())
                .courseId(r.getCourse() != null ? r.getCourse().getCourseId() : null)
                .courseName(r.getCourse() != null ? r.getCourse().getCourseName() : null)
                .supervisorId(r.getSupervisor() != null ? r.getSupervisor().getUserId() : null)
                .supervisorName(r.getSupervisor() != null
                        ? r.getSupervisor().getFirstName() + " " + r.getSupervisor().getLastName() : null)
                .instructorId(r.getInstructor() != null ? r.getInstructor().getUserId() : null)
                .instructorName(r.getInstructor() != null
                        ? r.getInstructor().getFirstName() + " " + r.getInstructor().getLastName() : null)
                .priorityLevel(r.getPriorityLevel())
                .slaHours(r.getSlaHours())
                .slaDeadline(slaDeadline)
                .slaBreached(isSlaBreached(r))
                .emergency(Boolean.TRUE.equals(r.getEmergency()))
                .emergencyJustification(r.getEmergencyJustification())
                .extensionCount(r.getExtensionCount())
                .maxExtensions(r.getMaxExtensions())
                .rejectionReason(r.getRejectionReason())
                .submittedAt(r.getSubmittedAt())
                .approvedAt(r.getApprovedAt())
                .returnedAt(r.getReturnedAt())
                .completedAt(r.getCompletedAt())
                .createdAt(r.getCreatedAt())
                .updatedAt(r.getUpdatedAt())
                .items(itemResponses)
                .approvals(approvalResponses)
                .build();
    }

    private RequestItemResponseDTO mapItemToResponse(RequestItem item) {
        return RequestItemResponseDTO.builder()
                .requestItemId(item.getRequestItemId())
                .equipmentId(item.getEquipment() != null ? item.getEquipment().getEquipmentId() : null)
                .equipmentName(item.getEquipment() != null ? item.getEquipment().getName() : null)
                .equipmentSerialNumber(item.getEquipment() != null ? item.getEquipment().getSerialNumber() : null)
                .quantityRequested(item.getQuantityRequested())
                .quantityApproved(item.getQuantityApproved())
                .quantityIssued(item.getQuantityIssued())
                .quantityReturned(item.getQuantityReturned())
                .status(item.getStatus())
                .notes(item.getNotes())
                .build();
    }

    private RequestApprovalResponseDTO mapApprovalToResponse(RequestApproval approval) {
        String actorName = null;
        try {
            User actor = userRepository.findById(approval.getActorId()).orElse(null);
            if (actor != null) {
                actorName = actor.getFirstName() + " " + actor.getLastName();
            }
        } catch (Exception e) {
            log.warn("Could not resolve actor name for approval {}", approval.getApprovalId());
        }

        return RequestApprovalResponseDTO.builder()
                .approvalId(approval.getApprovalId())
                .approvalStage(approval.getApprovalStage())
                .actorId(approval.getActorId())
                .actorName(actorName)
                .actorRole(approval.getActorRole())
                .action(approval.getAction())
                .decision(approval.getDecision())
                .reason(approval.getReason())
                .comments(approval.getComments())
                .decidedAt(approval.getDecidedAt())
                .build();
    }
}
