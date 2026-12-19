package io.github.batnam.loyalty.mobilebff.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.io.IOException;
import java.util.Map;
import java.util.Set;

/** An opaque credential is resolved by the bank. No identity or scope is granted by caller input. */
@Configuration
@ConditionalOnProperty(name = "bank.iam.base-url")
public class BankAccess implements WebMvcConfigurer, HandlerInterceptor {
    private final RestClient bank;

    public BankAccess(@Value("${bank.iam.base-url}") String url,
                      @Value("${bank.iam.service-key}") String key) {
        if (url.isBlank() || key.isBlank()) throw new IllegalArgumentException("missing bank IAM configuration");
        var factory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000);
        factory.setReadTimeout(3000);
        bank = RestClient.builder().baseUrl(url).defaultHeader("X-Service-Key", key).requestFactory(factory).build();
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).excludePathPatterns("/actuator/health", "/error");
    }

    private record Principal(String source, String externalId, Set<Long> programs) {}

    @Override
    @SuppressWarnings("unchecked")
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
        String auth = request.getHeader("Authorization");
        if (auth == null || !auth.startsWith("Bearer ") || auth.length() <= 7) return deny(response, 401);
        Principal principal;
        try {
            principal = bank.post().uri("/context").body(Map.of("kind", "mobile", "token", auth.substring(7)))
                    .retrieve().body(Principal.class);
        } catch (RestClientException unavailable) {
            return deny(response, 401);
        }
        if (principal == null || principal.programs() == null || principal.source() == null || principal.externalId() == null) {
            return deny(response, 401);
        }
        String route = String.valueOf(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE));
        var vars = (Map<String, String>) request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        if (!route.startsWith("/v2/") || !principal.source().equals(request.getHeader("X-Identity-Source"))
                || !principal.externalId().equals(request.getHeader("X-External-Customer-Id"))
                || java.util.Collections.list(request.getHeaders("X-Identity-Source")).size() != 1
                || java.util.Collections.list(request.getHeaders("X-External-Customer-Id")).size() != 1) {
            return deny(response, 403);
        }
        if ("/v2/redemptions".equals(route)) {
            request.setAttribute("allowedPrograms", principal.programs());
            return true;
        }
        if (vars == null || !vars.containsKey("programId")
                || !principal.programs().contains(Long.valueOf(vars.get("programId")))) return deny(response, 403);
        return true;
    }

    private boolean deny(HttpServletResponse response, int status) throws IOException {
        response.sendError(status);
        return false;
    }
}
