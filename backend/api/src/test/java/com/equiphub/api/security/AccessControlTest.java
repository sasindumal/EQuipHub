package com.equiphub.api.security;

import com.equiphub.api.model.Department;
import com.equiphub.api.model.User;
import com.equiphub.api.support.ApiIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.equiphub.api.model.User.Role.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AccessControlTest extends ApiIntegrationTest {

    private Department dept;
    private Department otherDept;
    private User admin;
    private User student;

    @BeforeEach
    void setUp() {
        dept = department();
        otherDept = department();
        admin = user(DEPARTMENTADMIN, dept);
        student = user(STUDENT, dept);
    }

    // ── Privilege escalation ─────────────────────────────────────

    private Map<String, Object> staff(String role) {
        return new HashMap<>(Map.of("email", unique() + "@eng.jfn.ac.lk", "firstName", "A", "lastName", "B",
                "role", role, "temporaryPassword", PASSWORD));
    }

    @Test
    void departmentAdminCannotCreateOrPromoteToSystemAdmin() throws Exception {
        post(admin, "/users", staff("SYSTEMADMIN")).andExpect(status().isForbidden());
        call(admin, HttpMethod.PUT, "/users/" + admin.getUserId(), Map.of("role", "SYSTEMADMIN"))
                .andExpect(status().isForbidden());
        post(admin, "/users", staff("LECTURER")).andExpect(status().isCreated());
        post(user(SYSTEMADMIN, null), "/users", staff("SYSTEMADMIN")).andExpect(status().isCreated());
    }

    @Test
    void departmentAdminCannotTakeOverASystemAdmin() throws Exception {
        String target = "/users/" + user(SYSTEMADMIN, null).getUserId();

        post(admin, target + "/reset-password", Map.of("newPassword", "Hacked123!")).andExpect(status().isForbidden());
        call(admin, HttpMethod.PUT, target, Map.of("firstName", "x")).andExpect(status().isForbidden());
        call(admin, HttpMethod.PATCH, target + "/suspend", null).andExpect(status().isForbidden());
    }

    @Test
    void departmentAdminCanStillManageANewStudentWithoutADepartment() throws Exception {
        User registered = user(STUDENT, null);

        call(admin, HttpMethod.PUT, "/users/" + registered.getUserId(),
                Map.of("departmentId", dept.getDepartmentId().toString())).andExpect(status().isOk());
    }

    @Test
    void departmentAdminCannotMoveUsersToAnotherDepartment() throws Exception {
        put(admin, "/users/" + student.getUserId(), Map.of("departmentId", otherDept.getDepartmentId().toString()))
                .andExpect(status().isForbidden());
        put(user(SYSTEMADMIN, null), "/users/" + student.getUserId(),
                Map.of("departmentId", otherDept.getDepartmentId().toString())).andExpect(status().isOk());
    }

    @Test
    void departmentAdminCanOnlyEditTheNameAndDescriptionOfTheirDepartment() throws Exception {
        String path = "/department-admin/my-department";
        User outsideHod = user(HEADOFDEPARTMENT, otherDept);
        User outsideAdmin = user(DEPARTMENTADMIN, otherDept);

        put(admin, path, Map.of("hodId", outsideHod.getUserId())).andExpect(status().isForbidden());
        put(admin, path, Map.of("adminId", outsideAdmin.getUserId())).andExpect(status().isForbidden());
        put(admin, path, Map.of("isActive", false)).andExpect(status().isForbidden());
        put(admin, path, Map.of("description", "Updated")).andExpect(status().isOk());
    }

    @Test
    void departmentAdminManagesOnlyTheirOwnCourses() throws Exception {
        String foreign = course(otherDept, null);
        String own = course(dept, null);
        Map<String, Object> newCourse = Map.of("courseId", "C" + unique(), "courseCode", "C" + unique(),
                "courseName", "Course", "departmentId", otherDept.getDepartmentId(),
                "semesterOffered", 3, "credits", 3.0);

        post(admin, "/courses", newCourse).andExpect(status().isForbidden());
        put(admin, "/courses/" + foreign, Map.of("courseName", "Taken over")).andExpect(status().isForbidden());
        call(admin, HttpMethod.DELETE, "/courses/" + foreign, null).andExpect(status().isForbidden());

        put(admin, "/courses/" + own, Map.of("courseName", "Renamed")).andExpect(status().isOk());
        call(admin, HttpMethod.DELETE, "/courses/" + own, null).andExpect(status().isNoContent());
    }

    // ── Requests ─────────────────────────────────────────────────

    @Test
    void onlyTheOwnerOrTheirDepartmentCanActOnARequest() throws Exception {
        String id = draft(student, requestBody("PERSONAL", student, equipment(dept, 2), 1, Map.of()));
        User classmate = user(STUDENT, dept);
        User outsider = user(DEPARTMENTADMIN, otherDept);

        post(classmate, "/requests/" + id + "/submit", null).andExpect(status().isForbidden());
        get(classmate, "/approvals/requests/" + id + "/history").andExpect(status().isForbidden());
        get(classmate, "/inspections/request/" + id).andExpect(status().isForbidden());
        post(outsider, "/requests/" + id + "/cancel", null).andExpect(status().isForbidden());
        call(outsider, HttpMethod.PUT, "/requests/" + id, Map.of("priorityLevel", 1)).andExpect(status().isForbidden());

        get(student, "/approvals/requests/" + id + "/history").andExpect(status().isOk());
        post(student, "/requests/" + id + "/submit", null).andExpect(status().isOk());
        post(admin, "/requests/" + id + "/cancel", null).andExpect(status().isOk());
    }

    @Test
    void requestsByStatusAreLimitedToTheCallersDepartment() throws Exception {
        String id = draft(student, requestBody("PERSONAL", student, equipment(dept, 2), 1, Map.of()));

        assertThat(read(get(admin, "/requests/status/DRAFT")).at("/data/requests").findValuesAsText("requestId"))
                .containsExactly(id);
        assertThat(read(get(user(DEPARTMENTADMIN, otherDept), "/requests/status/DRAFT"))
                .at("/data/totalElements").asInt()).isZero();
    }

    @Test
    void departmentApprovalAndPenaltyListsAreClosedToOtherDepartments() throws Exception {
        User outsider = user(HEADOFDEPARTMENT, otherDept);
        String id = dept.getDepartmentId().toString();

        get(outsider, "/approvals/departments/" + id + "/queue").andExpect(status().isForbidden());
        get(outsider, "/approvals/departments/" + id + "/stats").andExpect(status().isForbidden());
        get(outsider, "/penalties/departments/" + id).andExpect(status().isForbidden());
        get(outsider, "/penalties/departments/" + id + "/pending").andExpect(status().isForbidden());
    }

    // ── Penalties ────────────────────────────────────────────────

    @Test
    void studentCannotReadAnotherStudentsPenalties() throws Exception {
        User classmate = user(STUDENT, dept);
        String path = "/penalties/students/" + student.getUserId();

        get(classmate, path).andExpect(status().isForbidden());
        get(classmate, path + "/summary").andExpect(status().isForbidden());
        get(student, path).andExpect(status().isOk());
        get(admin, path).andExpect(status().isOk());
    }

    @Test
    void penaltiesCannotBeManagedFromAnotherDepartment() throws Exception {
        String requestId = draft(student, requestBody("PERSONAL", student, equipment(dept, 2), 1, Map.of()));
        Map<String, Object> body = Map.of("requestId", requestId, "studentId", student.getUserId(),
                "penaltyType", "LATERETURN", "points", 5, "reason", "late");
        User outsider = user(HEADOFDEPARTMENT, otherDept);

        post(outsider, "/penalties", body).andExpect(status().isForbidden());
        int id = read(post(admin, "/penalties", body).andExpect(status().isCreated())).get("penaltyId").asInt();
        post(outsider, "/penalties/" + id + "/approve", null).andExpect(status().isForbidden());
        post(outsider, "/penalties/" + id + "/waive?reason=x", null).andExpect(status().isForbidden());
    }

    @Test
    void penaltyMustTargetTheStudentOnTheRequest() throws Exception {
        String requestId = draft(student, requestBody("PERSONAL", student, equipment(dept, 2), 1, Map.of()));

        post(user(TECHNICALOFFICER, dept), "/penalties", Map.of("requestId", requestId,
                "studentId", user(STUDENT, otherDept).getUserId(), "penaltyType", "DAMAGE", "points", 100,
                "reason", "wrong student")).andExpect(status().isBadRequest());
    }

    // ── Admin configuration routes used by the web and mobile apps ──

    @Test
    void configurationIsReachableOnTheRoutesClientsCall() throws Exception {
        User system = user(SYSTEMADMIN, null);
        String base = "/admin/config/" + dept.getDepartmentId();

        get(system, "/admin/config").andExpect(status().isOk());
        get(system, "/admin/config/system-defaults").andExpect(status().isOk());
        post(system, base + "/initialize", null).andExpect(status().isCreated());
        get(system, base).andExpect(status().isOk());
        call(system, HttpMethod.PUT, base, Map.of()).andExpect(status().isOk());
        post(system, base + "/reset", null).andExpect(status().isOk());
        get(system, "/admin/configurations").andExpect(status().isOk());
        get(admin, "/admin/config").andExpect(status().isForbidden());
    }

    // ── User directory ───────────────────────────────────────────

    @Test
    void userLookupsAreLimitedToTheCallersDepartment() throws Exception {
        User outsider = user(STUDENT, otherDept);
        User newcomer = user(STUDENT, null);
        User system = user(SYSTEMADMIN, null);
        User lecturer = user(LECTURER, dept);

        assertThat(found(lecturer, "/users/search?keyword=student.")).contains(student.getEmail())
                .doesNotContain(outsider.getEmail(), newcomer.getEmail());
        assertThat(found(admin, "/users/search?keyword=student.")).contains(student.getEmail(), newcomer.getEmail())
                .doesNotContain(outsider.getEmail());
        assertThat(found(admin, "/users/role/STUDENT")).contains(student.getEmail(), newcomer.getEmail())
                .doesNotContain(outsider.getEmail());
        assertThat(found(system, "/users/search?keyword=student.")).contains(student.getEmail(), outsider.getEmail());

        get(lecturer, "/users/" + outsider.getUserId()).andExpect(status().isForbidden());
        get(admin, "/users/" + system.getUserId()).andExpect(status().isForbidden());
        get(lecturer, "/users/" + student.getUserId()).andExpect(status().isOk());
        get(lecturer, "/users/" + lecturer.getUserId()).andExpect(status().isOk());
    }

    private List<String> found(User as, String path) throws Exception {
        return read(get(as, path).andExpect(status().isOk())).findValuesAsText("email");
    }
}
