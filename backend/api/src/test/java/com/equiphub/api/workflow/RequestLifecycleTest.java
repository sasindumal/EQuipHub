package com.equiphub.api.workflow;

import com.equiphub.api.model.Department;
import com.equiphub.api.model.Equipment;
import com.equiphub.api.model.Penalty;
import com.equiphub.api.model.Request;
import com.equiphub.api.model.User;
import com.equiphub.api.repository.PenaltyRepository;
import com.equiphub.api.repository.RequestRepository;
import com.equiphub.api.service.WorkflowScheduler;
import com.equiphub.api.support.ApiIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static com.equiphub.api.model.User.Role.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Overdue loans, withdrawn and returned-for-changes requests, and approvals nobody answered. */
class RequestLifecycleTest extends ApiIntegrationTest {

    @Autowired private RequestRepository requests;
    @Autowired private PenaltyRepository penalties;
    @Autowired private WorkflowScheduler scheduler;

    private Department dept;
    private User student;
    private User lecturer;
    private User hod;
    private User officer;

    @BeforeEach
    void setUp() {
        dept = department();
        student = user(STUDENT, dept);
        lecturer = user(LECTURER, dept);
        hod = user(HEADOFDEPARTMENT, dept);
        officer = user(TECHNICALOFFICER, dept);
    }

    private String research(Equipment equipment, int quantity) throws Exception {
        return submitted("RESEARCH", student, equipment, quantity, Map.of("supervisorId", lecturer.getUserId()));
    }

    private String approved(Equipment equipment, int quantity) throws Exception {
        String id = research(equipment, quantity);
        decide(lecturer, id, "SUPERVISORRECOMMENDATION", "APPROVE").andExpect(status().isOk());
        return id;
    }

    private int itemId(String requestId, int index) throws Exception {
        return request(student, requestId).at("/items/" + index + "/requestItemId").asInt();
    }

    private ResultActions issue(String requestId, int item, int quantity) throws Exception {
        return post(officer, "/inspections/issue", Map.of("requestId", requestId, "items",
                List.of(Map.of("requestItemId", item, "quantityToIssue", quantity, "conditionBefore", 100))));
    }

    private ResultActions giveBack(String requestId, int item, int quantity) throws Exception {
        return post(officer, "/inspections/return", Map.of("requestId", requestId, "items",
                List.of(Map.of("requestItemId", item, "quantityReturned", quantity, "conditionAfter", 100))));
    }

    /** An approved request whose only item has been handed out. */
    private String onLoan(Equipment equipment, int quantity) throws Exception {
        String id = approved(equipment, quantity);
        issue(id, itemId(id, 0), quantity).andExpect(status().is2xxSuccessful());
        return id;
    }

    private void edit(String requestId, Consumer<Request> change) {
        Request request = requests.findById(requestId).orElseThrow();
        change.accept(request);
        requests.save(request);
    }

    private void due(String requestId, LocalDateTime when) {
        edit(requestId, request -> {
            request.setFromDateTime(when.minusDays(1));
            request.setToDateTime(when);
        });
    }

    private String statusOf(String requestId) throws Exception {
        return request(student, requestId).get("status").asText();
    }

    private ResultActions submit(String requestId) throws Exception {
        return post(student, "/requests/" + requestId + "/submit", null);
    }

    private ResultActions cancel(String requestId) throws Exception {
        return post(student, "/requests/" + requestId + "/cancel", null);
    }

    // ── Overdue loans ────────────────────────────────────────────

    @Test
    void equipmentKeptPastItsReturnDateBecomesOverdueAndTheStudentIsToldOnce() throws Exception {
        String late = onLoan(equipment(dept, 1), 1);
        String onTime = onLoan(equipment(dept, 1), 1);
        due(late, LocalDateTime.now().minusHours(1));

        scheduler.run();
        scheduler.run();

        assertThat(statusOf(late)).isEqualTo("OVERDUE");
        assertThat(statusOf(onTime)).isEqualTo("INUSE");
        verify(emailService, times(1)).sendEmail(eq(student.getEmail()), contains("Overdue"), contains(late));
    }

    @Test
    void lateReturnProposesAPenaltyForEachDayLate() throws Exception {
        String id = onLoan(equipment(dept, 1), 1);
        due(id, LocalDate.now().minusDays(3).atTime(17, 0));
        scheduler.run();

        giveBack(id, itemId(id, 0), 1).andExpect(status().is2xxSuccessful());

        assertThat(statusOf(id)).isEqualTo("PENALTYASSESSED");
        assertThat(penalties.findByRequestRequestId(id)).singleElement().satisfies(penalty -> {
            assertThat(penalty.getPenaltyType()).isEqualTo(Penalty.PenaltyType.LATERETURN);
            assertThat(penalty.getStatus()).as("a person still confirms it").isEqualTo(Penalty.PenaltyStatus.PENDING);
            assertThat(penalty.getPoints()).isEqualTo(30);
        });
    }

