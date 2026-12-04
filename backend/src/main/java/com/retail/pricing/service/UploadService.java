package com.retail.pricing.service;

import com.retail.pricing.domain.DomainException;
import com.retail.pricing.domain.workflow.CrStatus;
import com.retail.pricing.repo.ChangeRequestRepository;
import com.retail.pricing.repo.JobRepository;
import com.retail.pricing.security.CurrentUser;
import com.retail.pricing.security.UserContext;
import com.retail.pricing.web.ApiException;
import com.retail.pricing.web.dto.Dtos.CrLineInput;
import com.retail.pricing.web.dto.Dtos.TierDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * UC-02 / FR-018 bulk upload: accepts CSV (≤ 100,000 lines), returns 202 with a job id, then validates in chunks
 * of 1,000 on a worker thread. BLOCK lines are collected into a downloadable error file.
 * Columns: price_list_code,sku,uom,amount,effective_from,effective_to,tier_min_qty_N,tier_amount_N…,tier_mode
 */
@Service
public class UploadService {

    private static final Logger log = LoggerFactory.getLogger(UploadService.class);
    private static final int MAX_LINES = 100_000;
    private static final int CHUNK = 1_000;

    private final JobRepository jobs;
    private final ChangeRequestRepository crs;
    private final ChangeRequestService crService;
    private final ThreadPoolTaskExecutor executor;

    public UploadService(JobRepository jobs, ChangeRequestRepository crs, ChangeRequestService crService,
                         @Qualifier("jobExecutor") ThreadPoolTaskExecutor executor) {
        this.jobs = jobs;
        this.crs = crs;
        this.crService = crService;
        this.executor = executor;
    }

    public JobRepository.UploadRow accept(String crId, MultipartFile file) throws IOException {
        CurrentUser u = UserContext.user();
        var cr = crs.find(crId).orElseThrow(() -> ApiException.notFound("Change request " + crId));
        if (cr.status() != CrStatus.DRAFT) throw new DomainException("INVALID_STATE_TRANSITION", crId + " is " + cr.status() + "; uploads need a DRAFT");
        if (!cr.createdBy().equals(u.username())) throw ApiException.forbidden("Only the creator can upload to " + crId);
        String name = file.getOriginalFilename() == null ? "upload.csv" : file.getOriginalFilename();
        String lower = name.toLowerCase();
        if (lower.endsWith(".xlsx") || lower.endsWith(".xls"))
            throw new ApiException(415, "UNSUPPORTED_MEDIA", "Unsupported media type", "XLSX parsing is not enabled in this build; save the sheet as CSV (UTF-8)");
        if (!lower.endsWith(".csv") && !"text/csv".equals(file.getContentType()))
            throw new ApiException(415, "UNSUPPORTED_MEDIA", "Unsupported media type", "Upload a .csv file");
        String text = new String(file.getBytes(), StandardCharsets.UTF_8);
        List<String[]> rows = parse(text);
        if (rows.size() < 2) throw ApiException.badRequest("VALIDATION_FAILED", "The file has no data rows");
        if (rows.size() - 1 > MAX_LINES)
            throw new ApiException(413, "FILE_TOO_LARGE", "File too large", "At most 100,000 lines per upload (E-13); got " + (rows.size() - 1));
        String id = jobs.nextUploadId();
        jobs.insertUpload(id, crId, name, rows.size() - 1, u.username());
        executor.execute(() -> UserContext.runAs(u, () -> process(id, crId, rows, u)));
        return jobs.upload(id).orElseThrow();
    }

