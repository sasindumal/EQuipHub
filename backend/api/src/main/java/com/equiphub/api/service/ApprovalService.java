package com.equiphub.api.service;

import java.time.Duration;
import com.equiphub.api.model.AuditLog.AuditAction;
import com.equiphub.api.dto.approval.ApprovalDecisionDTO;
import com.equiphub.api.dto.approval.ApprovalQueueItemDTO;
import com.equiphub.api.dto.approval.ApprovalResponseDTO;
import com.equiphub.api.dto.approval.ApprovalStatsDTO;
import com.equiphub.api.dto.approval.AutoApprovalResultDTO;
import com.equiphub.api.exception.BadRequestException;
import com.equiphub.api.exception.ResourceNotFoundException;
import com.equiphub.api.model.*;
import com.equiphub.api.model.RequestApproval.ApprovalDecision;
import com.equiphub.api.repository.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
@Transactional
public class ApprovalService {

    private final RequestRepository requestRepository;
    private final RequestApprovalRepository approvalRepository;
    private final RequestItemRepository requestItemRepository;
    private final UserRepository userRepository;
    private final DepartmentConfigurationRepository configurationRepository;
    private final NotificationService notificationService;
    private final AuditService auditService;

    private static final UUID SYSTEM_ACTOR = UUID.fromString("00000000-0000-0000-0000-000000000000");
    /** How long a supervisor has before the HOD may decide a RESEARCH request too (spec rule RR3). */
    private static final Duration SUPERVISOR_DEADLINE = Duration.ofHours(48);

    // Statuses in which a request is waiting for an approver
    private static final Set<Request.RequestStatus> PENDING_STATUSES = Set.of(
            Request.RequestStatus.PENDINGRECOMMENDATION,
            Request.RequestStatus.PENDINGAPPROVAL
    );

    // Statuses of requests whose items were granted, and so use up the semester allowance
    private static final Set<Request.RequestStatus> GRANTED_STATUSES = Set.of(
            Request.RequestStatus.APPROVED,
            Request.RequestStatus.INUSE,
            Request.RequestStatus.OVERDUE,
            Request.RequestStatus.RETURNED,
            Request.RequestStatus.PENALTYASSESSED,
            Request.RequestStatus.COMPLETED
    );

