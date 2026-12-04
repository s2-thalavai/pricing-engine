package com.retail.pricing.web;

import com.retail.pricing.service.ContractService;
import com.retail.pricing.web.dto.Dtos.ContractDto;
import com.retail.pricing.web.dto.Dtos.ContractLineDto;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/v1/contracts")
public class ContractController {

    private final ContractService service;

    public ContractController(ContractService service) {
        this.service = service;
    }

    @GetMapping
    public Map<String, List<ContractDto>> list(@RequestParam(required = false) String accountId,
                                               @RequestParam(required = false) Integer expiringWithinDays) {
        return Map.of("items", service.list(accountId, expiringWithinDays));
    }

    @GetMapping("/{id}")
    public ResponseEntity<ContractDto> get(@PathVariable String id) {
        ContractDto c = service.get(id);
        return ResponseEntity.ok().eTag("\"" + c.version() + "\"").body(c);
    }

    @PostMapping
    public ResponseEntity<ContractDto> create(@Valid @RequestBody ContractDto body) {
        ContractDto c = service.create(body);
        return ResponseEntity.created(URI.create("/v1/contracts/" + c.id())).eTag("\"" + c.version() + "\"").body(c);
    }

    @PostMapping("/{id}/lines")
    public ContractDto addLines(@PathVariable String id, @Valid @RequestBody List<ContractLineDto> lines) {
        return service.addLines(id, lines);
    }

    @PostMapping("/{id}:{action}")
    public ResponseEntity<ContractDto> transition(@PathVariable String id, @PathVariable String action,
                                                  @RequestHeader(value = "If-Match", required = false) String ifMatch) {
        Integer v = ifMatch == null ? null : Integer.valueOf(ifMatch.replace("W/", "").replace("\"", "").trim());
        ContractDto c = service.transition(id, action, v);
        return ResponseEntity.ok().eTag("\"" + c.version() + "\"").body(c);
    }
}
