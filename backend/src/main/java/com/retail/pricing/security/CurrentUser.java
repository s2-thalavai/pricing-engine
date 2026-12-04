package com.retail.pricing.security;

import com.retail.pricing.domain.model.Model;

import java.util.List;
import java.util.Set;

/**
 * Authenticated principal with roles and ABAC data scopes (FR-081). In production these come from IdP group
 * claims; locally from the app_user table.
 */
public record CurrentUser(String username, String displayName, String title, Set<String> roles, Set<String> approverGroups,
                          List<String> countryScope, List<String> categoryScope) {

    public static final String ANALYST = "pricing.analyst";
    public static final String APPROVER = "pricing.approver";
    public static final String CONTRACT_MANAGER = "pricing.contract.manager";
    public static final String AUDITOR = "pricing.auditor";
    public static final String ADMIN = "pricing.admin";
    public static final String OPS = "pricing.ops";

    public boolean hasRole(String role) {
        return roles.contains(role) || roles.contains(ADMIN) && !APPROVER.equals(role);
    }

    public boolean hasAnyRole(String... rs) {
        for (String r : rs) if (hasRole(r)) return true;
        return false;
    }

    public boolean inCountry(String country) {
        return countryScope.contains("*") || countryScope.contains(country);
    }

    /** Category scope entries are top-level or deeper paths; "*" means all. */
    public boolean inCategory(String categoryPath) {
        if (categoryScope.contains("*")) return true;
        return categoryScope.stream().anyMatch(s -> Model.categoryMatches(categoryPath, s));
    }
}
