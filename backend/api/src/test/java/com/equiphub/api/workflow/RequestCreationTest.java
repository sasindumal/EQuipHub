package com.equiphub.api.workflow;

import com.equiphub.api.model.Department;
import com.equiphub.api.model.Equipment;
import com.equiphub.api.model.User;
import com.equiphub.api.support.ApiIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.equiphub.api.model.User.Role.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class RequestCreationTest extends ApiIntegrationTest {

    private Department dept;
    private User student;

    @BeforeEach
    void setUp() {
        dept = department();
        student = user(STUDENT, dept);
    }

    private static Map<String, Object> line(Equipment equipment, int quantity) {
        return Map.of("equipmentId", equipment.getEquipmentId(), "quantityRequested", quantity);
    }

    private Map<String, Object> personal(Equipment equipment) {
        return requestBody("PERSONAL", student, equipment, 1, Map.of());
    }

    // ── Drafts ───────────────────────────────────────────────────

    @Test
    void draftCanBeEditedWithoutChangingItsEquipment() throws Exception {
        Equipment scope = equipment(dept, 5);
        String id = draft(student, personal(scope));

        put(student, "/requests/" + id, Map.of("items", List.of(line(scope, 2)))).andExpect(status().isOk());

        assertThat(request(student, id).at("/items/0/quantityRequested").asInt()).isEqualTo(2);
        assertThat(request(student, id).get("items")).hasSize(1);
    }

    @Test
    void draftCannotBecomeAnEmergencyWithoutAJustification() throws Exception {
        String id = draft(student, personal(equipment(dept, 5)));

        put(student, "/requests/" + id, Map.of("isEmergency", true)).andExpect(status().isBadRequest());
        put(student, "/requests/" + id, Map.of("isEmergency", true, "emergencyJustification", "Deadline"))
                .andExpect(status().isOk());
    }

    @Test
    void eachEquipmentMayBeListedOnlyOnce() throws Exception {
        Equipment scope = equipment(dept, 5);
        Map<String, Object> body = personal(scope);
        body.put("items", List.of(line(scope, 1), line(scope, 1)));

        post(student, "/requests", body).andExpect(status().isBadRequest());
    }

    @Test
    void equipmentMustBelongToTheRequestsDepartment() throws Exception {
        Equipment foreign = equipment(department(), 5);
        String id = draft(student, personal(equipment(dept, 5)));

        post(student, "/requests", personal(foreign)).andExpect(status().isBadRequest());
        put(student, "/requests/" + id, Map.of("items", List.of(line(foreign, 1)))).andExpect(status().isBadRequest());
    }

    // ── Errors that used to be reported as server failures ───────

    @Test
    void courseInUseCannotBeDeleted() throws Exception {
        String course = course(dept, null);
        draft(student, requestBody("COURSEWORK", student, equipment(dept, 5), 1, Map.of("courseId", course)));

        call(user(DEPARTMENTADMIN, dept), HttpMethod.DELETE, "/courses/" + course, null)
                .andExpect(status().isConflict());
    }

    @Test
    void sortingByAFieldRequestsDoNotHaveIsABadRequest() throws Exception {
        get(student, "/requests/my?sortBy=requestDate").andExpect(status().isBadRequest());
        get(student, "/requests/my?sortBy=createdAt").andExpect(status().isOk());
    }

    // ── Simultaneous callers ─────────────────────────────────────

    /** Runs the calls at the same moment and returns their HTTP status codes. */
    private static List<Integer> together(List<Callable<Integer>> calls) throws Exception {
        CyclicBarrier start = new CyclicBarrier(calls.size());
        ExecutorService pool = Executors.newFixedThreadPool(calls.size());
        try {
            List<Future<Integer>> running = new ArrayList<>();
            for (Callable<Integer> call : calls) {
                running.add(pool.submit(() -> {
                    start.await();
                    return call.call();
                }));
            }
            List<Integer> codes = new ArrayList<>();
            for (Future<Integer> result : running) codes.add(result.get());
            return codes;
        } finally {
            pool.shutdownNow();
        }
    }

    private int statusOfPost(User as, String path, Object body) throws Exception {
        return post(as, path, body).andReturn().getResponse().getStatus();
    }

    @Test
    void lastUnitCannotBeBookedTwice() throws Exception {
        User rival = user(STUDENT, dept);
        for (int round = 0; round < 5; round++) {
            Equipment last = equipment(dept, 1);
            String mine = draft(student, personal(last));
            String theirs = draft(rival, requestBody("PERSONAL", rival, last, 1, Map.of()));

            assertThat(together(List.of(
                    () -> statusOfPost(student, "/requests/" + mine + "/submit", null),
                    () -> statusOfPost(rival, "/requests/" + theirs + "/submit", null))))
                    .containsExactlyInAnyOrder(200, 400);
        }
    }

    @Test
    void simultaneousRequestsAllGetTheirOwnId() throws Exception {
        Equipment scope = equipment(dept, 100);
        Callable<Integer> create = () -> statusOfPost(student, "/requests", personal(scope));

        for (int round = 0; round < 3; round++) {
            assertThat(together(Collections.nCopies(30, create))).containsOnly(201);
        }
        assertThat(read(get(student, "/requests/my")).at("/data/totalElements").asInt()).isEqualTo(90);
    }
}