    // ═══════════════════════════════════════════════════════════
    //  1. AUTO-APPROVAL ENGINE  (COURSEWORK only — 6 conditions)
    // ═══════════════════════════════════════════════════════════
    public AutoApprovalResultDTO attemptAutoApproval(String requestId) {
        Request request = findRequestOrThrow(requestId);

        // ── Bug-2 fix: status guard ──────────────────────────────────────────────
        // Auto-approval must only run when the request is actually in a pending
        // state.  Without this check, a race condition between submitRequest() and
        // attemptAutoApproval() (or a direct API call) could promote a DRAFT or
        // already-APPROVED request to APPROVED, bypassing the entire workflow.
        if (!PENDING_STATUSES.contains(request.getStatus())) {
            log.warn("[AUTO_APPROVE] Rejected for {} — status is {} (must be PENDINGRECOMMENDATION or PENDINGAPPROVAL)",
                    requestId, request.getStatus());
            return AutoApprovalResultDTO.builder()
                    .autoApproved(false)
                    .requestId(requestId)
                    .failureReason("Request is not in a pending state. Current status: "
                            + request.getStatus())
                    .conditionChecks(Collections.emptyList())
                    .build();
        }
        // ────────────────────────────────────────────────────────────────────────

        // Auto-approval only applies to COURSEWORK
        if (request.getRequestType() != Request.RequestType.COURSEWORK) {
            return AutoApprovalResultDTO.builder()
                    .autoApproved(false)
                    .requestId(requestId)
                    .failureReason("Auto-approval only applies to COURSEWORK requests")
                    .conditionChecks(Collections.emptyList())
                    .build();
        }

        boolean disabled = configurationRepository
                .findByDepartmentDepartmentId(request.getDepartment().getDepartmentId())
                .map(config -> Boolean.FALSE.equals(config.getAutoApprovalEnabled()))
                .orElse(false);
        if (disabled) {
            return AutoApprovalResultDTO.builder()
                    .autoApproved(false)
                    .requestId(requestId)
                    .failureReason("Auto-approval is turned off for this department")
                    .conditionChecks(Collections.emptyList())
                    .build();
        }

        List<AutoApprovalResultDTO.ConditionCheck> checks = new ArrayList<>();
        boolean allPassed = true;

        // Condition 1: Equipment available
        List<RequestItem> items = requestItemRepository
                .findByRequestRequestIdOrderByRequestItemIdAsc(requestId);
        boolean equipAvailable = items.stream().allMatch(item -> {
            Equipment eq = item.getEquipment();
            return eq.getStatus() == Equipment.EquipmentStatus.AVAILABLE
                    && !Boolean.TRUE.equals(eq.getRetired());
        });
        checks.add(new AutoApprovalResultDTO.ConditionCheck(
                "Equipment available", equipAvailable,
                equipAvailable ? "All items available" : "Some items not available"));
        if (!equipAvailable) allPassed = false;

        // Condition 2: Course code valid
        boolean courseValid = request.getCourse() != null;
        checks.add(new AutoApprovalResultDTO.ConditionCheck(
                "Course code valid", courseValid,
                courseValid ? "Course: " + request.getCourse().getCourseId()
                            : "No course assigned"));
        if (!courseValid) allPassed = false;

        // Condition 3: Total quantity ≤ 10 items
        int totalQty = items.stream().mapToInt(RequestItem::getQuantityRequested).sum();
        boolean qtyOk = totalQty <= 10;
        checks.add(new AutoApprovalResultDTO.ConditionCheck(
                "Quantity ≤ 10 items", qtyOk,
                "Total requested: " + totalQty));
        if (!qtyOk) allPassed = false;

        // Condition 4: Semester total ≤ 15 items
        boolean semesterLimitOk = true;
        if (request.getStudent() != null) {
            LocalDateTime semesterStart = LocalDateTime.now()
                    .withMonth(1).withDayOfMonth(1)
                    .withHour(0).withMinute(0).withSecond(0).withNano(0);
            long semesterItemCount = requestRepository
                    .findByStudentUserIdAndStatusIn(
                            request.getStudent().getUserId(),
                            GRANTED_STATUSES)
                    .stream()
                    .filter(r -> r.getSubmittedAt() != null
                            && r.getSubmittedAt().isAfter(semesterStart))
                    .flatMap(r -> requestItemRepository
                            .findByRequestRequestIdOrderByRequestItemIdAsc(r.getRequestId())
                            .stream())
                    .mapToInt(RequestItem::getQuantityRequested)
                    .sum();
            semesterLimitOk = (semesterItemCount + totalQty) <= 15;
            checks.add(new AutoApprovalResultDTO.ConditionCheck(
                    "Semester total ≤ 15 items", semesterLimitOk,
                    "Semester so far: " + semesterItemCount + " + " + totalQty + " requested"));
        } else {
            checks.add(new AutoApprovalResultDTO.ConditionCheck(
                    "Semester total limit", true, "N/A — no student on request"));
        }
        if (!semesterLimitOk) allPassed = false;

        // Condition 5: Equipment not in maintenance
        boolean notInMaintenance = items.stream().allMatch(item ->
                item.getEquipment().getStatus() != Equipment.EquipmentStatus.MAINTENANCE);
        checks.add(new AutoApprovalResultDTO.ConditionCheck(
                "Not in maintenance", notInMaintenance,
                notInMaintenance ? "All items clear" : "Some items in maintenance"));
        if (!notInMaintenance) allPassed = false;

        // Condition 6: Lecturer assigned to course
        boolean lecturerAssigned =
                assignedApprover(request, RequestApproval.ApprovalStage.LECTURERAPPROVAL).isPresent();
        checks.add(new AutoApprovalResultDTO.ConditionCheck(
                "Lecturer assigned to course", lecturerAssigned,
                lecturerAssigned ? "Lecturer-course assignment verified"
                                 : "No active lecturer assigned to this course"));
        if (!lecturerAssigned) allPassed = false;

        // ── Execute auto-approval ────────────────────────────────
        if (allPassed) {
            request.setStatus(Request.RequestStatus.APPROVED);
            request.setApprovedAt(LocalDateTime.now());

            items.forEach(item -> {
                item.setQuantityApproved(item.getQuantityRequested());
                item.setStatus(RequestItem.ItemStatus.APPROVED);
            });
            requestItemRepository.saveAll(items);

            RequestApproval autoApproval = RequestApproval.builder()
                    .request(request)
                    .approvalStage(RequestApproval.ApprovalStage.LECTURERAPPROVAL)
                    .actorId(SYSTEM_ACTOR)
                    .actorRole("SYSTEM")
                    .action(RequestApproval.ApprovalAction.APPROVE)
                    .decision(ApprovalDecision.APPROVED)
                    .reason("Auto-approved: all 6 conditions met")
                    .decidedAt(LocalDateTime.now())
                    .build();
            approvalRepository.save(autoApproval);
            requestRepository.save(request);
            auditService.record(AuditAction.APPROVE, "Request", requestId, Map.of("automatic", true));
            notificationService.notifyAutoApproved(request);

            log.info("[AUTO_APPROVE] Request {} auto-approved", requestId);
        }

        return AutoApprovalResultDTO.builder()
                .autoApproved(allPassed)
                .requestId(requestId)
                .conditionChecks(checks)
                .failureReason(allPassed ? null : "One or more conditions not met")
                .build();
    }

