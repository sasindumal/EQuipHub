package com.equiphub.api.workflow;

import com.equiphub.api.model.Department;
import com.equiphub.api.model.Equipment;
import com.equiphub.api.model.User;
import com.equiphub.api.support.ApiIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static com.equiphub.api.model.User.Role.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class WorkflowNotificationTest extends ApiIntegrationTest {

    private Department dept;
    private User student;
    private User lecturer;
    private Equipment scope;

    @BeforeEach
    void setUp() {
        dept = department();
        student = user(STUDENT, dept);
        lecturer = user(LECTURER, dept);
        scope = equipment(dept, 20);
    }

    private void verifyEmail(User to, String subjectPart) {
        verify(emailService).sendEmail(eq(to.getEmail()), contains(subjectPart), anyString());
    }

    @Test
    void approverThenStudentThenBorrowerAreEmailedAsTheRequestProgresses() throws Exception {
        String id = submitted("RESEARCH", student, scope, 1, Map.of("supervisorId", lecturer.getUserId()));
        verifyEmail(lecturer, "New Equipment Request " + id);

        decide(lecturer, id, "SUPERVISORRECOMMENDATION", "APPROVE").andExpect(status().isOk());
        verifyEmail(student, id + " APPROVED");

        User officer = user(TECHNICALOFFICER, dept);
        int item = request(student, id).at("/items/0/requestItemId").asInt();
        post(officer, "/inspections/issue", Map.of("requestId", id, "items",
                List.of(Map.of("requestItemId", item, "quantityToIssue", 1, "conditionBefore", 100))));
        verifyEmail(student, "Checked Out");
        post(officer, "/inspections/return", Map.of("requestId", id, "items",
                List.of(Map.of("requestItemId", item, "quantityReturned", 1, "conditionAfter", 100))));
        verifyEmail(student, "Returned");
    }

    @Test
    void nextApproverIsEmailedWhenAPersonalRequestAdvances() throws Exception {
        User hod = user(HEADOFDEPARTMENT, dept);
        String id = submitted("PERSONAL", student, scope, 1, Map.of());
        verify(emailService, never()).sendEmail(eq(hod.getEmail()), anyString(), anyString());

        decide(lecturer, id, "LECTURERAPPROVAL", "RECOMMEND").andExpect(status().isOk());

        verifyEmail(hod, id);
    }

    @Test
    void autoApprovalEmailsTheStudentAndNotTheLecturer() throws Exception {
        submitted("COURSEWORK", student, scope, 1, Map.of("courseId", course(dept, lecturer)));

        verifyEmail(student, "Auto-Approved");
        verify(emailService, never()).sendEmail(eq(lecturer.getEmail()), anyString(), anyString());
    }

    @Test
    void penaltyAndAppealDecisionsAreEmailed() throws Exception {
        User hod = user(HEADOFDEPARTMENT, dept);
        String requestId = draft(student, requestBody("PERSONAL", student, scope, 1, Map.of()));
        int id = read(post(hod, "/penalties", Map.of("requestId", requestId, "studentId", student.getUserId(),
                "penaltyType", "LATERETURN", "points", 5, "reason", "late"))).get("penaltyId").asInt();
        post(hod, "/penalties/" + id + "/approve", null).andExpect(status().isOk());
        verifyEmail(student, "Penalty Issued");

        post(student, "/penalties/appeals", Map.of("penaltyId", id, "appealReason", "please"));
        post(hod, "/penalties/appeals/" + id + "/decide", Map.of("decision", "REJECTED")).andExpect(status().isOk());
        verifyEmail(student, "Appeal Decision");
    }

    @Test
    void userSuppliedTextIsEscapedInEmails() throws Exception {
        student.setFirstName("<img src=x>");
        users.save(student);

        submitted("RESEARCH", student, scope, 1, Map.of("supervisorId", lecturer.getUserId()));

        verify(emailService).sendEmail(eq(lecturer.getEmail()), anyString(),
                argThat(html -> html.contains("&lt;img") && !html.contains("<img")));
    }
}
