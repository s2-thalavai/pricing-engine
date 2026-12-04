package com.retail.pricing.web;

import com.retail.pricing.repo.JobRepository;
import com.retail.pricing.service.ChangeRequestService;
import com.retail.pricing.service.UploadService;
import com.retail.pricing.web.dto.Dtos.AddLinesRequest;
import com.retail.pricing.web.dto.Dtos.ApplyEndingRequest;
import com.retail.pricing.web.dto.Dtos.ChangeRequestCreate;
import com.retail.pricing.web.dto.Dtos.ChangeRequestDto;
import com.retail.pricing.web.dto.Dtos.CommentBody;
import com.retail.pricing.web.dto.Dtos.CrLineInput;
import com.retail.pricing.web.dto.Dtos.Page;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.net.URI;
import java.util.List;

/** Change-request API (FRD §6, OpenAPI tag ChangeRequests). Mutations require If-Match (ETag = version). */
@RestController
@RequestMapping("/v1")
public class ChangeRequestController {

    private final ChangeRequestService service;
    private final UploadService uploads;
    private final JobRepository jobs;

    public ChangeRequestController(ChangeRequestService service, UploadService uploads, JobRepository jobs) {
        this.service = service;
        this.uploads = uploads;
        this.jobs = jobs;
    }

    @GetMapping("/change-requests")
    public Page<ChangeRequestDto> list(@RequestParam(required = false) String status, @RequestParam(required = false) String createdBy,
                                       @RequestParam(defaultValue = "50") int pageSize, @RequestParam(required = false) String pageToken) {
        int size = Math.max(1, Math.min(pageSize, 200));
        int offset = pageToken == null || pageToken.isBlank() ? 0 : Integer.parseInt(pageToken);
        List<ChangeRequestDto> items = service.list(status, createdBy, size, offset);
        return new Page<>(items, items.size() == size ? String.valueOf(offset + size) : null);
    }

    @PostMapping("/change-requests")
    public ResponseEntity<ChangeRequestDto> create(@Valid @RequestBody ChangeRequestCreate body) {
        ChangeRequestDto cr = service.create(body);
        return ResponseEntity.created(URI.create("/v1/change-requests/" + cr.id())).eTag(etag(cr)).body(cr);
    }

    @GetMapping("/change-requests/{crId}")
    public ResponseEntity<ChangeRequestDto> get(@PathVariable String crId) {
        return ok(service.get(crId));
    }

    @PostMapping("/change-requests/{crId}/lines")
    public ResponseEntity<ChangeRequestDto> addLines(@PathVariable String crId, @RequestHeader("If-Match") String ifMatch,
                                                     @Valid @RequestBody AddLinesRequest body) {
        return ok(service.addLines(crId, ifMatch, body.lines()));
    }

    @PutMapping("/change-requests/{crId}/lines/{lineNo}")
    public ResponseEntity<ChangeRequestDto> updateLine(@PathVariable String crId, @PathVariable int lineNo,
                                                       @RequestHeader("If-Match") String ifMatch, @RequestBody CrLineInput body) {
        return ok(service.updateLine(crId, lineNo, ifMatch, body));
    }

    @DeleteMapping("/change-requests/{crId}/lines/{lineNo}")
    public ResponseEntity<ChangeRequestDto> deleteLine(@PathVariable String crId, @PathVariable int lineNo, @RequestHeader("If-Match") String ifMatch) {
        return ok(service.deleteLine(crId, lineNo, ifMatch));
    }

    @PostMapping(value = "/change-requests/{crId}/uploads", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<JobRepository.UploadRow> upload(@PathVariable String crId, @RequestPart("file") MultipartFile file) throws IOException {
        JobRepository.UploadRow job = uploads.accept(crId, file);
        return ResponseEntity.accepted().location(URI.create("/v1/jobs/" + job.id())).body(job);
    }

    @GetMapping("/jobs/{jobId}")
    public JobRepository.UploadRow job(@PathVariable String jobId) {
        return jobs.upload(jobId).orElseThrow(() -> ApiException.notFound("Job " + jobId));
    }

    @GetMapping(value = "/jobs/{jobId}/errors.csv", produces = "text/csv")
    public ResponseEntity<String> jobErrors(@PathVariable String jobId) {
        String csv = jobs.uploadErrors(jobId).orElseThrow(() -> ApiException.notFound("Error file for " + jobId));
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + jobId + "-errors.csv\"").body(csv);
    }

    @PostMapping("/change-requests/{crId}:submit")
    public ResponseEntity<ChangeRequestDto> submit(@PathVariable String crId, @RequestHeader("If-Match") String ifMatch) {
        return ok(service.submit(crId, ifMatch));
    }

    @PostMapping("/change-requests/{crId}:approve")
    public ResponseEntity<ChangeRequestDto> approve(@PathVariable String crId, @RequestHeader("If-Match") String ifMatch,
                                                    @RequestBody(required = false) CommentBody body) {
        return ok(service.approve(crId, ifMatch, body == null ? null : body.comment()));
    }

    @PostMapping("/change-requests/{crId}:reject")
    public ResponseEntity<ChangeRequestDto> reject(@PathVariable String crId, @RequestHeader("If-Match") String ifMatch,
                                                   @RequestBody CommentBody body) {
        return ok(service.reject(crId, ifMatch, body.comment()));
    }

    @PostMapping("/change-requests/{crId}:withdraw")
    public ResponseEntity<ChangeRequestDto> withdraw(@PathVariable String crId, @RequestHeader("If-Match") String ifMatch) {
        return ok(service.withdraw(crId, ifMatch));
    }

    @PostMapping("/change-requests/{crId}:revise")
    public ResponseEntity<ChangeRequestDto> revise(@PathVariable String crId, @RequestHeader("If-Match") String ifMatch) {
        return ok(service.revise(crId, ifMatch));
    }

    @PostMapping("/change-requests/{crId}:cancel")
    public ResponseEntity<ChangeRequestDto> cancel(@PathVariable String crId, @RequestHeader("If-Match") String ifMatch) {
        return ok(service.cancel(crId, ifMatch));
    }

    @PostMapping("/change-requests/{crId}:apply-ending")
    public ResponseEntity<ChangeRequestDto> applyEnding(@PathVariable String crId, @RequestHeader("If-Match") String ifMatch,
                                                        @RequestBody(required = false) ApplyEndingRequest body) {
        return ok(service.applyEnding(crId, ifMatch, body == null ? null : body.lineNos()));
    }

    @PostMapping("/change-requests/{crId}:rollback")
    public ResponseEntity<ChangeRequestDto> rollback(@PathVariable String crId) {
        ChangeRequestDto cr = service.rollback(crId);
        return ResponseEntity.created(URI.create("/v1/change-requests/" + cr.id())).eTag(etag(cr)).body(cr);
    }

    private static ResponseEntity<ChangeRequestDto> ok(ChangeRequestDto cr) {
        return ResponseEntity.ok().eTag(etag(cr)).body(cr);
    }

    private static String etag(ChangeRequestDto cr) {
        return "\"" + cr.version() + "\"";
    }
}