    // ═══════════════════════════════════════════════════════════
    //  2. PROCESS APPROVAL DECISION
    // ═══════════════════════════════════════════════════════════
    public ApprovalResponseDTO processDecision(String requestId,
                                                RequestApproval.ApprovalStage stage,
                                                ApprovalDecisionDTO dto,
                                                UUID actorId) {
        Request request = requestRepository.lockById(requestId)
                .orElseThrow(() -> new ResourceNotFoundException("Request", "id", requestId));
        User actor = findUserOrThrow(actorId);

        validateRequestPendingState(request);
        validateCurrentStage(request, stage);
        if (!canAct(actor, request, stage)) {
            throw new AccessDeniedException(
                    actor.getEmail() + " may not act on " + requestId + " at stage " + stage);
        }

        if (currentDecisions(request).stream().anyMatch(earlier -> earlier.getActorId().equals(actorId))) {
            throw new BadRequestException("You have already acted on this request");
        }

        ApprovalDecision decision = mapActionToDecision(dto.getAction());

        RequestApproval approval = RequestApproval.builder()
                .request(request)
                .approvalStage(stage)
                .actorId(actorId)
                .actorRole(actor.getRole().name())
                .action(dto.getAction())
                .decision(decision)
                .reason(dto.getReason())
                .comments(dto.getComments())
                .decidedAt(LocalDateTime.now())
                .build();
        approvalRepository.save(approval);

        if (dto.getItemModifications() != null && !dto.getItemModifications().isEmpty()
                && (decision == ApprovalDecision.APPROVED || decision == ApprovalDecision.MODIFIED)) {
            processItemModifications(requestId, dto.getItemModifications());
        }

        if (decision == ApprovalDecision.MODIFIED) requireAnItemLeft(requestId);

        advanceWorkflowState(request, stage, decision);
        auditService.record(auditActionFor(decision), "Request", requestId,
                Map.of("stage", stage, "decision", decision, "status", request.getStatus()));
        notificationService.notifyApprovalDecision(request, approval);
        if (PENDING_STATUSES.contains(request.getStatus())) {
            notifyApprovers(request);
        }

        log.info("[APPROVAL] {} → {} at stage {} by {}",
                requestId, decision, stage, actor.getEmail());

        return mapToApprovalResponse(approval, actor);
    }

