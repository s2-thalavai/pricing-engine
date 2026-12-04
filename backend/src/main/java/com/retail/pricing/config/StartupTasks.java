package com.retail.pricing.config;

import com.retail.pricing.domain.CurrencyUnits;
import com.retail.pricing.repo.ChangeRequestRepository;
import com.retail.pricing.repo.ReferenceRepository;
import com.retail.pricing.repo.UserRepository;
import com.retail.pricing.security.CurrentUser;
import com.retail.pricing.security.UserContext;
import com.retail.pricing.service.ChangeRequestService;
import com.retail.pricing.web.dto.Dtos.ChangeRequestCreate;
import com.retail.pricing.web.dto.Dtos.ChangeRequestDto;
import com.retail.pricing.web.dto.Dtos.CrLineInput;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * Loads ISO 4217 minor units from the currency table and, when {@code pricing.demo-seed=true}, walks a few change
 * requests through the real workflow so the console has something to show on first start.
 */
@Component
public class StartupTasks {

    private static final Logger log = LoggerFactory.getLogger(StartupTasks.class);

    private final ReferenceRepository ref;
    private final ChangeRequestRepository crs;
    private final ChangeRequestService service;
    private final UserRepository users;
    private final PricingProperties props;
    private final Clock clock;

    public StartupTasks(ReferenceRepository ref, ChangeRequestRepository crs, ChangeRequestService service, UserRepository users,
                        PricingProperties props, Clock clock) {
        this.ref = ref;
        this.crs = crs;
        this.service = service;
        this.users = users;
        this.props = props;
        this.clock = clock;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        ref.currencies().forEach(CurrencyUnits::register);
        if (props.demoSeed() && crs.list(null, null, 5, 0).size() <= 1) {
            try {
                seed();
            } catch (Exception e) {
                log.warn("Demo seed skipped: {}", e.getMessage());
            }
        }
    }

    private void seed() {
        CurrentUser anita = users.find("anita.k").orElseThrow();
        CurrentUser priya = users.find("priya.n").orElseThrow();
        String tomorrow = LocalDate.now(clock.withZone(props.zone())).plusDays(1) + "T00:00:00";

        // 1. Auto-approved (|Δ| ≤ 5 %, no warnings) → SCHEDULED for tomorrow
        UserContext.runAs(anita, () -> {
            ChangeRequestDto cr = service.create(new ChangeRequestCreate("Staples Q4 rebase", "COST_CHANGE", "Rice and dal cost pass-through"));
            cr = service.addLines(cr.id(), q(cr), List.of(
                    line("IN-STORE-SOUTH", "100112", "275.00", tomorrow, null),
                    line("IN-STORE-SOUTH", "100118", "169.00", tomorrow, null)));
            service.submit(cr.id(), q(cr));
        });

        // 2. Markdown effective now by an approver → activates on the next scheduler tick → PUBLISHED
        UserContext.runAs(priya, () -> {
            Instant until = clock.instant().plus(6, ChronoUnit.HOURS);
            ChangeRequestDto cr = service.create(new ChangeRequestCreate("Evening mango markdown", "MARKDOWN", "Perishables sell-through"));
            cr = service.addLines(cr.id(), q(cr), List.of(line("IN-PROMO-SOUTH", "500019", "149.00", "NOW", until.toString())));
            service.submit(cr.id(), q(cr));
        });

        // 3. The FRD example: line 2 is above the competitor band (WARN) → needs the Pricing Manager
        UserContext.runAs(anita, () -> {
            ChangeRequestDto cr = service.create(new ChangeRequestCreate("Home Care cost pass-through", "COST_CHANGE", "Supplier cost increase from 1 Dec"));
            cr = service.addLines(cr.id(), q(cr), List.of(
                    line("IN-STORE-SOUTH", "100245", "519.00", tomorrow, null),
                    line("IN-STORE-SOUTH", "100310", "1359.00", tomorrow, null)));
            cr = service.updateLine(cr.id(), 2, q(cr), new CrLineInput(null, null, null, "1349.00", null, null, null, null, null));
            service.submit(cr.id(), q(cr));
        });

        // 4. A draft the manager is still working on (contains an MRP block)
        UserContext.runAs(priya, () -> {
            ChangeRequestDto cr = service.create(new ChangeRequestCreate("TV price correction", "CORRECTION", null));
            service.addLines(cr.id(), q(cr), List.of(line("IN-STORE-SOUTH", "300871", "35990.00", tomorrow, null)));
        });
        log.info("Demo change requests created");
    }

    private static String q(ChangeRequestDto cr) {
        return "\"" + cr.version() + "\"";
    }

    private static CrLineInput line(String pl, String sku, String amount, String from, String to) {
        return new CrLineInput(pl, sku, null, amount, from, to, null, null, null);
    }
}
