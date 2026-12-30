package com.equiphub.api;

import com.equiphub.api.model.Department;
import com.equiphub.api.model.User;
import com.equiphub.api.support.ApiIntegrationTest;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static com.equiphub.api.model.User.Role.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AuditLogTest extends ApiIntegrationTest {

    private Department dept;
    private User student;
    private User system;

    @BeforeEach
    void setUp() {
        dept = department();
        student = user(STUDENT, dept);
        system = user(SYSTEMADMIN, null);
    }

    private JsonNode entries(String type, Object id) throws Exception {
        return read(get(system, "/admin/audit-log?entityType=" + type + "&entityId=" + id)
                .andExpect(status().isOk())).at("/data/entries");
    }

    @Test
    void eachStepOfARequestIsRecordedWithWhoTookIt() throws Exception {
        User lecturer = user(LECTURER, dept);
        String id = submitted("RESEARCH", student, equipment(dept, 1), 1, Map.of("supervisorId", lecturer.getUserId()));
        decide(lecturer, id, "SUPERVISORRECOMMENDATION", "APPROVE").andExpect(status().isOk());

        JsonNode entries = entries("Request", id);

        assertThat(entries.findValuesAsText("action")).as("newest first").containsExactly("APPROVE", "UPDATE", "CREATE");
        assertThat(entries.at("/0/userId").asText()).isEqualTo(lecturer.getUserId().toString());
        assertThat(entries.at("/0/ipAddress").asText()).isEqualTo("127.0.0.1");
        assertThat(entries.at("/0/changes").asText()).contains("SUPERVISORRECOMMENDATION");
        assertThat(entries.at("/2/userId").asText()).isEqualTo(student.getUserId().toString());
    }

    @Test
    void refusedActionsLeaveNoEntry() throws Exception {
        String id = draft(student, requestBody("PERSONAL", student, equipment(dept, 1), 2, Map.of()));

        post(student, "/requests/" + id + "/submit", null).andExpect(status().isBadRequest());

        assertThat(entries("Request", id).findValuesAsText("action")).containsExactly("CREATE");
    }

    @Test
    void passwordResetsAreRecordedWithoutThePassword() throws Exception {
        post(system, "/users/" + student.getUserId() + "/reset-password", Map.of("newPassword", "Changed#123"))
                .andExpect(status().isOk());

        JsonNode entries = entries("User", student.getUserId());

        assertThat(entries).hasSize(1);
        assertThat(entries.toString()).doesNotContain("Changed#123");
    }

    @Test
    void onlySystemAdminsMayReadTheLog() throws Exception {
        for (User other : List.of(student, user(DEPARTMENTADMIN, dept), user(HEADOFDEPARTMENT, dept))) {
            get(other, "/admin/audit-log").andExpect(status().isForbidden());
        }
    }
}