    @Test
    void latePenaltyUsesTheDepartmentsRate() throws Exception {
        User system = user(SYSTEMADMIN, null);
        String config = "/admin/config/" + dept.getDepartmentId();
        post(system, config + "/initialize", null).andExpect(status().isCreated());
        put(system, config, Map.of("penaltyRateLatePtsDay", 4)).andExpect(status().isOk());
        String id = onLoan(equipment(dept, 1), 1);
        due(id, LocalDate.now().minusDays(2).atTime(17, 0));

        giveBack(id, itemId(id, 0), 1).andExpect(status().is2xxSuccessful());

        assertThat(penalties.findByRequestRequestId(id)).singleElement()
                .extracting(Penalty::getPoints).isEqualTo(8);
    }

    @Test
    void returningOnTheDueDateIsNotPenalised() throws Exception {
        String id = onLoan(equipment(dept, 1), 1);
        due(id, LocalDate.now().atStartOfDay());

        giveBack(id, itemId(id, 0), 1).andExpect(status().is2xxSuccessful());

        assertThat(statusOf(id)).isEqualTo("RETURNED");
        assertThat(penalties.findByRequestRequestId(id)).isEmpty();
    }

    @Test
    void overdueUnitsAreNotPromisedToSomeoneElse() throws Exception {
        Equipment scope = equipment(dept, 2);
        String id = onLoan(scope, 1);
        due(id, LocalDateTime.now().minusHours(1));
        String wantsBoth = draft(student, requestBody("PERSONAL", student, scope, 2, Map.of()));

        submit(wantsBoth).andExpect(status().isBadRequest());
        scheduler.run();
        submit(wantsBoth).andExpect(status().isBadRequest());

        giveBack(id, itemId(id, 0), 1).andExpect(status().is2xxSuccessful());
        submit(wantsBoth).andExpect(status().isOk());
    }

    @Test
    void returnedUnitsCanBeBookedWhileTheRestOfTheLoanIsOut() throws Exception {
        Equipment scope = equipment(dept, 2);
        String id = onLoan(scope, 2);
        String wantsOne = draft(student, requestBody("PERSONAL", student, scope, 1, Map.of()));
        submit(wantsOne).andExpect(status().isBadRequest());

        giveBack(id, itemId(id, 0), 1).andExpect(status().is2xxSuccessful());

        submit(wantsOne).andExpect(status().isOk());
    }

    @Test
    void equipmentIsNotHandedOutAfterTheLoanPeriodHasEnded() throws Exception {
        String id = approved(equipment(dept, 1), 1);
        due(id, LocalDateTime.now().minusHours(1));

        issue(id, itemId(id, 0), 1).andExpect(status().isBadRequest());
    }

    // ── Cancelling ───────────────────────────────────────────────

    @Test
    void anApprovedRequestCanBeCancelledUntilSomethingIsCollected() throws Exception {
        Equipment scope = equipment(dept, 1);
        String unwanted = approved(scope, 1);

        cancel(unwanted).andExpect(status().isOk());

        assertThat(statusOf(unwanted)).isEqualTo("CANCELLED");
        issue(unwanted, itemId(unwanted, 0), 1).andExpect(status().isBadRequest());
        String collected = onLoan(scope, 1);
        cancel(collected).andExpect(status().isBadRequest());
    }

    // ── Changes requested by an approver ─────────────────────────

    @Test
    void submittingAgainUnchangedAcceptsTheProposedQuantities() throws Exception {
        Equipment scope = equipment(dept, 5);
        Equipment probe = equipment(dept, 5);
        String id = submitted("RESEARCH", student, scope, 3, Map.of("supervisorId", lecturer.getUserId(), "items",
                List.of(Map.of("equipmentId", scope.getEquipmentId(), "quantityRequested", 3),
                        Map.of("equipmentId", probe.getEquipmentId(), "quantityRequested", 2))));
        post(lecturer, "/approvals/requests/" + id + "/decide?stage=SUPERVISORRECOMMENDATION",
                Map.of("action", "MODIFY", "reason", "one is enough", "itemModifications", List.of(
                        Map.of("requestItemId", itemId(id, 0), "approvedQuantity", 1),
                        Map.of("requestItemId", itemId(id, 1), "approvedQuantity", 0))))
                .andExpect(status().isOk());
        assertThat(statusOf(id)).isEqualTo("MODIFICATIONPROPOSED");

        submit(id).andExpect(status().isOk());

        var items = request(student, id).get("items");
        assertThat(items).hasSize(1);
        assertThat(items.at("/0/quantityRequested").asInt()).isEqualTo(1);
        decide(lecturer, id, "SUPERVISORRECOMMENDATION", "APPROVE").andExpect(status().isOk());
        assertThat(request(student, id).at("/items/0/quantityApproved").asInt()).isEqualTo(1);
    }

