package com.axonlink.security;

import com.axonlink.ai.daoindex.config.DaoIndexAnalysisProperties;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/** Exercises the production chains with a real static-resource response, without business services. */
class FeatureDemoFrameOptionsIntegrationTest {

    private static final String REPORT = "/feature-demos/database-comparison.html";

    @ParameterizedTest(name = "report can be framed by the same origin; security={0}")
    @ValueSource(strings = {"true", "false", "missing"})
    void exactReportAllowsSameOriginIncludingQueryAndContextPath(String security) throws Exception {
        try (var context = context(security)) {
            MockMvc mvc = mvc(context);
            for (MockHttpServletRequestBuilder request : List.of(
                    get(REPORT).servletPath(REPORT),
                    get(REPORT).servletPath(REPORT).queryParam("embedded", "1"),
                    get("/axon" + REPORT).contextPath("/axon").servletPath(REPORT)
                            .queryParam("embedded", "1"))) {
                MvcResult result = mvc.perform(request.session(loginSession())).andReturn();
                assertEquals(200, result.getResponse().getStatus());
                assertTrue(result.getResponse().getContentAsString().contains("test-report"));
                assertEquals(List.of("SAMEORIGIN"),
                        List.copyOf(result.getResponse().getHeaders("X-Frame-Options")));
                assertEquals("nosniff", result.getResponse().getHeader("X-Content-Type-Options"));
            }
        }
    }

    @ParameterizedTest(name = "other paths keep DENY; security={0}")
    @ValueSource(strings = {"true", "false", "missing"})
    void similarPathsAndOtherResourcesStillDenyFraming(String security) throws Exception {
        try (var context = context(security)) {
            MockMvc mvc = mvc(context);
            for (String path : List.of(
                    "/feature-demos/other.html",
                    "/feature-demos/database-comparison.html.bak",
                    "/feature-demos/database-comparison.html/extra",
                    "/feature-demos/database-comparison.html/",
                    "/feature-demos/DATABASE-comparison.html",
                    "/other/feature-demos/database-comparison.html",
                    "/index.html",
                    "/api/test/frame-options")) {
                MvcResult result = mvc.perform(get(path).with(request -> {
                    request.setServletPath(path);
                    return request;
                }).session(loginSession()))
                        .andReturn();
                assertEquals(List.of("DENY"),
                        List.copyOf(result.getResponse().getHeaders("X-Frame-Options")), path);
            }
            MvcResult contextualApi = mvc.perform(get("/axon/api/test/frame-options")
                    .contextPath("/axon").servletPath("/api/test/frame-options")
                    .session(loginSession())).andReturn();
            assertEquals("DENY", contextualApi.getResponse().getHeader("X-Frame-Options"));
        }
    }

    @ParameterizedTest(name = "authorization remains unchanged; security={0}")
    @ValueSource(strings = {"true", "false", "missing"})
    void frameExceptionDoesNotMakeReportOrApiPublic(String security) throws Exception {
        try (var context = context(security)) {
            MockMvc mvc = mvc(context);
            MvcResult report = mvc.perform(get(REPORT).servletPath(REPORT)).andReturn();
            assertEquals("true".equals(security) ? 401 : 200, report.getResponse().getStatus());
            assertEquals("SAMEORIGIN", report.getResponse().getHeader("X-Frame-Options"));

            MvcResult api = mvc.perform(get("/api/test/frame-options")
                    .servletPath("/api/test/frame-options")).andReturn();
            assertEquals("true".equals(security) ? 401 : 404, api.getResponse().getStatus());
            assertEquals("DENY", api.getResponse().getHeader("X-Frame-Options"));

            // The pre-existing public login route stays reachable without an authenticated session.
            MvcResult login = mvc.perform(get("/login").servletPath("/login")).andReturn();
            assertEquals(404, login.getResponse().getStatus());
            assertEquals("DENY", login.getResponse().getHeader("X-Frame-Options"));
        }
    }

    private static AnnotationConfigWebApplicationContext context(String security) {
        var context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        if (!"missing".equals(security)) {
            TestPropertyValues.of("axon-link.security.enabled=" + security)
                    .applyTo(context.getEnvironment());
        }
        context.register(TestWebConfiguration.class);
        context.refresh();
        return context;
    }

    private static MockMvc mvc(AnnotationConfigWebApplicationContext context) {
        return MockMvcBuilders.webAppContextSetup(context)
                .addFilter(context.getBean(FilterChainProxy.class)).build();
    }

    private static MockHttpSession loginSession() {
        var session = new MockHttpSession();
        var securityContext = SecurityContextHolder.createEmptyContext();
        securityContext.setAuthentication(
                new UsernamePasswordAuthenticationToken("demo-reader", "N/A", List.of()));
        session.setAttribute("SPRING_SECURITY_CONTEXT", securityContext);
        return session;
    }

    // Explicitly registered, so other security tests' component scans do not pick up this fixture.
    @EnableWebMvc
    @Import({SecurityConfig.class, PermissiveSecurityConfig.class})
    @EnableConfigurationProperties({SecurityProperties.class, DaoIndexAnalysisProperties.class})
    static class TestWebConfiguration implements WebMvcConfigurer {
        @Override
        public void addResourceHandlers(ResourceHandlerRegistry registry) {
            registry.addResourceHandler("/feature-demos/**")
                    .addResourceLocations("classpath:/feature-demo-static/");
        }
    }
}