    private void process(String jobId, String crId, List<String[]> rows, CurrentUser u) {
        String[] header = rows.get(0);
        Map<String, Integer> col = new HashMap<>();
        for (int i = 0; i < header.length; i++) col.put(header[i].trim().toLowerCase(), i);
        List<String> required = List.of("price_list_code", "sku", "amount", "effective_from");
        for (String r : required) {
            if (!col.containsKey(r)) {
                jobs.finishUpload(jobId, "FAILED", "Missing column " + r, null);
                return;
            }
        }
        int pass = 0, warn = 0, block = 0, processed = 0;
        StringBuilder errors = new StringBuilder(String.join(",", header) + ",line_no,result,codes\n");
        try {
            jobs.uploadProgress(jobId, "RUNNING", 0, 0, 0, 0);
            for (int start = 1; start < rows.size(); start += CHUNK) {
                List<String[]> chunk = rows.subList(start, Math.min(rows.size(), start + CHUNK));
                List<CrLineInput> inputs = new ArrayList<>();
                for (String[] r : chunk) inputs.add(toInput(r, col));
                int before = crs.maxLineNo(crId);
                crService.addLinesFromJob(crId, inputs, u);
                var lines = crs.lines(crId).stream().filter(l -> l.lineNo() > before).toList();
                for (int k = 0; k < lines.size(); k++) {
                    var l = lines.get(k);
                    switch (l.worstResult()) {
                        case "BLOCK" -> {
                            block++;
                            String codes = String.join(" ", l.checks().stream().filter(c -> c.code() != null && c.result().name().equals("BLOCK")).map(c -> c.code()).toList());
                            errors.append(csvLine(chunk.get(k))).append(',').append(l.lineNo()).append(",BLOCK,").append(codes).append('\n');
                        }
                        case "WARN" -> warn++;
                        default -> pass++;
                    }
                }
                processed += chunk.size();
                jobs.uploadProgress(jobId, "RUNNING", processed, pass, warn, block);
            }
            jobs.finishUpload(jobId, "COMPLETED", pass + " PASS · " + warn + " WARN · " + block + " BLOCK", block > 0 ? errors.toString() : null);
        } catch (Exception e) {
            log.error("Upload {} failed", jobId, e);
            jobs.finishUpload(jobId, "FAILED", e.getMessage(), block > 0 ? errors.toString() : null);
        }
    }

    private static CrLineInput toInput(String[] r, Map<String, Integer> col) {
        List<TierDto> tiers = new ArrayList<>();
        for (int n = 1; n <= 10; n++) {
            String q = get(r, col, "tier_min_qty_" + n);
            String a = get(r, col, "tier_amount_" + n);
            if (q != null && a != null) tiers.add(new TierDto(q, a, null));
        }
        if (!tiers.isEmpty() && tiers.stream().noneMatch(t -> "1".equals(t.minQty()))) {
            tiers.add(0, new TierDto("1", get(r, col, "amount"), null)); // base band implied by the list amount
        }
        return new CrLineInput(get(r, col, "price_list_code"), get(r, col, "sku"), get(r, col, "uom"), get(r, col, "amount"),
                get(r, col, "effective_from"), get(r, col, "effective_to"), tiers.isEmpty() ? null : tiers, get(r, col, "tier_mode"), get(r, col, "promo_event_id"));
    }

    private static String get(String[] r, Map<String, Integer> col, String name) {
        Integer i = col.get(name);
        if (i == null || i >= r.length) return null;
        String v = r[i].trim();
        return v.isEmpty() ? null : v;
    }

    /** RFC 4180-ish CSV parser (quotes, escaped quotes, CRLF). */
    static List<String[]> parse(String text) {
        List<String[]> out = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (quoted) {
                if (ch == '"' && i + 1 < text.length() && text.charAt(i + 1) == '"') { cell.append('"'); i++; }
                else if (ch == '"') quoted = false;
                else cell.append(ch);
            } else if (ch == '"') quoted = true;
            else if (ch == ',') { row.add(cell.toString()); cell.setLength(0); }
            else if (ch == '\n' || ch == '\r') {
                if (ch == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
                row.add(cell.toString());
                cell.setLength(0);
                if (!(row.size() == 1 && row.get(0).isBlank())) out.add(row.toArray(String[]::new));
                row = new ArrayList<>();
            } else if (ch != '﻿') cell.append(ch);
        }
        if (cell.length() > 0 || !row.isEmpty()) {
            row.add(cell.toString());
            if (!(row.size() == 1 && row.get(0).isBlank())) out.add(row.toArray(String[]::new));
        }
        return out;
    }

    private static String csvLine(String[] r) {
        List<String> cells = new ArrayList<>();
        for (String c : r) cells.add(c.contains(",") || c.contains("\"") ? "\"" + c.replace("\"", "\"\"") + "\"" : c);
        return String.join(",", cells);
    }
}