    @Test
    void theStudentMayEditTheRequestInstead() throws Exception {
        Equipment scope = equipment(dept, 5);
        String id = research(scope, 3);
        post(lecturer, "/approvals/requests/" + id + "/decide?stage=SUPERVISORRECOMMENDATION",
                Map.of("action", "MODIFY", "itemModifications",
                        List.of(Map.of("requestItemId", itemId(id, 0), "approvedQuantity", 1))))
                .andExpect(status().isOk());

        put(student, "/requests/" + id, Map.of("items", List.of(
                Map.of("equipmentId", scope.getEquipmentId(), "quantityRequested", 2)))).andExpect(status().isOk());
        submit(id).andExpect(status().isOk());

        assertThat(request(student, id).at("/items/0/quantityRequested").asInt()).isEqualTo(2);
        assertThat(statusOf(id)).isEqualTo("PENDINGRECOMMENDATION");
    }

    @Test
    void refusingEveryItemIsNotAProposal() throws Exception {
        String id = research(equipment(dept, 5), 3);

        post(lecturer, "/approvals/requests/" + id + "/decide?stage=SUPERVISORRECOMMENDATION",
                Map.of("action", "MODIFY", "itemModifications",
                        List.of(Map.of("requestItemId", itemId(id, 0), "approvedQuantity", 0))))
                .andExpect(status().isBadRequest());
        assertThat(statusOf(id)).isEqualTo("PENDINGRECOMMENDATION");
    }

    @Test
    void aResubmittedRequestPassesEveryApproverAgain() throws Exception {
        String id = submitted("PERSONAL", student, equipment(dept, 5), 1, Map.of());
        decide(lecturer, id, "LECTURERAPPROVAL", "RECOMMEND").andExpect(status().isOk());
        decide(hod, id, "HODEMERGENCYAPPROVAL", "MODIFY").andExpect(status().isOk());
        submit(id).andExpect(status().isOk());

        decide(hod, id, "HODEMERGENCYAPPROVAL", "APPROVE").andExpect(status().isBadRequest());
        decide(lecturer, id, "LECTURERAPPROVAL", "RECOMMEND").andExpect(status().isOk());
        decide(hod, id, "HODEMERGENCYAPPROVAL", "APPROVE").andExpect(status().isOk());
        decide(user(INSTRUCTOR, dept), id, "INSTRUCTORRECOMMENDATION", "RECOMMEND").andExpect(status().isOk());
        assertThat(statusOf(id)).isEqualTo("APPROVED");
    }

    // ── Research the supervisor has not answered ─────────────────

    private List<String> queue(User as) throws Exception {
        return read(get(as, "/approvals/my-queue").andExpect(status().isOk())).findValuesAsText("requestId")
                .stream().distinct().toList();
    }

    @Test
    void theHeadOfDepartmentMayDecideResearchLeftUnansweredFor48Hours() throws Exception {
        String id = research(equipment(dept, 1), 1);
        scheduler.run();
        assertThat(queue(hod)).isEmpty();
        decide(hod, id, "SUPERVISORRECOMMENDATION", "APPROVE").andExpect(status().isForbidden());

        edit(id, request -> request.setSubmittedAt(LocalDateTime.now().minusHours(49)));
        scheduler.run();
        scheduler.run();

        verify(emailService, times(1)).sendEmail(eq(hod.getEmail()), contains(id), anyString());
        assertThat(queue(hod)).containsExactly(id);
        assertThat(queue(lecturer)).as("the supervisor can still answer").containsExactly(id);
        assertThat(queue(user(HEADOFDEPARTMENT, department()))).isEmpty();
        decide(hod, id, "SUPERVISORRECOMMENDATION", "APPROVE").andExpect(status().isOk());
        assertThat(statusOf(id)).isEqualTo("APPROVED");
    }
}
