package com.accio.delivery;

import com.accio.delivery.service.PaymentWebhookService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EndToEndDeliveryFlowTest {

    private static final String WEBHOOK_SECRET = "whsec_aiopen_r2_test";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void fullOrderLifecycleWithContractsIdempotencyWebhookAndDispatch() throws Exception {
        // 1. Provision actors using /api/eval/actors
        String actorsReq = """
                {
                  "riders": 2,
                  "restaurants": 1,
                  "customers": 1,
                  "near": {"lat": 28.6139, "lng": 77.2090},
                  "rider_capacity": 2
                }
                """;
        MvcResult actorsRes = mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(actorsReq))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riders.length()").value(2))
                .andExpect(jsonPath("$.riders[0].capacity").value(2))
                .andExpect(jsonPath("$.restaurants.length()").value(1))
                .andExpect(jsonPath("$.customers.length()").value(1))
                .andReturn();

        JsonNode actors = objectMapper.readTree(actorsRes.getResponse().getContentAsString());
        String restId = actors.at("/restaurants/0/id").asText();
        String restToken = actors.at("/restaurants/0/token").asText();
        String custToken = actors.at("/customers/0/token").asText();
        String riderNearId = actors.at("/riders/0/id").asText();
        String riderNearToken = actors.at("/riders/0/token").asText();
        String riderFarId = actors.at("/riders/1/id").asText();
        String riderFarToken = actors.at("/riders/1/token").asText();

        // 2. Unauthenticated request returns consistent 401 JSON format
        mockMvc.perform(get("/api/orders/does-not-exist"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.status").value(401));

        // 3. Ping rider locations: rider 0 closer than rider 1
        mockMvc.perform(post("/api/riders/" + riderNearId + "/location")
                        .header("Authorization", "Bearer " + riderNearToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\": 28.6140, \"lng\": 77.2091}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/riders/" + riderFarId + "/location")
                        .header("Authorization", "Bearer " + riderFarToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\": 28.6500, \"lng\": 77.2500}"))
                .andExpect(status().isOk());

        // 4. Idempotent order creation (M2)
        String idemKey = "idem-" + UUID.randomUUID();
        String orderBody = """
                {
                  "restaurant_id": "%s",
                  "items": [{"name": "Masala Dosa", "quantity": 2, "unit_price": 150.00}],
                  "delivery_address": "Connaught Place",
                  "dropoff_lat": 28.6200,
                  "dropoff_lng": 77.2150
                }
                """.formatted(restId);

        MvcResult createRes1 = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + custToken)
                        .header("Idempotency-Key", idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.total").value(300.00))
                .andReturn();

        String orderId = objectMapper.readTree(createRes1.getResponse().getContentAsString()).get("id").asText();

        // Duplicate request with same key returns same order id (200 OK)
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + custToken)
                        .header("Idempotency-Key", idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderBody))
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotency-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(orderId));

        // 5. Reject illegal transition PLACED -> READY
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"READY\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE_TRANSITION"));

        // 6. Reject PLACED -> ACCEPTED before payment succeeds (M6)
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"ACCEPTED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAYMENT_REQUIRED"));

        // 7. Reject invalid webhook signature
        String eventId = "evt_" + UUID.randomUUID();
        String webhookBody = """
                {"id":"%s","type":"payment.succeeded","data":{"order_id":"%s","amount":300.00}}
                """.formatted(eventId, orderId).trim();
        long ts = Instant.now().getEpochSecond();
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + ts + ",v1=deadbeef")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBody))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_SIGNATURE"));

        // 8. Valid signed payment webhook succeeds & is idempotent
        String validSig = "t=" + ts + ",v1=" + PaymentWebhookService.computeHmacSha256Hex(WEBHOOK_SECRET, ts + "." + webhookBody);
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("processed"));

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("duplicate"));

        // 9. Restaurant accepts and marks READY -> nearest rider gets dispatch offer
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"ACCEPTED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"READY\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("READY"));

        MvcResult offersRes = mockMvc.perform(get("/api/riders/" + riderNearId + "/offers")
                        .header("Authorization", "Bearer " + riderNearToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers.length()").value(1))
                .andExpect(jsonPath("$.offers[0].order_id").value(orderId))
                .andReturn();

        String offerId = objectMapper.readTree(offersRes.getResponse().getContentAsString())
                .at("/offers/0/offer_id").asText();

        // Far rider should not have received the offer
        mockMvc.perform(get("/api/riders/" + riderFarId + "/offers")
                        .header("Authorization", "Bearer " + riderFarToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers.length()").value(0));

        // 10. Nearest rider accepts offer
        mockMvc.perform(post("/api/riders/" + riderNearId + "/offers/" + offerId + "/accept")
                        .header("Authorization", "Bearer " + riderNearToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.order_id").value(orderId));

        // 11. Customer asks AI support (M7) -> tool calls executed, real READY status returned
        MvcResult supportRes = mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + custToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"order_id\": \"" + orderId + "\", \"question\": \"Where is my order?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.order_status").value("READY"))
                .andExpect(jsonPath("$.tool_calls.length()").value(4))
                .andReturn();

        String supportAnswer = objectMapper.readTree(supportRes.getResponse().getContentAsString())
                .get("answer").asText();
        assertThat(supportAnswer).contains(orderId).contains("READY").contains(riderNearId);

        // 12. Rider picks up and delivers
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + riderNearToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"PICKED_UP\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PICKED_UP"));

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + riderNearToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"DELIVERED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DELIVERED"));

        // Terminal order cannot transition again
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"CANCELLED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE_TRANSITION"));

        // GET /api/orders/:id returns id, status, total
        mockMvc.perform(get("/api/orders/" + orderId)
                        .header("Authorization", "Bearer " + custToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(orderId))
                .andExpect(jsonPath("$.status").value("DELIVERED"))
                .andExpect(jsonPath("$.total").value(300.00));

        // SSE endpoint responds with text/event-stream
        mockMvc.perform(get("/api/orders/" + orderId + "/track")
                        .header("Authorization", "Bearer " + custToken))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM));
    }
}
