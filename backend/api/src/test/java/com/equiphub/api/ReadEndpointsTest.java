package com.equiphub.api;

import com.equiphub.api.model.Department;
import com.equiphub.api.model.Equipment;
import com.equiphub.api.model.User;
import com.equiphub.api.support.ApiIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static com.equiphub.api.model.User.Role.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ReadEndpointsTest extends ApiIntegrationTest {

    @Autowired @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping mappings;

    /** Calls every GET endpoint of the API against real data; none may fail with a server error. */
    @Test
    void noReadEndpointFailsWithAServerError() throws Exception {
        Department dept = department();
        User student = user(STUDENT, dept);
        User lecturer = user(LECTURER, dept);
        User officer = user(TECHNICALOFFICER, dept);
        User deptAdmin = user(DEPARTMENTADMIN, dept);
        User system = user(SYSTEMADMIN, null);
        Equipment equipment = equipment(dept, 3);
        String courseId = course(dept, lecturer);

        post(system, "/admin/config/" + dept.getDepartmentId() + "/initialize", null).andExpect(status().isCreated());
        submitted("COURSEWORK", student, equipment, 1, Map.of("courseId", course(dept, null)));
        String requestId = submitted("COURSEWORK", student, equipment, 1, Map.of("courseId", courseId));
        int item = request(student, requestId).at("/items/0/requestItemId").asInt();
        post(officer, "/inspections/issue", Map.of("requestId", requestId, "items",
                List.of(Map.of("requestItemId", item, "quantityToIssue", 1, "conditionBefore", 100))));
        post(officer, "/inspections/return", Map.of("requestId", requestId, "items",
                List.of(Map.of("requestItemId", item, "quantityReturned", 1, "conditionAfter", 50, "damageLevel", 2))));

        Map<String, String> variables = new TreeMap<>(Map.of(
                "departmentId", dept.getDepartmentId().toString(),
                "requestId", requestId,
                "studentId", student.getUserId().toString(),
                "userId", student.getUserId().toString(),
                "equipmentId", equipment.getEquipmentId().toString(),
                "courseId", courseId,
                "role", "STUDENT",
                "status", "AVAILABLE",
                "categoryId", equipment.getCategory().getCategoryId().toString(),
                "id", equipment.getCategory().getCategoryId().toString()));
        variables.put("type", "BORROWABLE");

        Map<String, String> failures = new TreeMap<>();
        int called = 0;
        for (var entry : mappings.getHandlerMethods().entrySet()) {
            if (!entry.getValue().getBeanType().getPackageName().startsWith("com.equiphub")) continue;
            if (!entry.getKey().getMethodsCondition().getMethods().toString().contains("GET")) continue;
            for (String pattern : entry.getKey().getPatternValues()) {
                String path = pattern;
                for (var variable : variables.entrySet()) {
                    path = path.replace("{" + variable.getKey() + "}", variable.getValue());
                }
                assertThat(path).as("add a value for the variable in " + pattern).doesNotContain("{");
                path += "?keyword=test&activeOnly=true";
                for (User caller : List.of(system, deptAdmin, officer, lecturer, student)) {
                    var response = get(caller, path).andReturn().getResponse();
                    called++;
                    if (response.getStatus() >= 500) {
                        failures.put(pattern + " as " + caller.getRole(), response.getContentAsString());
                    }
                }
            }
        }
        assertThat(called).isGreaterThan(200);
        assertThat(failures).isEmpty();
    }
}
