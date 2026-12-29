package com.equiphub.api.workflow;

import com.equiphub.api.model.Department;
import com.equiphub.api.model.Equipment;
import com.equiphub.api.model.User;
import com.equiphub.api.repository.RequestRepository;
import com.equiphub.api.support.ApiIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static com.equiphub.api.model.User.Role.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ApprovalWorkflowTest extends ApiIntegrationTest {

    @Autowired private RequestRepository requests;

    private Department dept;
    private User student;
    private User lecturer;
    private Equipment scope;

    @BeforeEach
    void setUp() {
        dept = department();
        student = user(STUDENT, dept);
        lecturer = user(LECTURER, dept);
        scope = equipment(dept, 50);
    }

    private List<String> queue(User as) throws Exception {
        return read(get(as, "/approvals/my-queue").andExpect(status().isOk())).findValuesAsText("requestId")
                .stream().distinct().toList();
    }

    private String statusOf(String requestId) throws Exception {
        return request(student, requestId).get("status").asText();
    }

    // ── Queue ────────────────────────────────────────────────────

    @Test
    void courseworkWithoutCourseLecturerReachesEveryLecturerInTheDepartmentOnly() throws Exception {
        String id = submitted("COURSEWORK", student, scope, 1, Map.of("courseId", course(dept, null)));

        assertThat(queue(lecturer)).containsExactly(id);
        assertThat(queue(user(APPOINTEDLECTURER, dept))).containsExactly(id);
        assertThat(queue(user(LECTURER, department()))).isEmpty();
        assertThat(queue(user(INSTRUCTOR, dept))).isEmpty();
    }

    @Test
    void courseworkNeedingReviewGoesToTheCourseLecturerOnly() throws Exception {
        String id = submitted("COURSEWORK", student, scope, 11, Map.of("courseId", course(dept, lecturer)));
        User colleague = user(LECTURER, dept);

        assertThat(queue(lecturer)).containsExactly(id);
        assertThat(queue(colleague)).isEmpty();
        decide(colleague, id, "LECTURERAPPROVAL", "APPROVE").andExpect(status().isForbidden());
        decide(lecturer, id, "LECTURERAPPROVAL", "APPROVE").andExpect(status().isOk());
        assertThat(statusOf(id)).isEqualTo("APPROVED");
        assertThat(queue(lecturer)).isEmpty();
    }

    @Test
    void researchGoesToTheNamedSupervisorEvenFromAnotherDepartment() throws Exception {
        User supervisor = user(LECTURER, department());
        String id = submitted("RESEARCH", student, scope, 1, Map.of("supervisorId", supervisor.getUserId()));

        assertThat(queue(supervisor)).containsExactly(id);
        assertThat(queue(lecturer)).isEmpty();
        decide(lecturer, id, "SUPERVISORRECOMMENDATION", "APPROVE").andExpect(status().isForbidden());
        decide(supervisor, id, "SUPERVISORRECOMMENDATION", "APPROVE").andExpect(status().isOk());
        assertThat(statusOf(id)).isEqualTo("APPROVED");
    }

    @Test
    void aSuspendedSupervisorDoesNotStrandTheRequest() throws Exception {
        User supervisor = user(LECTURER, dept);
        String id = submitted("RESEARCH", student, scope, 1, Map.of("supervisorId", supervisor.getUserId()));
        supervisor.setStatus(User.Status.SUSPENDED);
        users.save(supervisor);

        assertThat(queue(lecturer)).containsExactly(id);
    }

    @Test
    void queueItemsCarryTheStageUnderTheNameClientsRead() throws Exception {
        User supervisor = user(LECTURER, dept);
        submitted("RESEARCH", student, scope, 1, Map.of("supervisorId", supervisor.getUserId()));

        assertThat(read(get(supervisor, "/approvals/my-queue")).at("/0/currentStage").asText())
                .isEqualTo("SUPERVISORRECOMMENDATION");
    }

    @Test
    void personalRequestMovesThroughEachGateInOrder() throws Exception {
        User hod = user(HEADOFDEPARTMENT, dept);
        User instructor = user(INSTRUCTOR, dept);
        String id = submitted("PERSONAL", student, scope, 1, Map.of());

        assertThat(queue(hod)).isEmpty();
        decide(lecturer, id, "LECTURERAPPROVAL", "RECOMMEND").andExpect(status().isOk());
        assertThat(queue(lecturer)).isEmpty();
        assertThat(queue(hod)).containsExactly(id);
        decide(hod, id, "HODEMERGENCYAPPROVAL", "APPROVE").andExpect(status().isOk());
        assertThat(queue(instructor)).containsExactly(id);
        decide(instructor, id, "INSTRUCTORRECOMMENDATION", "RECOMMEND").andExpect(status().isOk());

        assertThat(request(student, id).get("status").asText()).isEqualTo("APPROVED");
        assertThat(request(student, id).at("/items/0/quantityApproved").asInt()).isEqualTo(1);
    }

    @Test
    void departmentQueueAndStatsShowPendingRequests() throws Exception {
        String id = submitted("COURSEWORK", student, scope, 1, Map.of("courseId", course(dept, null)));
        User hod = user(HEADOFDEPARTMENT, dept);
        String base = "/approvals/departments/" + dept.getDepartmentId();

        assertThat(read(get(hod, base + "/queue")).at("/0/requestId").asText()).isEqualTo(id);
        var stats = read(get(hod, base + "/stats").andExpect(status().isOk()));
        assertThat(stats.get("totalPending").asInt()).isEqualTo(1);
        assertThat(stats.at("/pendingByStage/LECTURERAPPROVAL").asInt()).isEqualTo(1);
    }

    // ── Decisions ────────────────────────────────────────────────

    @Test
    void aStageThatIsNotTheCurrentOneIsRejected() throws Exception {
        String id = submitted("COURSEWORK", student, scope, 1, Map.of("courseId", course(dept, null)));

        decide(user(INSTRUCTOR, dept), id, "INSTRUCTORRECOMMENDATION", "APPROVE").andExpect(status().isBadRequest());
        assertThat(statusOf(id)).isEqualTo("PENDINGRECOMMENDATION");
    }

    @Test
    void lecturerFromAnotherDepartmentCannotDecide() throws Exception {
        String id = submitted("COURSEWORK", student, scope, 1, Map.of("courseId", course(dept, null)));

        decide(user(LECTURER, department()), id, "LECTURERAPPROVAL", "APPROVE").andExpect(status().isForbidden());
    }

    @Test
    void reverseDoesNotApproveTheRequest() throws Exception {
        String id = submitted("COURSEWORK", student, scope, 1, Map.of("courseId", course(dept, null)));

        decide(lecturer, id, "LECTURERAPPROVAL", "REVERSE").andExpect(status().isBadRequest());
        assertThat(statusOf(id)).isEqualTo("PENDINGRECOMMENDATION");
    }

    // ── Auto-approval ────────────────────────────────────────────

    @Test
    void eligibleCourseworkIsApprovedOnSubmit() throws Exception {
        String id = draft(student, requestBody("COURSEWORK", student, scope, 2,
                Map.of("courseId", course(dept, lecturer))));

        var response = read(post(student, "/requests/" + id + "/submit", null).andExpect(status().isOk()));

        assertThat(response.at("/data/status").asText()).isEqualTo("APPROVED");
        assertThat(statusOf(id)).isEqualTo("APPROVED");
    }

    @Test
    void courseworkIsNotAutoApprovedWhenTheCourseHasNoLecturer() throws Exception {
        String id = submitted("COURSEWORK", student, scope, 1, Map.of("courseId", course(dept, null)));

        assertThat(statusOf(id)).isEqualTo("PENDINGRECOMMENDATION");
    }

    @Test
    void courseworkIsNotAutoApprovedWhenTheDepartmentTurnedItOff() throws Exception {
        User system = user(SYSTEMADMIN, null);
        String config = "/admin/config/" + dept.getDepartmentId();
        post(system, config + "/initialize", null).andExpect(status().isCreated());
        call(system, HttpMethod.PUT, config, Map.of("autoApprovalEnabled", false)).andExpect(status().isOk());

        String id = submitted("COURSEWORK", student, scope, 1, Map.of("courseId", course(dept, lecturer)));

        assertThat(statusOf(id)).isEqualTo("PENDINGRECOMMENDATION");
        assertThat(queue(lecturer)).containsExactly(id);
    }

    @Test
    void issuedItemsStillCountTowardsTheSemesterLimit() throws Exception {
        String courseId = course(dept, lecturer);
        String first = submitted("COURSEWORK", student, scope, 10, Map.of("courseId", courseId));
        int item = request(student, first).at("/items/0/requestItemId").asInt();
        post(user(TECHNICALOFFICER, dept), "/inspections/issue", Map.of("requestId", first, "items",
                List.of(Map.of("requestItemId", item, "quantityToIssue", 10, "conditionBefore", 100))))
                .andExpect(status().is2xxSuccessful());

        String second = submitted("COURSEWORK", student, equipment(dept, 50), 6, Map.of("courseId", courseId));

        assertThat(statusOf(second)).isEqualTo("PENDINGRECOMMENDATION");
    }

    @Test
    void courseLecturerMustBeALecturer() throws Exception {
        String courseId = course(dept, null);

        call(user(DEPARTMENTADMIN, dept), HttpMethod.PUT, "/courses/" + courseId,
                Map.of("lecturerId", student.getUserId())).andExpect(status().isBadRequest());
        var updated = read(call(user(DEPARTMENTADMIN, dept), HttpMethod.PUT, "/courses/" + courseId,
                Map.of("lecturerId", lecturer.getUserId())).andExpect(status().isOk()));
        assertThat(updated.get("lecturerId").asText()).isEqualTo(lecturer.getUserId().toString());
    }

    // ── SLA and error reporting ──────────────────────────────────

    @Test
    void slaBreachedEndpointWorksAndIsLimitedToTheCallersDepartment() throws Exception {
        String id = submitted("COURSEWORK", student, scope, 1, Map.of("courseId", course(dept, null)));
        backdateSubmission(id);

        assertThat(read(get(user(HEADOFDEPARTMENT, dept), "/requests/sla-breached").andExpect(status().isOk()))
                .at("/data/count").asInt()).isEqualTo(1);
        assertThat(read(get(user(HEADOFDEPARTMENT, department()), "/requests/sla-breached"))
                .at("/data/count").asInt()).isZero();
    }

    private void backdateSubmission(String id) {
        var request = requests.findById(id).orElseThrow();
        request.setSubmittedAt(LocalDateTime.now().minusHours(49));
        requests.save(request);
    }

    @Test
    void unavailableQuantityIsReportedAsABadRequestWithTheReason() throws Exception {
        String id = draft(student, requestBody("PERSONAL", student, equipment(dept, 1), 2, Map.of()));

        var result = post(student, "/requests/" + id + "/submit", null).andExpect(status().isBadRequest());
        assertThat(read(result).get("message").asText()).startsWith("Only 1 unit(s)");
    }

    @Test
    void unknownRequestIsNotFound() throws Exception {
        get(user(SYSTEMADMIN, null), "/requests/REQ-1999-00001").andExpect(status().isNotFound());
    }
}