    // ═══════════════════════════════════════════════════════════
    //  3. GET APPROVAL QUEUE (for the acting user)
    // ═══════════════════════════════════════════════════════════
    @Transactional(readOnly = true)
    public List<ApprovalQueueItemDTO> getMyApprovalQueue(UUID actorId) {
        User actor = findUserOrThrow(actorId);
        List<Request> candidates = actor.getRole() == User.Role.SYSTEMADMIN
                ? requestRepository.findByStatusInOrderByEmergencyDescPriorityLevelAscSubmittedAtAsc(
                        PENDING_STATUSES)
                : requestRepository.findApprovalCandidates(
                        actorId,
                        actor.getDepartment() != null ? actor.getDepartment().getDepartmentId() : null,
                        PENDING_STATUSES);

        List<ApprovalQueueItemDTO> queue = new ArrayList<>();
        for (Request request : candidates) {
            RequestApproval.ApprovalStage stage = determineNextStage(request);
            if (canAct(actor, request, stage)) queue.add(mapToQueueItem(request, stage));
        }
        return queue;
    }

    // ═══════════════════════════════════════════════════════════
    //  4. GET DEPARTMENT APPROVAL QUEUE
    // ═══════════════════════════════════════════════════════════
    @Transactional(readOnly = true)
    public List<ApprovalQueueItemDTO> getDepartmentApprovalQueue(UUID departmentId) {
        return findPendingByDepartment(departmentId).stream()
                .map(request -> mapToQueueItem(request, determineNextStage(request)))
                .collect(Collectors.toList());
    }

    // ═══════════════════════════════════════════════════════════
    //  5. GET APPROVAL HISTORY FOR A REQUEST
    // ═══════════════════════════════════════════════════════════
    @Transactional(readOnly = true)
    public List<ApprovalResponseDTO> getApprovalHistory(String requestId) {
        findRequestOrThrow(requestId);
        return approvalRepository.findByRequestRequestIdOrderByDecidedAtAsc(requestId)
                .stream()
                .map(ra -> {
                    User actor = userRepository.findById(ra.getActorId()).orElse(null);
                    return mapToApprovalResponse(ra, actor);
                })
                .collect(Collectors.toList());
    }

    // ═══════════════════════════════════════════════════════════
    //  6. GET APPROVAL STATS FOR DEPARTMENT
    // ═══════════════════════════════════════════════════════════
    @Transactional(readOnly = true)
    public ApprovalStatsDTO getDepartmentApprovalStats(UUID departmentId) {
        List<Object[]> byDecision = approvalRepository.countByDecisionForDepartment(departmentId);
        List<Request> pendingRequests = findPendingByDepartment(departmentId);

        Map<String, Long> decisionMap = new HashMap<>();
        byDecision.forEach(row -> decisionMap.put(row[0].toString(), (Long) row[1]));

        Map<String, Long> stageMap = pendingRequests.stream()
                .collect(Collectors.groupingBy(r -> determineNextStage(r).name(), Collectors.counting()));

        long totalPending  = pendingRequests.size();
        long totalApproved = decisionMap.getOrDefault("APPROVED", 0L);
        long totalRejected = decisionMap.getOrDefault("REJECTED", 0L);

        long slaBreachedCount = requestRepository.findSlaBreachedRequests(
                        List.of(
                                Request.RequestStatus.PENDINGAPPROVAL,
                                Request.RequestStatus.PENDINGRECOMMENDATION
                        ),
                        LocalDateTime.now())
                .stream()
                .filter(r -> r.getDepartment().getDepartmentId().equals(departmentId))
                .count();

        long emergencyPending = requestRepository
                .findEmergencyByDepartment(departmentId, List.of(
                        Request.RequestStatus.PENDINGAPPROVAL,
                        Request.RequestStatus.PENDINGRECOMMENDATION))
                .size();

        return ApprovalStatsDTO.builder()
                .totalPending(totalPending)
                .totalApproved(totalApproved)
                .totalRejected(totalRejected)
                .slaBreached(slaBreachedCount)
                .emergencyPending(emergencyPending)
                .pendingByStage(stageMap)
                .build();
    }

