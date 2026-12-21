package io.github.kiravideo.infra.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

class CriticalWriteRoutesTest {

    @Test
    void matchesPositiveNumericIdsForAnyUnconstrainedPathVariableName() {
        var routes = routesFor(new SampleController());

        assertThat(routes.matches(request("POST", "/api/items/7/publish"))).isTrue();
        assertThat(routes.matches(request("POST", "/api/videos/42/publish"))).isTrue();
        assertThat(routes.matches(request("POST", "/api/videos/12/uploads/34/complete"))).isTrue();
        assertThat(routes.matches(request("DELETE", "/api/uploads/9"))).isTrue();

        for (String invalid :
                new String[] {
                    "/api/items/0/publish",
                    "/api/items/abc/publish",
                    "/api/items/7/publish/",
                    "/api/items/7/publish/extra",
                    "/api/videos/0/publish",
                    "/api/videos/not-a-number/publish",
                    "/api/videos/42/publish/",
                    "/api/videos/42/publish/extra",
                    "/api/videos/12/uploads/abc/complete",
                    "/api/videos/abc/uploads/34/complete",
                    "/api/videos/12/uploads/0/complete",
                    "/api/videos/12/uploads/34/complete/",
                    "/api/videos/12/uploads/34/complete/extra"
                }) {
            assertThat(routes.matches(request("POST", invalid)))
                    .as("POST %s should not match critical write", invalid)
                    .isFalse();
        }

        assertThat(routes.matches(request("DELETE", "/api/uploads/abc"))).isFalse();
        assertThat(routes.matches(request("GET", "/api/videos/42/publish"))).isFalse();
        assertThat(routes.matches(request("POST", "/api/videos/42/ordinary"))).isFalse();
    }

    @Test
    void preservesExplicitRegexConstraintsOnPathVariables() {
        var routes = routesFor(new SampleController());

        assertThat(routes.matches(request("POST", "/api/tags/spring-boot/archive"))).isTrue();
        assertThat(routes.matches(request("POST", "/api/tags/123/archive"))).isFalse();
    }

    private static CriticalWriteRoutes routesFor(Object controller) {
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        return new CriticalWriteRoutes(mvc.getDispatcherServlet().getWebApplicationContext());
    }

    private static MockHttpServletRequest request(String method, String path) {
        var request = new MockHttpServletRequest(method, path);
        request.setServletPath(path);
        return request;
    }

    // Keep this fixture out of component scanning in the integration test contexts.
    @RestController
    class SampleController {
        @CriticalWrite
        @PostMapping("/api/items/{id}/publish")
        void publishItem(@PathVariable long id) {}

        @CriticalWrite
        @PostMapping("/api/videos/{videoId}/publish")
        void publishVideo(@PathVariable long videoId) {}

        @CriticalWrite
        @PostMapping("/api/videos/{videoId}/uploads/{uploadId}/complete")
        void completeNestedUpload(@PathVariable long videoId, @PathVariable long uploadId) {}

        @CriticalWrite
        @DeleteMapping("/api/uploads/{uploadId}")
        void cancelUpload(@PathVariable long uploadId) {}

        @CriticalWrite
        @PostMapping("/api/tags/{slug:[a-z-]+}/archive")
        void archiveTag(@PathVariable String slug) {}

        @PostMapping("/api/videos/{videoId}/ordinary")
        void ordinaryWrite(@PathVariable long videoId) {}

        @GetMapping("/api/videos/{videoId}/publish")
        void readEndpoint(@PathVariable long videoId) {}
    }
}
