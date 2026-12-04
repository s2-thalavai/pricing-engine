package com.retail.pricing.web;

import com.retail.pricing.config.PricingProperties;
import com.retail.pricing.repo.ReferenceRepository;
import com.retail.pricing.repo.UserRepository;
import com.retail.pricing.security.CurrentUser;
import com.retail.pricing.security.UserContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.util.List;
import java.util.Map;

/** Reference data for the console (zones, price lists, items, accounts) and the current user. */
@RestController
public class ReferenceController {

    private final ReferenceRepository ref;
    private final UserRepository users;
    private final Clock clock;
    private final PricingProperties props;

    public ReferenceController(ReferenceRepository ref, UserRepository users, Clock clock, PricingProperties props) {
        this.ref = ref;
        this.users = users;
        this.clock = clock;
        this.props = props;
    }

    @GetMapping("/v1/me")
    public CurrentUser me() {
        CurrentUser u = UserContext.user();
        users.touchLogin(u.username(), clock.instant());
        return u;
    }

    @GetMapping("/v1/reference/zones")
    public Map<String, Object> zones() {
        return Map.of("items", ref.zones());
    }

    @GetMapping("/v1/reference/stores")
    public Map<String, Object> stores() {
        return Map.of("items", ref.stores());
    }

    @GetMapping("/v1/reference/price-lists")
    public Map<String, Object> priceLists() {
        return Map.of("items", ref.priceLists());
    }

    @GetMapping("/v1/reference/items")
    public Map<String, Object> items(@RequestParam(required = false) String q, @RequestParam(defaultValue = "50") int limit) {
        return Map.of("items", ref.searchItems(q, limit));
    }

    @GetMapping("/v1/reference/accounts")
    public Map<String, Object> accounts() {
        return Map.of("items", ref.accounts());
    }

    @GetMapping("/v1/reference/categories")
    public Map<String, Object> categories() {
        return Map.of("items", ref.categories());
    }

    /** Development only: the user switcher in the console lists provisioned users. Disabled when dev-auth is off. */
    @GetMapping("/v1/dev/users")
    public List<Map<String, Object>> devUsers() {
        if (!props.devAuth()) throw ApiException.notFound("Resource");
        return users.listWithLogin();
    }
}
