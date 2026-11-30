package com.axonlink.verification;

import com.axonlink.ai.daoindex.config.DaoIndexAnalysisProperties;
import com.axonlink.ai.daoindex.controller.DaoIndexController;
import com.axonlink.ai.daoindex.controller.SlowSqlAiReportController;
import com.axonlink.ai.daoindex.sqlinspect.llm.SqlLlmAnalyzeService;
import com.axonlink.ai.daoindex.sqlinspect.llm.SqlLlmResult;
import com.axonlink.ai.daoindex.sqlinspect.persistence.DiiAnalysisItemDao;
import com.axonlink.ai.daoindex.sqlinspect.persistence.DiiAnalysisTaskDao;
import com.axonlink.ai.daoindex.sqlinspect.persistence.DiiSqlPoolDao;
import com.axonlink.ai.daoindex.sqlinspect.service.SlowSqlAiReportService;
import com.axonlink.security.PermissiveSecurityConfig;
import com.axonlink.security.SecurityConfig;
import com.axonlink.security.SecurityProperties;
import com.axonlink.security.SlowSqlAgentSecurityConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** Uses the production MVC controllers and authorization chains, with in-memory service doubles. */
class SlowSqlAgentBoundaryTest {
    private static final String BASE = "/api/ai/dao-index";
    private static final String AI = BASE + "/slow-sql/ai";
    private static final String HEADER = "X-Slow-Sql-Agent-Token";
    private static final String TOKEN = "isolated-agent-fixture";
    private static final ObjectMapper JSON = new ObjectMapper();

    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebMvc
    static class Endpoints {
        @Bean ObjectMapper mapper() { return JSON; }
        @Bean SecurityProperties securityProperties() {
            SecurityProperties properties = new SecurityProperties();
            properties.getAd().setUrl("ldap://127.0.0.1:1");
            properties.getAd().setDomain("example.invalid");
            return properties;
        }
        @Bean DaoIndexAnalysisProperties daoProperties() {
            var properties = new DaoIndexAnalysisProperties();
            properties.getBatchTrigger().setToken("isolated-operations-fixture");
            return properties;
        }
        @Bean SlowSqlAiReportService reports() { return mock(SlowSqlAiReportService.class); }
        @Bean SqlLlmAnalyzeService analyzer() { return mock(SqlLlmAnalyzeService.class); }
        @Bean DiiSqlPoolDao pool() { return mock(DiiSqlPoolDao.class); }
        @Bean DiiAnalysisItemDao items() { return mock(DiiAnalysisItemDao.class); }
        @Bean DiiAnalysisTaskDao tasks() { return mock(DiiAnalysisTaskDao.class); }
        @Bean SlowSqlAiReportController reportController(SlowSqlAiReportService reports) {
            return new SlowSqlAiReportController(reports);
        }
        @Bean DaoIndexController inspectionController(ObjectProvider<SqlLlmAnalyzeService> analyzer,
                DiiAnalysisItemDao items, DiiAnalysisTaskDao tasks, DiiSqlPoolDao pool) {
            return new DaoIndexController(null, null, null, null, null, null, items, tasks, null, null,
                    null, analyzer, null, pool);
        }
    }

