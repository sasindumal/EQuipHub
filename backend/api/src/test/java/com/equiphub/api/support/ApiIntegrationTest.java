package com.equiphub.api.support;

import com.equiphub.api.model.Department;
import com.equiphub.api.model.Equipment;
import com.equiphub.api.model.EquipmentCategory;
import com.equiphub.api.model.User;
import com.equiphub.api.repository.DepartmentRepository;
import com.equiphub.api.repository.EquipmentCategoryRepository;
import com.equiphub.api.repository.EquipmentRepository;
import com.equiphub.api.repository.UserRepository;
import com.equiphub.api.security.CustomUserDetails;
import com.equiphub.api.security.jwt.JwtUtils;
import com.equiphub.api.service.EmailService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Drives the API over HTTP with real security, services and database.
 * Only outgoing email is mocked. Every test creates its own departments and
 * users, so tests commit for real and need no cleanup between them.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
public abstract class ApiIntegrationTest {

    protected static final String PASSWORD = newPassword();
    private static final String CONTEXT = "/api/v1";
    /** Hashed once: BCrypt at production strength takes ~0.25 s per call. */
    private static String passwordHash;

    @Autowired protected MockMvc mvc;
    @Autowired protected ObjectMapper json;
    @Autowired protected JwtUtils jwtUtils;
    @Autowired protected UserRepository users;
    @Autowired protected DepartmentRepository departments;
    @Autowired protected EquipmentRepository equipmentRepository;
    @Autowired private EquipmentCategoryRepository categories;
    @Autowired private PasswordEncoder passwordEncoder;
    @MockBean protected EmailService emailService;

    // ── HTTP ─────────────────────────────────────────────────────

    protected ResultActions call(User as, HttpMethod method, String path, Object body) throws Exception {
        return callWithToken(as == null ? null : token(as), method, path, body);
    }

    protected String token(User user) {
        return jwtUtils.generateToken(CustomUserDetails.build(user), Instant.now());
    }

    protected ResultActions callWithToken(String token, HttpMethod method, String path, Object body) throws Exception {
        MockHttpServletRequestBuilder request =
                MockMvcRequestBuilders.request(method, CONTEXT + path).contextPath(CONTEXT);
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        return mvc.perform(request);
    }

    protected ResultActions get(User as, String path) throws Exception {
        return call(as, HttpMethod.GET, path, null);
    }

    protected ResultActions post(User as, String path, Object body) throws Exception {
        return call(as, HttpMethod.POST, path, body);
    }

    protected JsonNode read(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString());
    }

    protected ResultActions put(User as, String path, Object body) throws Exception {
        return call(as, HttpMethod.PUT, path, body);
    }

    // ── Fixtures ─────────────────────────────────────────────────

    protected static String unique() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    /** Random, so that the code holds no password. Meets the rules for new passwords. */
    protected static String newPassword() {
        return "Aa1#" + unique();
    }

    protected Department department() {
        return departments.save(Department.builder()
                .code(unique()).name("Department " + unique()).isActive(true).build());
    }

    protected User user(User.Role role, Department department) {
        if (passwordHash == null) passwordHash = passwordEncoder.encode(PASSWORD);
        return users.save(User.builder()
                .email(role.name().toLowerCase() + "." + unique() + "@eng.jfn.ac.lk")
                .passwordHash(passwordHash)
                .firstName("Test").lastName(role.name())
                .role(role).department(department)
                .status(User.Status.ACTIVE).emailVerified(true)
                .build());
    }

    protected Equipment equipment(Department department, int quantity) {
        EquipmentCategory category = categories.save(EquipmentCategory.builder().name("Cat " + unique()).build());
        return equipmentRepository.save(Equipment.builder()
                .name("Scope " + unique()).category(category)
                .type(Equipment.EquipmentType.BORROWABLE).department(department)
                .status(Equipment.EquipmentStatus.AVAILABLE)
                .currentCondition(100).totalQuantity(quantity).currentLocation("Lab 1").retired(false)
                .build());
    }

    /** Creates a course through the API; pass a null lecturer to leave it unassigned. */
    protected String course(Department department, User lecturer) throws Exception {
        String id = "C" + unique();
        Map<String, Object> body = new HashMap<>(Map.of(
                "courseId", id, "courseCode", id, "courseName", "Course " + id,
                "departmentId", department.getDepartmentId(), "semesterOffered", 3, "credits", 3.0));
        if (lecturer != null) body.put("lecturerId", lecturer.getUserId());
        post(user(User.Role.DEPARTMENTADMIN, department), "/courses", body).andExpect(status().isCreated());
        return id;
    }

    protected Map<String, Object> requestBody(String type, User student, Equipment equipment, int quantity,
                                              Map<String, Object> extra) {
        Map<String, Object> body = new HashMap<>(Map.of(
                "requestType", type,
                "studentId", student.getUserId(),
                "departmentId", student.getDepartment().getDepartmentId(),
                "fromDateTime", LocalDateTime.now().plusDays(1).withNano(0).toString(),
                "toDateTime", LocalDateTime.now().plusDays(5).withNano(0).toString(),
                "priorityLevel", 2, "slaHours", 48,
                "items", List.of(Map.of("equipmentId", equipment.getEquipmentId(), "quantityRequested", quantity))));
        body.putAll(extra);
        return body;
    }

    protected String draft(User as, Map<String, Object> body) throws Exception {
        return read(post(as, "/requests", body).andExpect(status().isCreated()))
                .at("/data/requestId").asText();
    }

    /** Creates and submits a request, returning its id. */
    protected String submitted(String type, User student, Equipment equipment, int quantity,
                               Map<String, Object> extra) throws Exception {
        String id = draft(student, requestBody(type, student, equipment, quantity, extra));
        post(student, "/requests/" + id + "/submit", null).andExpect(status().isOk());
        return id;
    }

    protected ResultActions decide(User as, String requestId, String stage, String action) throws Exception {
        return post(as, "/approvals/requests/" + requestId + "/decide?stage=" + stage, Map.of("action", action));
    }

    protected JsonNode request(User as, String requestId) throws Exception {
        return read(get(as, "/requests/" + requestId).andExpect(status().isOk())).get("data");
    }
}
