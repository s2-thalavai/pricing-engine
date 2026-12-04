package com.retail.pricing.security;

import com.retail.pricing.web.ApiException;

/** Request-scoped access to the authenticated user, the request id and the client IP. */
public final class UserContext {

    public record Ctx(CurrentUser user, String requestId, String clientIp) {}

    private static final ThreadLocal<Ctx> CURRENT = new ThreadLocal<>();

    private UserContext() {}

    static void set(Ctx ctx) {
        CURRENT.set(ctx);
    }

    static void clear() {
        CURRENT.remove();
    }

    public static CurrentUser user() {
        Ctx c = CURRENT.get();
        if (c == null || c.user() == null) throw ApiException.unauthorized();
        return c.user();
    }

    public static String actorOrSystem() {
        Ctx c = CURRENT.get();
        return c == null || c.user() == null ? "system" : c.user().username();
    }

    public static String requestId() {
        Ctx c = CURRENT.get();
        return c == null ? null : c.requestId();
    }

    public static String clientIp() {
        Ctx c = CURRENT.get();
        return c == null ? null : c.clientIp();
    }

    /** Runs background work (scheduler, async jobs) as a named actor. */
    public static void runAs(CurrentUser user, Runnable r) {
        Ctx prev = CURRENT.get();
        CURRENT.set(new Ctx(user, null, null));
        try {
            r.run();
        } finally {
            if (prev == null) CURRENT.remove(); else CURRENT.set(prev);
        }
    }
}
