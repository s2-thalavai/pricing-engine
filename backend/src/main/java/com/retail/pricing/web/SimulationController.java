package com.retail.pricing.web;

import com.retail.pricing.service.SimulationService;
import com.retail.pricing.web.dto.Dtos.SimulationDto;
import com.retail.pricing.web.dto.Dtos.SimulationRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.net.URI;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/v1/simulations")
public class SimulationController {

    private final SimulationService service;

    public SimulationController(SimulationService service) {
        this.service = service;
    }

    @PostMapping
    public ResponseEntity<SimulationDto> start(@RequestBody SimulationRequest body) {
        SimulationDto s = service.start(body);
        return ResponseEntity.accepted().location(URI.create("/v1/simulations/" + s.id())).body(s);
    }

    @GetMapping
    public Map<String, List<SimulationDto>> list(@RequestParam(defaultValue = "20") int limit) {
        return Map.of("items", service.list(Math.min(limit, 100)));
    }

    @GetMapping("/{simId}")
    public SimulationDto get(@PathVariable String simId, @RequestParam(defaultValue = "false") boolean cells) {
        return service.get(simId, cells);
    }

    /** FR-042: progress, completed and failed events. Reconnect with Last-Event-ID to resume. */
    @GetMapping(value = "/{simId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@PathVariable String simId, @RequestHeader(value = "Last-Event-ID", required = false) Long lastEventId) {
        return service.events(simId, lastEventId);
    }
}
