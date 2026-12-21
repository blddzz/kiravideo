package io.github.kiravideo.infra.web;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.beans.factory.BeanFactory;
import org.springframework.http.HttpMethod;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.List;
import java.util.regex.Pattern;

public final class CriticalWriteRoutes {
    private static final Pattern UNCONSTRAINED_PATH_VARIABLE =
            Pattern.compile("\\{([a-zA-Z0-9_]+)\\}");
    private final BeanFactory beans;
    private volatile List<RequestMatcher> routes;

    public CriticalWriteRoutes(BeanFactory beans) {
        this.beans = beans;
    }

    public boolean matches(HttpServletRequest request) {
        var matchers = routes;
        if (matchers == null) {
            var mappings =
                    beans.getBean(
                            "requestMappingHandlerMapping", RequestMappingHandlerMapping.class);
            matchers =
                    mappings.getHandlerMethods().entrySet().stream()
                            .filter(
                                    entry ->
                                            entry.getValue()
                                                    .hasMethodAnnotation(CriticalWrite.class))
                            .flatMap(
                                    entry ->
                                            entry
                                                    .getKey()
                                                    .getMethodsCondition()
                                                    .getMethods()
                                                    .stream()
                                                    .flatMap(
                                                            method ->
                                                                    entry
                                                                            .getKey()
                                                                            .getPatternValues()
                                                                            .stream()
                                                                            .map(
                                                                                    path ->
                                                                                            matcher(
                                                                                                    method
                                                                                                            .asHttpMethod(),
                                                                                                    path))))
                            .toList();
            routes = matchers;
        }
        return matchers.stream().anyMatch(matcher -> matcher.matches(request));
    }

    private static RequestMatcher matcher(HttpMethod method, String path) {
        // Numeric identifiers outside the write path use ordinary session admission.
        String constrained =
                UNCONSTRAINED_PATH_VARIABLE.matcher(path).replaceAll("{$1:[1-9][0-9]*}");
        return PathPatternRequestMatcher.withDefaults().matcher(method, constrained);
    }
}