    // ═══════════════════════════════════════════════════════════
    //  7. DETERMINE NEXT APPROVAL STAGE
    // ═══════════════════════════════════════════════════════════
    public RequestApproval.ApprovalStage determineNextStage(Request request) {
        switch (request.getRequestType()) {
            case COURSEWORK:
                return RequestApproval.ApprovalStage.LECTURERAPPROVAL;
            case RESEARCH:
                return RequestApproval.ApprovalStage.SUPERVISORRECOMMENDATION;
            case EXTRACURRICULAR:
                return RequestApproval.ApprovalStage.HODEMERGENCYAPPROVAL;
            case PERSONAL:
                Set<RequestApproval.ApprovalStage> completedStages = currentDecisions(request).stream()
                        .filter(a -> a.getDecision() != ApprovalDecision.PENDING)
                        .map(RequestApproval::getApprovalStage)
                        .collect(Collectors.toSet());

                if (!completedStages.contains(RequestApproval.ApprovalStage.LECTURERAPPROVAL))
                    return RequestApproval.ApprovalStage.LECTURERAPPROVAL;
                if (!completedStages.contains(RequestApproval.ApprovalStage.HODEMERGENCYAPPROVAL))
                    return RequestApproval.ApprovalStage.HODEMERGENCYAPPROVAL;
                if (!completedStages.contains(RequestApproval.ApprovalStage.INSTRUCTORRECOMMENDATION))
                    return RequestApproval.ApprovalStage.INSTRUCTORRECOMMENDATION;
                return RequestApproval.ApprovalStage.TOAVAILABILITYCHECK;

            case LABSESSION:
                return RequestApproval.ApprovalStage.TOAVAILABILITYCHECK;
            default:
                throw new BadRequestException("Unknown request type: " + request.getRequestType());
        }
    }

    // ═══════════════════════════════════════════════════════════
    //  8. WHO MAY ACT AT A STAGE
    // ═══════════════════════════════════════════════════════════

    /** Emails everyone who can act on the request's current stage. */
    public void notifyApprovers(Request request) {
        RequestApproval.ApprovalStage stage = determineNextStage(request);
        List<User> approvers = assignedApprover(request, stage)
                .map(List::of)
                .orElseGet(() -> rolesFor(stage).stream()
                        .flatMap(role -> userRepository.findActiveByDepartmentAndRole(
                                request.getDepartment().getDepartmentId(), role).stream())
                        .collect(Collectors.toList()));
        notificationService.notifyRequestSubmitted(request, approvers);
    }

    /**
     * The person named for a stage acts alone. With nobody suitable named,
     * anyone in the request's department holding the right role may act.
     */
    private boolean canAct(User actor, Request request, RequestApproval.ApprovalStage stage) {
        if (actor.getRole() == User.Role.SYSTEMADMIN) return true;
        boolean sameDepartment = actor.getDepartment() != null
                && actor.getDepartment().getDepartmentId().equals(request.getDepartment().getDepartmentId());
        if (actor.getRole() == User.Role.HEADOFDEPARTMENT && isUnansweredResearch(request, stage)) {
            return sameDepartment;
        }
        if (!rolesFor(stage).contains(actor.getRole())) return false;
        return assignedApprover(request, stage)
                .map(assigned -> assigned.getUserId().equals(actor.getUserId()))
                .orElse(sameDepartment);
    }

    private boolean isUnansweredResearch(Request request, RequestApproval.ApprovalStage stage) {
        return stage == RequestApproval.ApprovalStage.SUPERVISORRECOMMENDATION
                && request.getSubmittedAt() != null
                && request.getSubmittedAt().isBefore(LocalDateTime.now().minus(SUPERVISOR_DEADLINE));
    }

    // ═══════════════════════════════════════════════════════════
    //  8b. ESCALATE UNANSWERED RESEARCH (called by WorkflowScheduler)
    // ═══════════════════════════════════════════════════════════
    @Transactional(readOnly = true)
    public List<String> findUnansweredResearch() {
        return requestRepository.findIdsOfUnansweredResearch(LocalDateTime.now().minus(SUPERVISOR_DEADLINE));
    }

