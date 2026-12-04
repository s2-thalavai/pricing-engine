package com.retail.pricing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDate;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end API flow against a real PostgreSQL 16 (Testcontainers). Run with {@code mvn verify -Pit} (needs Docker).
 * Covers AC-01 (resolution), AC-04 (MRP block), E-15, AC-08 (SoD), BR-12 routing and E-06 (version conflict).
 */
@SpringBootTest(properties = {"pricing.demo-seed=false", "pricing.simulation.cell-delay-ms=0"})
@AutoConfigureMockMvc
@Testcontainers
class ApiFlowIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @Test
    void ac01_resolveWorkedExample() throws Exception {
        String body = """
                {"storeId":"IN-BLR-0042","channel":"B2B","accountId":"B2B-00042","explain":true,
                 "lines":[{"lineId":"1","sku":"100245","uom":"EA","qty":"12"},{"lineId":"2","sku":"999999","qty":"1"}]}""";
        mvc.perform(post("/v1/prices:resolve").header("X-User", "anita.k").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.zone").value("IN-SOUTH-Z1"))
                .andExpect(jsonPath("$.lines[0].unitPrice.amount").value("459.08"))
                .andExpect(jsonPath("$.lines[0].extendedPrice.amount").value("5508.96"))
                .andExpect(jsonPath("$.lines[0].priceSource").value("CONTRACT"))
                .andExpect(jsonPath("$.lines[1].status").value("SKU_UNKNOWN"));
    }

    @Test
    void changeRequestWorkflow() throws Exception {
        String tomorrow = LocalDate.now(ZoneId.of("Asia/Kolkata")).plusDays(2) + "T00:00:00";
        JsonNode cr = call(post("/v1/change-requests").header("X-User", "anita.k").contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"IT cost pass-through\",\"reasonCode\":\"COST_CHANGE\"}"), 201);
        String id = cr.get("id").asText();

        // AC-04: MRP 1350 exceeded → BLOCK, submit refused with E-15
        cr = call(post("/v1/change-requests/" + id + "/lines").header("X-User", "anita.k").header("If-Match", "\"" + cr.get("version").asInt() + "\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"lines\":[{\"priceListCode\":\"IN-STORE-SOUTH\",\"sku\":\"100310\",\"amount\":\"1359.00\",\"effectiveFrom\":\"" + tomorrow + "\"}]}"), 200);
        assertEquals("BLOCK", cr.get("lines").get(0).get("worstResult").asText());
        mvc.perform(post("/v1/change-requests/" + id + ":submit").header("X-User", "anita.k").header("If-Match", "\"" + cr.get("version").asInt() + "\""))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("CR_HAS_BLOCKING_LINES"));

        // E-06: stale ETag
        mvc.perform(post("/v1/change-requests/" + id + ":submit").header("X-User", "anita.k").header("If-Match", "\"0\""))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));

        // correct to 1349 → competitor index WARN → routed to Pricing Manager (BR-12)
        cr = call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/v1/change-requests/" + id + "/lines/1")
                .header("X-User", "anita.k").header("If-Match", "\"" + cr.get("version").asInt() + "\"")
                .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":\"1349.00\"}"), 200);
        assertEquals("WARN", cr.get("lines").get(0).get("worstResult").asText());
        cr = call(post("/v1/change-requests/" + id + ":submit").header("X-User", "anita.k").header("If-Match", "\"" + cr.get("version").asInt() + "\""), 200);
        assertEquals("SUBMITTED", cr.get("status").asText());
        assertEquals("PRICING_MANAGER", cr.get("requiredApprovals").get(0).asText());

        // AC-08: creator cannot approve
        mvc.perform(post("/v1/change-requests/" + id + ":approve").header("X-User", "anita.k").header("If-Match", "\"" + cr.get("version").asInt() + "\""))
                .andExpect(status().isForbidden());

        // Pricing Manager approves → SCHEDULED
        cr = call(post("/v1/change-requests/" + id + ":approve").header("X-User", "priya.n").header("If-Match", "\"" + cr.get("version").asInt() + "\"")
                .contentType(MediaType.APPLICATION_JSON).content("{\"comment\":\"ok\"}"), 200);
        assertEquals("SCHEDULED", cr.get("status").asText());
    }

    @Test
    void problemJsonForBatchTooLarge() throws Exception {
        StringBuilder lines = new StringBuilder();
        for (int i = 0; i < 501; i++) lines.append(i == 0 ? "" : ",").append("{\"sku\":\"100245\",\"qty\":\"1\"}");
        mvc.perform(post("/v1/prices:resolve").header("X-User", "anita.k").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"zone\":\"IN-SOUTH-Z1\",\"channel\":\"STORE\",\"lines\":[" + lines + "]}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("BATCH_TOO_LARGE"));
        mvc.perform(get("/v1/change-requests")).andExpect(status().isUnauthorized());
    }

    private JsonNode call(org.springframework.test.web.servlet.RequestBuilder rb, int expected) throws Exception {
        MvcResult r = mvc.perform(rb).andReturn();
        assertEquals(expected, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        return json.readTree(r.getResponse().getContentAsString());
    }
}
