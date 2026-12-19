package io.github.batnam.loyalty.adminbff.config;

import io.github.batnam.loyalty.adminbff.security.EmployeeIdentity;
import org.springframework.beans.factory.annotation.Qualifier;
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
    private final RestClient core;
    private final RestClient earning;
    private final RestClient redemption;
    private final RestClient campaign;

    private record Drawing(Long campaignId) {}

    private record Resource(Long programId) {}

    public BankAccess(@Value("${bank.iam.base-url}") String url,
                      @Value("${bank.iam.service-key}") String key,
                      @Qualifier("coreRestClient") RestClient core,
                      @Qualifier("earningRestClient") RestClient earning,
                      @Qualifier("redemptionRestClient") RestClient redemption,
                      @Qualifier("campaignRestClient") RestClient campaign) {
        this.campaign = campaign;
        if (url.isBlank() || key.isBlank()) throw new IllegalArgumentException("missing bank IAM configuration");
        var factory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000);
        factory.setReadTimeout(3000);
        bank = RestClient.builder().baseUrl(url).defaultHeader("X-Service-Key", key).requestFactory(factory).build();
        this.core = core;
        this.earning = earning;
        this.redemption = redemption;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).excludePathPatterns("/actuator/health", "/error", "/policy-studio/index.html",
                "/policy-studio/studio.js", "/policy-studio/studio.css");
    }

    private record Principal(String actor, Set<String> roles, Set<Long> programs) {}

    @Override
    @SuppressWarnings("unchecked")
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
        String auth = request.getHeader("Authorization");
        if (auth == null || !auth.startsWith("Bearer ") || auth.length() <= 7) return deny(response, 401);
        Principal principal;
        try {
            principal = bank.post().uri("/context").body(Map.of("kind", "employee", "token", auth.substring(7)))
                    .retrieve().body(Principal.class);
        } catch (RestClientException unavailable) {
            return deny(response, 401);
        }
        if (principal == null || principal.programs() == null || principal.actor() == null || principal.actor().isBlank() || principal.roles() == null) {
            return deny(response, 401);
        }
        String route = String.valueOf(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE));
        var vars = (Map<String, String>) request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        if (request.getParameter("userId") != null || request.getParameter("roles") != null) {
            return deny(response, 403);
        }
        request.setAttribute("employee", new EmployeeIdentity(principal.actor(), principal.roles()));
        request.setAttribute("allowedPrograms", principal.programs());
        if ("/approval-requests".equals(route)) return true;
        Long program;
        if (vars != null && vars.containsKey("programId")) {
            program = Long.valueOf(vars.get("programId"));
            if (vars.containsKey("ruleId") && !program.equals(owner(earning, "/rules/{id}", vars.get("ruleId")))) {
                return deny(response, 403);
            }
        } else if ("/fraud/alerts".equals(route) && request.getParameterValues("programId") != null
                && request.getParameterValues("programId").length == 1) {
            program = Long.valueOf(request.getParameter("programId"));
        } else if ("/drawings/{drawingId}/winners".equals(route)) {
            var drawing = campaign.get().uri("/drawings/{id}", Long.parseLong(vars.get("drawingId")))
                    .retrieve().body(Drawing.class);
            if (drawing == null || drawing.campaignId() == null) return deny(response, 403);
            program = owner(campaign, "/campaigns/{id}", drawing.campaignId().toString());
        } else if (vars != null && vars.containsKey("campaignId")) {
            program = owner(campaign, "/campaigns/{id}", vars.get("campaignId"));
        } else if ("/rules/{ruleId}".equals(route)) {
            program = owner(earning, "/rules/{id}", vars.get("ruleId"));
        } else if ("/rewards/{rewardId}".equals(route)) {
            program = owner(redemption, "/rewards/{id}", vars.get("rewardId"));
        } else if ("/approval-requests/{requestId}/confirm".equals(route)) {
            program = owner(core, "/approval-requests/{id}", vars.get("requestId"));
        } else {
            return deny(response, 403);
        }
        return program != null && principal.programs().contains(program) || deny(response, 403);
    }

    private Long owner(RestClient service, String path, String id) {
        Resource resource = service.get().uri(path, Long.parseLong(id)).retrieve().body(Resource.class);
        return resource == null ? null : resource.programId();
    }

    private boolean deny(HttpServletResponse response, int status) throws IOException {
        response.sendError(status);
        return false;
    }
}