    /** Tells the HOD they may decide now. The ESCALATED entry shows it in the history and stops a second email. */
    public void escalateToHead(String requestId) {
        Request request = requestRepository.lockById(requestId)
                .orElseThrow(() -> new ResourceNotFoundException("Request", "id", requestId));
        // It may have been decided, or escalated by another server, since the list was read
        if (!PENDING_STATUSES.contains(request.getStatus())
                || currentDecisions(request).stream().anyMatch(a -> a.getDecision() == ApprovalDecision.ESCALATED)) {
            return;
        }

        approvalRepository.save(RequestApproval.builder()
                .request(request)
                .approvalStage(RequestApproval.ApprovalStage.SUPERVISORRECOMMENDATION)
                .actorId(SYSTEM_ACTOR)
                .actorRole("SYSTEM")
                .action(RequestApproval.ApprovalAction.RECOMMEND)
                .decision(ApprovalDecision.ESCALATED)
                .reason("The supervisor has not answered within " + SUPERVISOR_DEADLINE.toHours() + " hours")
                .decidedAt(LocalDateTime.now())
                .build());
        auditService.record(AuditAction.UPDATE, "Request", requestId, Map.of("escalatedTo", "HEADOFDEPARTMENT"));
        notificationService.notifyEscalated(request, userRepository.findActiveByDepartmentAndRole(
                request.getDepartment().getDepartmentId(), User.Role.HEADOFDEPARTMENT));
        log.info("[ESCALATION] {} may now be decided by the HOD", requestId);
    }

    /** Empty when nobody is named, or the named person is inactive or lacks the role for the stage. */
    private Optional<User> assignedApprover(Request request, RequestApproval.ApprovalStage stage) {
        User named = switch (stage) {
            case LECTURERAPPROVAL -> request.getRequestType() == Request.RequestType.COURSEWORK
                    ? (request.getCourse() != null ? request.getCourse().getLecturer() : null)
                    : request.getSupervisor();
            case SUPERVISORRECOMMENDATION -> request.getSupervisor();
            case INSTRUCTORRECOMMENDATION -> request.getInstructor();
            default -> null;
        };
        return Optional.ofNullable(named)
                .filter(user -> user.getStatus() == User.Status.ACTIVE)
                .filter(user -> rolesFor(stage).contains(user.getRole()));
    }

    private static Set<User.Role> rolesFor(RequestApproval.ApprovalStage stage) {
        return switch (stage) {
            case LECTURERAPPROVAL, SUPERVISORRECOMMENDATION ->
                    Set.of(User.Role.LECTURER, User.Role.APPOINTEDLECTURER);
            case APPOINTEDLECTURERAPPROVAL -> Set.of(User.Role.APPOINTEDLECTURER);
            case HODEMERGENCYAPPROVAL      -> Set.of(User.Role.HEADOFDEPARTMENT);
            case INSTRUCTORRECOMMENDATION  -> Set.of(User.Role.INSTRUCTOR);
            case TOAVAILABILITYCHECK       -> Set.of(User.Role.TECHNICALOFFICER);
            case DEPARTMENTADMINREVIEW     -> Set.of(User.Role.DEPARTMENTADMIN);
        };
    }

    // ═══════════════════════════════════════════════════════════
    //  9. PUBLIC REQUEST LOOKUP (used by ApprovalController)
    // ═══════════════════════════════════════════════════════════
    public Request findRequestPublic(String requestId) {
        return findRequestOrThrow(requestId);
    }

    // ───────────────────────────────────────────────────────────
    //  PRIVATE HELPERS
    // ───────────────────────────────────────────────────────────

    /** Decisions made since the request was last submitted. Submitting it again starts the approvals over. */
    private List<RequestApproval> currentDecisions(Request request) {
        return approvalRepository.findByRequestRequestIdOrderByDecidedAtAsc(request.getRequestId()).stream()
                .filter(a -> request.getSubmittedAt() == null || !a.getDecidedAt().isBefore(request.getSubmittedAt()))
                .toList();
    }

    private void requireAnItemLeft(String requestId) {
        boolean noneLeft = requestItemRepository.findByRequestRequestIdOrderByRequestItemIdAsc(requestId).stream()
                .allMatch(item -> Integer.valueOf(0).equals(item.getQuantityApproved()));
        if (noneLeft) {
            throw new BadRequestException("At least one item must remain; reject the request instead");
        }
    }

    private static AuditAction auditActionFor(ApprovalDecision decision) {
        return switch (decision) {
            case APPROVED, RECOMMENDED -> AuditAction.APPROVE;
            case REJECTED -> AuditAction.REJECT;
            default -> AuditAction.UPDATE;
        };
    }

