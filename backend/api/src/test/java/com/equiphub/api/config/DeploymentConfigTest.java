package com.equiphub.api.config;

import com.equiphub.api.support.ApiIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Settings that differ per environment must come from configuration (see application-test.yml). */
class DeploymentConfigTest extends ApiIntegrationTest {

    @Test
    void theWellKnownAdminExistsOnlyWhereItIsConfigured() throws Exception {
        post(null, "/auth/login", Map.of("email", "admin@equiphub.test", "password", "Admin@1234"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void firstAdminIsCreatedFromConfiguration() throws Exception {
        post(null, "/auth/login", Map.of("email", "first.admin@example.test", "password", "Configured#1"))
                .andExpect(status().isOk());
    }

    private MockHttpServletResponse preflight(String origin) throws Exception {
        return mvc.perform(options("/api/v1/requests/my").contextPath("/api/v1")
                .header(HttpHeaders.ORIGIN, origin)
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")).andReturn().getResponse();
    }

    @Test
    void onlyConfiguredOriginsMayCallTheApi() throws Exception {
        assertThat(preflight("https://web.example.test").getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN))
                .isEqualTo("https://web.example.test");
        assertThat(preflight("http://localhost:3000").getStatus()).isEqualTo(403);
    }
}
