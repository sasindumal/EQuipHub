package com.equiphub.api.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.function.Consumer;

/** Moves requests on when a deadline passes. Safe to run on several servers at once. */
@Component
@RequiredArgsConstructor
@Slf4j
public class WorkflowScheduler {

    private final RequestService requestService;
    private final ApprovalService approvalService;

    @Scheduled(cron = "0 */15 * * * *")
    public void run() {
        forEach(requestService.findNewlyOverdue(), requestService::markOverdue);
        forEach(approvalService.findUnansweredResearch(), approvalService::escalateToHead);
    }

    /** Each request has its own transaction, so one failure does not hold up the rest. */
    private void forEach(List<String> requestIds, Consumer<String> action) {
        for (String requestId : requestIds) {
            try {
                action.accept(requestId);
            } catch (Exception ex) {
                log.error("[SCHEDULER] Could not process {}", requestId, ex);
            }
        }
    }
}