    private List<Request> findPendingByDepartment(UUID departmentId) {
        return requestRepository
                .findByDepartmentDepartmentIdAndStatusInOrderByEmergencyDescPriorityLevelAscSubmittedAtAsc(
                        departmentId, PENDING_STATUSES);
    }

    private void advanceWorkflowState(Request request,
                                       RequestApproval.ApprovalStage completedStage,
                                       ApprovalDecision decision) {
        if (decision == ApprovalDecision.REJECTED) {
            request.setStatus(Request.RequestStatus.REJECTED);
            request.setRejectionReason("Rejected at stage: " + completedStage.name());
            requestRepository.save(request);
            return;
        }

        if (decision == ApprovalDecision.MODIFIED) {
            request.setStatus(Request.RequestStatus.MODIFICATIONPROPOSED);
            requestRepository.save(request);
            return;
        }

        switch (request.getRequestType()) {
            case COURSEWORK:
                finalizeApproval(request);
                break;
            case RESEARCH:
                if (completedStage == RequestApproval.ApprovalStage.SUPERVISORRECOMMENDATION)
                    finalizeApproval(request);
                break;
            case EXTRACURRICULAR:
                if (completedStage == RequestApproval.ApprovalStage.HODEMERGENCYAPPROVAL)
                    finalizeApproval(request);
                break;
            case PERSONAL:
                RequestApproval.ApprovalStage nextStage = determineNextStage(request);
                if (nextStage == RequestApproval.ApprovalStage.TOAVAILABILITYCHECK) {
                    finalizeApproval(request);
                } else {
                    request.setStatus(Request.RequestStatus.PENDINGAPPROVAL);
                    requestRepository.save(request);
                }
                break;
            case LABSESSION:
                if (completedStage == RequestApproval.ApprovalStage.TOAVAILABILITYCHECK)
                    finalizeApproval(request);
                break;
        }
    }

    private void finalizeApproval(Request request) {
        request.setStatus(Request.RequestStatus.APPROVED);
        request.setApprovedAt(LocalDateTime.now());

        List<RequestItem> items = requestItemRepository
                .findByRequestRequestIdOrderByRequestItemIdAsc(request.getRequestId());
        items.forEach(item -> {
            if (item.getQuantityApproved() == null)
                item.setQuantityApproved(item.getQuantityRequested());
            item.setStatus(RequestItem.ItemStatus.APPROVED);
        });
        requestItemRepository.saveAll(items);
        requestRepository.save(request);
    }

    private void processItemModifications(String requestId,
                                           List<ApprovalDecisionDTO.ItemQuantityModification> mods) {
        mods.forEach(mod -> {
            RequestItem item = requestItemRepository.findById(mod.getRequestItemId())
                    .orElseThrow(() -> new ResourceNotFoundException(
                            "RequestItem", "id", mod.getRequestItemId()));
            if (!item.getRequest().getRequestId().equals(requestId))
                throw new BadRequestException("Item does not belong to this request");
            if (mod.getApprovedQuantity() > item.getQuantityRequested())
                throw new BadRequestException(
                        "Approved quantity cannot exceed requested quantity for item "
                        + mod.getRequestItemId());
            item.setQuantityApproved(mod.getApprovedQuantity());
        });
    }

    private void validateRequestPendingState(Request request) {
        if (!PENDING_STATUSES.contains(request.getStatus()))
            throw new BadRequestException(
                    "Request is not in a pending state. Current: " + request.getStatus());
    }

    private void validateCurrentStage(Request request, RequestApproval.ApprovalStage stage) {
        RequestApproval.ApprovalStage current = determineNextStage(request);
        if (stage != current)
            throw new BadRequestException(
                    "Request is waiting at stage " + current + ", not " + stage);
    }

    private ApprovalDecision mapActionToDecision(RequestApproval.ApprovalAction action) {
        return switch (action) {
            case APPROVE   -> ApprovalDecision.APPROVED;
            case RECOMMEND -> ApprovalDecision.RECOMMENDED;
            case REJECT    -> ApprovalDecision.REJECTED;
            case MODIFY    -> ApprovalDecision.MODIFIED;
            case REVERSE   -> throw new BadRequestException("Reversing a decision is not supported");
        };
    }