    private AnnotationConfigWebApplicationContext context(boolean login, String token) {
        var context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                "axon-link.security.enabled", Boolean.toString(login),
                "dao-index-analysis.slow-sql-agent.token", token)));
        context.register(Endpoints.class, SlowSqlAgentSecurityConfig.class,
                PermissiveSecurityConfig.class, SecurityConfig.class);
        context.refresh();
        return context;
    }

    private MockMvc mvc(AnnotationConfigWebApplicationContext context) {
        return MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean(FilterChainProxy.class)).build();
    }

    private MockHttpSession userSession() {
        var session = new MockHttpSession();
        var auth = UsernamePasswordAuthenticationToken.authenticated("test-user", null, List.of());
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, new SecurityContextImpl(auth));
        return session;
    }

    private void expect(MockMvc mvc, MockHttpServletRequestBuilder req, int status) throws Exception {
        var response = mvc.perform(req).andReturn().getResponse();
        assertEquals(status, response.getStatus());
        assertEquals(status, JSON.readTree(response.getContentAsByteArray()).get("code").asInt());
    }

    @Test void agentWriteRequiresDedicatedTokenAcrossLoginModes() throws Exception {
        for (boolean login : List.of(false, true)) {
            try (var ctx = context(login, TOKEN)) {
                var mvc = mvc(ctx);
                String write = AI + "/agent/runs/7/targets/9/result";
                var validBody = "{\"status\":\"NEEDS_EVIDENCE\",\"summary\":\"sample\"}";
                expect(mvc, put(write).contentType("application/json").content(validBody), 401);
                expect(mvc, put(write).header(HEADER, "wrong").contentType("application/json").content(validBody), 401);
                expect(mvc, put(write).session(userSession()).contentType("application/json").content(validBody), 401);
                expect(mvc, put(write).header("X-DII-Trigger-Token", "isolated-operations-fixture")
                        .contentType("application/json").content(validBody), 401);
                var reports = ctx.getBean(SlowSqlAiReportService.class);
                verifyNoInteractions(reports);
                expect(mvc, put(write).header(HEADER, TOKEN).contentType("application/json").content(validBody), 200);
                verify(reports).save(eq(7L), eq(9L), any());
                expect(mvc, get(AI + "/agent/rounds").header(HEADER, TOKEN), 200);
                expect(mvc, post(AI + "/agent/runs").header(HEADER, TOKEN)
                        .contentType("application/json").content("{}"), 200);
                var targets = mvc.perform(get(AI + "/agent/runs/7/targets").header(HEADER, TOKEN)).andReturn();
                assertEquals(200, targets.getResponse().getStatus());
                assertNull(targets.getRequest().getSession(false));
                verify(reports).targets(7L, 1, 50);
                expect(mvc, get(AI + "/report").header(HEADER, TOKEN), login ? 401 : 200);
                expect(mvc, get(AI + "/report").session(userSession()), 200);
            }
            try (var ctx = context(login, "")) {
                var mvc = mvc(ctx);
                expect(mvc, get(AI + "/agent/rounds").header(HEADER, TOKEN), 401);
                expect(mvc, get(AI + "/agent/rounds").header(HEADER, ""), 401);
                expect(mvc, post(AI + "/agent/runs").header(HEADER, TOKEN)
                        .contentType("application/json").content("{}"), 401);
            }
        }
    }

    @Test void batchIsRetiredWhileHistoryPoolAndSingleSqlRemainAvailable() throws Exception {
        try (var ctx = context(true, TOKEN)) {
            var mvc = mvc(ctx);
            var session = userSession();
            expect(mvc, post(BASE + "/batch-analyze").session(session), 410);
            expect(mvc, post(BASE + "/llm-enrich").session(session), 410);
            var tasks = ctx.getBean(DiiAnalysisTaskDao.class);
            var pool = ctx.getBean(DiiSqlPoolDao.class);
            var items = ctx.getBean(DiiAnalysisItemDao.class);
            verifyNoInteractions(tasks, pool, items);
            when(tasks.findById(5L)).thenReturn(Map.of("id", 5L));
            expect(mvc, get(BASE + "/batch-tasks/5").session(session), 200);
            expect(mvc, get(BASE + "/batch-tasks").session(session), 200);
            when(pool.countAsIssues("uat", "plain", null, null)).thenReturn(1L);
            when(pool.searchAsIssues("uat", "plain", null, null, 50, 0))
                    .thenReturn(List.of(new java.util.HashMap<>(Map.of("id", 4))));
            var result = mvc.perform(get(BASE + "/debug/analysis-items-issues")
                    .param("env", "uat").param("poolOnly", "true").session(session)).andReturn();
            var data = JSON.readTree(result.getResponse().getContentAsByteArray()).get("data");
            assertEquals(1, data.get("total").asInt());
            assertEquals(0, data.get("itemTotal").asInt());
            assertEquals("nsql", data.get("items").get(0).get("source").asText());
            verifyNoInteractions(items);
            var analyzer = ctx.getBean(SqlLlmAnalyzeService.class);
            when(analyzer.analyzeItem(4L, null, null)).thenReturn(new SqlLlmResult());
            expect(mvc, post(BASE + "/debug/llm-analyze/4").session(session), 200);
            verify(analyzer).analyzeItem(4L, null, null);
        }
    }
}
