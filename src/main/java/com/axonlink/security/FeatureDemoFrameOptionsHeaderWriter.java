package com.axonlink.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.web.header.HeaderWriter;
import org.springframework.security.web.header.writers.frameoptions.XFrameOptionsHeaderWriter;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

import static org.springframework.security.web.header.writers.frameoptions.XFrameOptionsHeaderWriter.XFrameOptionsMode.SAMEORIGIN;

/** Allows only the bundled database comparison guide to be embedded in the same-origin application. */
final class FeatureDemoFrameOptionsHeaderWriter implements HeaderWriter {

    // AntPathRequestMatcher ignores the query string and matches within the servlet context.
    private final RequestMatcher report =
            new AntPathRequestMatcher("/feature-demos/database-comparison.html");
    private final HeaderWriter sameOrigin = new XFrameOptionsHeaderWriter(SAMEORIGIN);
    private final HeaderWriter deny = new XFrameOptionsHeaderWriter();

    @Override
    public void writeHeaders(HttpServletRequest request, HttpServletResponse response) {
        (report.matches(request) ? sameOrigin : deny).writeHeaders(request, response);
    }
}