    private ApprovalQueueItemDTO mapToQueueItem(Request request, RequestApproval.ApprovalStage stage) {
        List<RequestItem> items = requestItemRepository
                .findByRequestRequestIdOrderByRequestItemIdAsc(request.getRequestId());
        List<RequestApproval> history = approvalRepository
                .findByRequestRequestIdOrderByDecidedAtAsc(request.getRequestId());

        LocalDateTime slaDeadline = request.getSubmittedAt() != null && request.getSlaHours() != null
                ? request.getSubmittedAt().plusHours(request.getSlaHours())
                : null;

        return ApprovalQueueItemDTO.builder()
                .requestId(request.getRequestId())
                .requestType(request.getRequestType())
                .studentName(request.getStudent().getFirstName() + " "
                             + request.getStudent().getLastName())
                .studentIndexNumber(request.getStudent().getIndexNumber())
                .departmentName(request.getDepartment().getName())
                .courseName(request.getCourse() != null
                        ? request.getCourse().getCourseName() : null)
                .description(request.getDescription())
                .priorityLevel(request.getPriorityLevel())
                .emergency(request.getEmergency())
                .emergencyJustification(request.getEmergencyJustification())
                .fromDateTime(request.getFromDateTime())
                .toDateTime(request.getToDateTime())
                .submittedAt(request.getSubmittedAt())
                .slaHours(request.getSlaHours())
                .slaDeadline(slaDeadline)
                .slaBreached(slaDeadline != null && LocalDateTime.now().isAfter(slaDeadline))
                .currentStatus(request.getStatus())
                .pendingStage(stage.name())
                .currentStage(stage.name())
                .totalItems(items.size())
                .totalQuantity(items.stream().mapToInt(RequestItem::getQuantityRequested).sum())
                .equipmentNames(items.stream()
                        .map(i -> i.getEquipment().getName())
                        .collect(Collectors.toList()))
                .approvalHistory(history.stream()
                        .map(ra -> {
                            User actor = userRepository.findById(ra.getActorId()).orElse(null);
                            return mapToApprovalResponse(ra, actor);
                        })
                        .collect(Collectors.toList()))
                .build();
    }

    private ApprovalResponseDTO mapToApprovalResponse(RequestApproval ra, User actor) {
        return ApprovalResponseDTO.builder()
                .approvalId(ra.getApprovalId())
                .requestId(ra.getRequest().getRequestId())
                .approvalStage(ra.getApprovalStage())
                .approvalStageName(formatStageName(ra.getApprovalStage()))
                .actorId(ra.getActorId())
                .actorName(actor != null
                        ? actor.getFirstName() + " " + actor.getLastName() : "System")
                .actorEmail(actor != null ? actor.getEmail() : "system@equiphub.com")
                .actorRole(ra.getActorRole())
                .action(ra.getAction())
                .decision(ra.getDecision())
                .reason(ra.getReason())
                .comments(ra.getComments())
                .decidedAt(ra.getDecidedAt())
                .build();
    }

    private String formatStageName(RequestApproval.ApprovalStage stage) {
        return switch (stage) {
            case LECTURERAPPROVAL          -> "Lecturer Approval";
            case SUPERVISORRECOMMENDATION  -> "Supervisor Recommendation";
            case HODEMERGENCYAPPROVAL      -> "HOD Approval";
            case INSTRUCTORRECOMMENDATION  -> "Lab Instructor Observation";
            case TOAVAILABILITYCHECK       -> "TO Availability Check";
            case DEPARTMENTADMINREVIEW     -> "Department Admin Review";
            case APPOINTEDLECTURERAPPROVAL -> "Appointed Lecturer Approval";
        };
    }

    private Request findRequestOrThrow(String requestId) {
        return requestRepository.findById(requestId)
                .orElseThrow(() -> new ResourceNotFoundException("Request", "id", requestId));
    }

    private User findUserOrThrow(UUID userId) {
        return userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User", "id", userId));
    }
}
