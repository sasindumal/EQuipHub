package com.equiphub.api.workflow;

import com.equiphub.api.model.Department;
import com.equiphub.api.model.Equipment;
import com.equiphub.api.model.User;
import com.equiphub.api.repository.PenaltyRepository;
import com.equiphub.api.support.ApiIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.ResultActions;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static com.equiphub.api.model.User.Role.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class BorrowingAndPenaltyTest extends ApiIntegrationTest {

    @Autowired private PenaltyRepository penalties;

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

    private String approved(Equipment equipment, int quantity) throws Exception {
        String id = submitted("RESEARCH", student, equipment, quantity, Map.of("supervisorId", lecturer.getUserId()));
        decide(lecturer, id, "SUPERVISORRECOMMENDATION", "APPROVE").andExpect(status().isOk());
        return id;
    }

    private int itemId(String requestId, int index) throws Exception {
        return request(student, requestId).at("/items/" + index + "/requestItemId").asInt();
    }

    private ResultActions tryIssue(String requestId, int item, int quantity) throws Exception {
        return post(officer, "/inspections/issue", Map.of("requestId", requestId, "items",
                List.of(Map.of("requestItemId", item, "quantityToIssue", quantity, "conditionBefore", 100))));
    }

    private void issue(String requestId, int item, int quantity) throws Exception {
        tryIssue(requestId, item, quantity).andExpect(status().is2xxSuccessful());
    }

    private ResultActions tryGiveBack(String requestId, int item, int quantity, int damage) throws Exception {
        return post(officer, "/inspections/return", Map.of("requestId", requestId, "items",
                List.of(Map.of("requestItemId", item, "quantityReturned", quantity,
                        "conditionAfter", 100, "damageLevel", damage))));
    }

    private void giveBack(String requestId, int item, int quantity, int damage) throws Exception {
        tryGiveBack(requestId, item, quantity, damage).andExpect(status().is2xxSuccessful());
    }

    private String statusOf(String requestId) throws Exception {
        return request(student, requestId).get("status").asText();
    }

    private Equipment.EquipmentStatus statusOf(Equipment equipment) {
        return equipmentRepository.findById(equipment.getEquipmentId()).orElseThrow().getStatus();
    }

    /** Issues and confirms a penalty, returning its id. */
    private int penalty(int points) throws Exception {
        String requestId = draft(student, requestBody("PERSONAL", student, equipment(dept, 5), 1, Map.of()));
        int id = read(post(hod, "/penalties", Map.of("requestId", requestId, "studentId", student.getUserId(),
                "penaltyType", "LATERETURN", "points", points, "reason", "late"))
                .andExpect(status().isCreated())).get("penaltyId").asInt();
        post(hod, "/penalties/" + id + "/approve", null).andExpect(status().isOk());
        return id;
    }

    private int activePoints() throws Exception {
        return read(get(student, "/penalties/my/summary")).get("totalActivePoints").asInt();
    }

    // ── Issue and return ─────────────────────────────────────────

    @Test
    void equipmentStaysAvailableUntilEveryUnitIsIssued() throws Exception {
        Equipment scope = equipment(dept, 3);
        String first = approved(scope, 1);
        String second = approved(scope, 2);

        issue(first, itemId(first, 0), 1);
        assertThat(statusOf(scope)).isEqualTo(Equipment.EquipmentStatus.AVAILABLE);
        issue(second, itemId(second, 0), 2);
        assertThat(statusOf(scope)).isEqualTo(Equipment.EquipmentStatus.INUSE);
        giveBack(first, itemId(first, 0), 1, 0);
        assertThat(statusOf(scope)).isEqualTo(Equipment.EquipmentStatus.AVAILABLE);
    }

    @Test
    void damageFoundInAnEarlierPartialReturnIsNotForgotten() throws Exception {
        Equipment one = equipment(dept, 1);
        Equipment two = equipment(dept, 1);
        String id = submitted("RESEARCH", student, one, 1, Map.of("supervisorId", lecturer.getUserId(),
                "items", List.of(Map.of("equipmentId", one.getEquipmentId(), "quantityRequested", 1),
                        Map.of("equipmentId", two.getEquipmentId(), "quantityRequested", 1))));
        decide(lecturer, id, "SUPERVISORRECOMMENDATION", "APPROVE").andExpect(status().isOk());
        int a = itemId(id, 0);
        int b = itemId(id, 1);
        post(officer, "/inspections/issue", Map.of("requestId", id, "items", List.of(
                Map.of("requestItemId", a, "quantityToIssue", 1, "conditionBefore", 100),
                Map.of("requestItemId", b, "quantityToIssue", 1, "conditionBefore", 100))))
                .andExpect(status().is2xxSuccessful());

        giveBack(id, a, 1, 2);
        assertThat(request(student, id).get("status").asText()).isEqualTo("INUSE");
        giveBack(id, b, 1, 0);
        assertThat(request(student, id).get("status").asText()).isEqualTo("PENALTYASSESSED");
    }

    @Test
    void requestStaysOpenUntilEveryUnitIsReturned() throws Exception {
        Equipment scope = equipment(dept, 3);
        String id = approved(scope, 3);
        int item = itemId(id, 0);
        issue(id, item, 3);

        giveBack(id, item, 1, 0);
        assertThat(statusOf(id)).isEqualTo("INUSE");
        assertThat(statusOf(scope)).isEqualTo(Equipment.EquipmentStatus.AVAILABLE);
        tryGiveBack(id, item, 3, 0).andExpect(status().isBadRequest());

        giveBack(id, item, 2, 0);
        assertThat(statusOf(id)).isEqualTo("RETURNED");
        assertThat(request(student, id).at("/items/0/quantityReturned").asInt()).isEqualTo(3);
    }

    @Test
    void damageToTheFirstUnitsReturnedStillCountsWhenTheRestComeBackIntact() throws Exception {
        String id = approved(equipment(dept, 3), 3);
        int item = itemId(id, 0);
        issue(id, item, 3);

        giveBack(id, item, 1, 2);
        giveBack(id, item, 2, 0);

        assertThat(statusOf(id)).isEqualTo("PENALTYASSESSED");
    }

    @Test
    void remainingItemsCanBeIssuedOnALaterVisit() throws Exception {
        Equipment one = equipment(dept, 1);
        Equipment two = equipment(dept, 1);
        String id = submitted("RESEARCH", student, one, 1, Map.of("supervisorId", lecturer.getUserId(),
                "items", List.of(Map.of("equipmentId", one.getEquipmentId(), "quantityRequested", 1),
                        Map.of("equipmentId", two.getEquipmentId(), "quantityRequested", 1))));
        decide(lecturer, id, "SUPERVISORRECOMMENDATION", "APPROVE").andExpect(status().isOk());

        issue(id, itemId(id, 0), 1);
        issue(id, itemId(id, 1), 1);
        giveBack(id, itemId(id, 0), 1, 0);

        tryIssue(id, itemId(id, 0), 1).andExpect(status().isBadRequest());
        assertThat(statusOf(id)).isEqualTo("INUSE");
    }

    @Test
    void impossibleQuantitiesAreRefused() throws Exception {
        String id = submitted("RESEARCH", student, equipment(dept, 5), 3, Map.of("supervisorId", lecturer.getUserId()));
        int item = itemId(id, 0);
        String decision = "/approvals/requests/" + id + "/decide?stage=SUPERVISORRECOMMENDATION";

        post(lecturer, decision, Map.of("action", "APPROVE", "itemModifications",
                List.of(Map.of("requestItemId", item, "approvedQuantity", -4)))).andExpect(status().isBadRequest());
        post(lecturer, decision, Map.of("action", "APPROVE", "itemModifications",
                List.of(Map.of("requestItemId", item)))).andExpect(status().isBadRequest());
        decide(lecturer, id, "SUPERVISORRECOMMENDATION", "APPROVE").andExpect(status().isOk());

        tryIssue(id, item, -5).andExpect(status().isBadRequest());
        issue(id, item, 3);
        tryGiveBack(id, item, -1, 0).andExpect(status().isBadRequest());
    }

    @Test
    void equipmentCannotBeRetiredWhileSomeUnitsAreOut() throws Exception {
        Equipment scope = equipment(dept, 3);
        String id = approved(scope, 1);
        issue(id, itemId(id, 0), 1);
        String path = "/equipment/" + scope.getEquipmentId();

        call(officer, HttpMethod.DELETE, path, null).andExpect(status().isBadRequest());
        giveBack(id, itemId(id, 0), 1, 0);
        call(officer, HttpMethod.DELETE, path, null).andExpect(status().isOk());
    }

    // ── Borrowing restriction ────────────────────────────────────

    @Test
    void restrictedStudentCannotCreateOrSubmit() throws Exception {
        Map<String, Object> body = requestBody("PERSONAL", student, equipment(dept, 5), 1, Map.of());
        String earlierDraft = draft(student, body);
        penalty(30);

        var result = post(student, "/requests", body).andExpect(status().isBadRequest());
        assertThat(read(result).get("message").asText()).contains("penalty points");
        post(student, "/requests/" + earlierDraft + "/submit", null).andExpect(status().isBadRequest());
    }

    @Test
    void appealingDoesNotLiftTheRestriction() throws Exception {
        appeal(penalty(30)).andExpect(status().isCreated());

        assertThat(activePoints()).isEqualTo(30);
        post(student, "/requests", requestBody("PERSONAL", student, equipment(dept, 5), 1, Map.of()))
                .andExpect(status().isBadRequest());
    }

    @Test
    void penaltyUnderAppealIsSettledByTheAppealAlone() throws Exception {
        int id = penalty(20);
        appeal(id).andExpect(status().isCreated());

        post(hod, "/penalties/" + id + "/waive?reason=ok", null).andExpect(status().isBadRequest());
        decideAppeal(id, Map.of("decision", "REJECTED"));
        post(hod, "/penalties/" + id + "/waive?reason=ok", null).andExpect(status().isOk());
        assertThat(activePoints()).isZero();
    }

    // ── Penalty arithmetic ───────────────────────────────────────

    @Test
    void partiallyWaivedPenaltyKeepsCountingItsRemainingPoints() throws Exception {
        int id = penalty(20);
        appeal(id).andExpect(status().isCreated());

        var decided = read(decideAppeal(id, Map.of("decision", "PARTIALLYWAIVED", "pointsWaived", 5)));

        assertThat(decided.get("totalPointsAfter").asInt()).isEqualTo(15);
        assertThat(activePoints()).isEqualTo(15);
    }

    @Test
    void rejectedAppealDoesNotDoubleThePoints() throws Exception {
        int id = penalty(20);
        appeal(id).andExpect(status().isCreated());

        var decided = read(decideAppeal(id, Map.of("decision", "REJECTED")));

        assertThat(decided.get("totalPointsAfter").asInt()).isEqualTo(20);
        assertThat(activePoints()).isEqualTo(20);
    }

    @Test
    void appealIsRefusedAfterSevenDays() throws Exception {
        int id = penalty(5);
        var penalty = penalties.findById(id).orElseThrow();
        penalty.setApprovedAt(LocalDateTime.now().minusDays(8));
        penalties.save(penalty);

        appeal(id).andExpect(status().isBadRequest());
    }

    private ResultActions appeal(int id) throws Exception {
        return post(student, "/penalties/appeals", Map.of("penaltyId", id, "appealReason", "please"));
    }

    private ResultActions decideAppeal(int id, Map<String, Object> body)
            throws Exception {
        return post(hod, "/penalties/appeals/" + id + "/decide", body).andExpect(status().isOk());
    }
}
