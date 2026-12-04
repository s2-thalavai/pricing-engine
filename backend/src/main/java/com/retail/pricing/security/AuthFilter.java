package com.retail.pricing.security;

import com.retail.pricing.repo.UserRepository;
import com.retail.pricing.web.ProblemWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Optional;
import java.util.UUID;

/**
 * Development authentication: the caller names the user in the {@code X-User} header (or {@code ?user=} for
 * EventSource / download links, which cannot set headers). Roles and data scopes are loaded from app_user.
 * Production replaces this filter with spring-boot-starter-oauth2-resource-server and maps IdP groups to the same
 * {@link CurrentUser} (FR-081).
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class AuthFilter extends OncePerRequestFilter {

    private final UserRepository users;
    private final ProblemWriter problems;

    public AuthFilter(UserRepository users, ProblemWriter problems) {
        this.users = users;
        this.problems = problems;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String p = request.getRequestURI();
        return !p.startsWith("/v1/") || p.startsWith("/v1/dev/") || "OPTIONS".equals(request.getMethod());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String requestId = Optional.ofNullable(req.getHeader("X-Request-Id")).orElse(UUID.randomUUID().toString());
        String name = Optional.ofNullable(req.getHeader("X-User")).orElse(req.getParameter("user"));
        if (name == null || name.isBlank()) {
            problems.write(res, 401, "UNAUTHENTICATED", "Authentication required", "Send the X-User header (dev auth)", req.getRequestURI());
            return;
        }
        Optional<CurrentUser> user = users.find(name.trim());
        if (user.isEmpty()) {
            problems.write(res, 401, "UNAUTHENTICATED", "Unknown user", "User " + name + " is not provisioned", req.getRequestURI());
            return;
        }
        String ip = Optional.ofNullable(req.getHeader("X-Forwarded-For")).map(s -> s.split(",")[0].trim()).orElse(req.getRemoteAddr());
        UserContext.set(new UserContext.Ctx(user.get(), requestId, ip));
        res.setHeader("X-Request-Id", requestId);
        try {
            chain.doFilter(req, res);
        } finally {
            UserContext.clear();
        }
    }
}
