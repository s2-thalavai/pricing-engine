package com.retail.pricing.web;

import com.retail.pricing.service.ReportService;
import com.retail.pricing.service.ResolutionService;
import com.retail.pricing.web.dto.Dtos.ResolveLineDto;
import com.retail.pricing.web.dto.Dtos.ResolveRequest;
import com.retail.pricing.web.dto.Dtos.ResolveResponse;
import com.retail.pricing.web.dto.Dtos.ResolvedLineDto;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** price-resolution-service REST surface (FRD §6). The gRPC contract in pricing.proto maps 1:1 onto the same service. */
@RestController
public class ResolutionController {

    private final ResolutionService resolution;
    private final ReportService reports;

    public ResolutionController(ResolutionService resolution, ReportService reports) {
        this.resolution = resolution;
        this.reports = reports;
    }

    @PostMapping("/v1/prices:resolve")
    public ResponseEntity<ResolveResponse> resolve(@Valid @RequestBody ResolveRequest req) {
        ResolveResponse r = resolution.resolve(req);
        return ResponseEntity.ok().header("X-Trace-Id", r.traceId()).body(r);
    }

    /** Cacheable single-item price for the storefront BFF. */
    @GetMapping("/v1/items/{sku}/price")
    public ResponseEntity<ResolvedLineDto> itemPrice(@PathVariable String sku, @RequestParam String zone, @RequestParam String channel,
                                                     @RequestParam(required = false) String asOf) {
        ResolveResponse r = resolution.resolve(new ResolveRequest(null, zone, channel, null, asOf, false,
                List.of(new ResolveLineDto("1", sku, null, "1"))));
        ResolvedLineDto line = r.lines().get(0);
        if (!"OK".equals(line.status())) throw new ApiException(404, line.status(), "Price not found", "No price for " + sku + " in " + zone + "/" + channel);
        String etag = "\"" + line.priceRecordId() + "-" + line.priceRecordVersion() + "-" + line.unitPrice().amount() + "\"";
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(30, TimeUnit.SECONDS)).eTag(etag).header("X-Trace-Id", r.traceId()).body(line);
    }

    /** FR-057 delta feed for systems that cannot consume Kafka. */
    @GetMapping("/v1/price-changes")
    public Map<String, Object> priceChanges(@RequestParam String zone, @RequestParam(required = false) String since,
                                            @RequestParam(defaultValue = "1000") int limit) {
        return reports.priceChanges(zone, since, limit);
    }
}
