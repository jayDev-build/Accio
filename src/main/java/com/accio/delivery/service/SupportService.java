package com.accio.delivery.service;

import com.accio.delivery.common.ApiException;
import com.accio.delivery.config.AppProperties;
import com.accio.delivery.domain.Order;
import com.accio.delivery.domain.OrderStatus;
import com.accio.delivery.dto.SupportDtos.AskSupportRequest;
import com.accio.delivery.dto.SupportDtos.AskSupportResponse;
import com.accio.delivery.dto.SupportDtos.ToolCallRecord;
import com.accio.delivery.repository.OrderRepository;
import com.accio.delivery.security.AuthPrincipal;
import com.accio.delivery.security.Role;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class SupportService {

    private static final Logger log = LoggerFactory.getLogger(SupportService.class);
    private static final Pattern ORDER_ID_PATTERN = Pattern.compile("(ord_[a-zA-Z0-9]+)");

    private final OrderService orderService;
    private final OrderRepository orderRepository;
    private final SupportTools supportTools;
    private final ObjectMapper objectMapper;
    private final AppProperties properties;
    private final HttpClient httpClient;

    public SupportService(
            OrderService orderService,
            OrderRepository orderRepository,
            SupportTools supportTools,
            ObjectMapper objectMapper,
            AppProperties properties
    ) {
        this.orderService = orderService;
        this.orderRepository = orderRepository;
        this.supportTools = supportTools;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    public AskSupportResponse ask(AuthPrincipal principal, AskSupportRequest request) {
        String orderId = resolveOrderId(principal, request);
        Order order = orderService.getAuthorizedOrder(orderId, principal);
        SupportTools.DelayClassification delay = supportTools.classifyDelay(order);

        if (StringUtils.hasText(properties.llm().apiKey())) {
            try {
                return runWithLlm(order, delay, request.question());
            } catch (Exception ex) {
                log.warn("LLM support call failed, falling back to deterministic tool runner: {}", ex.getMessage());
            }
        }
        return runDeterministic(order, delay, request.question());
    }

    private AskSupportResponse runDeterministic(Order order, SupportTools.DelayClassification delay, String question) {
        List<ToolCallRecord> toolCalls = new ArrayList<>();
        String orderId = order.getId();

        Map<String, Object> statusResult = invokeAndRecord(toolCalls, "get_order_status", orderId);
        Map<String, Object> trackingResult = invokeAndRecord(toolCalls, "get_rider_location_and_eta", orderId);
        Map<String, Object> delayResult = invokeAndRecord(toolCalls, "classify_delay_reason", orderId);
        invokeAndRecord(toolCalls, "get_order_timeline", orderId);

        StringBuilder answer = new StringBuilder();
        answer.append("Order ").append(orderId)
                .append(" is currently ").append(statusResult.get("status"))
                .append(" (payment: ").append(statusResult.get("payment_status")).append("). ");

        if (Boolean.TRUE.equals(trackingResult.get("rider_assigned"))) {
            answer.append("Assigned rider: ").append(trackingResult.get("rider_id"));
            if (Boolean.TRUE.equals(trackingResult.get("rider_online"))) {
                answer.append(" (online");
                if (trackingResult.get("distance_km") != null && trackingResult.get("eta_seconds") != null) {
                    int mins = Math.max(1, Math.round(((Number) trackingResult.get("eta_seconds")).intValue() / 60.0f));
                    answer.append(", approx. ").append(trackingResult.get("distance_km"))
                            .append(" km away, ETA ~").append(mins).append(" min");
                }
                answer.append("). ");
            } else {
                answer.append(" (currently offline / stale location). ");
            }
        } else if (order.getStatus() == OrderStatus.READY) {
            answer.append("No rider is assigned yet. ");
        } else if (trackingResult.get("eta_seconds") != null && !order.getStatus().isTerminal()) {
            int mins = Math.max(1, Math.round(((Number) trackingResult.get("eta_seconds")).intValue() / 60.0f));
            answer.append("Estimated delivery time: ~").append(mins).append(" min. ");
        }

        answer.append(delayResult.get("summary"));

        return new AskSupportResponse(
                orderId,
                answer.toString().trim(),
                order.getStatus(),
                delay.isDelayed(),
                delay.reasonCode(),
                delay.summary(),
                toolCalls,
                "deterministic_tools"
        );
    }

    private AskSupportResponse runWithLlm(Order order, SupportTools.DelayClassification delay, String question) throws Exception {
        String orderId = order.getId();
        List<ToolCallRecord> recordedCalls = new ArrayList<>();
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of(
                "role", "system",
                "content", "You are Accio Delivery Support. ALWAYS call the provided tools before answering. " +
                        "Never invent, guess, or alter an order status, rider assignment, location, ETA, or delay reason. " +
                        "State facts strictly from tool outputs. The authorized order_id is " + orderId + "."
        ));
        messages.add(Map.of("role", "user", "content", question));

        List<Map<String, Object>> tools = buildOpenAiToolSchemas();
        String endpoint = properties.llm().baseUrl().replaceAll("/$", "") + "/chat/completions";

        for (int turn = 0; turn < 5; turn++) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", properties.llm().model());
            body.put("temperature", 0);
            body.put("messages", messages);
            body.put("tools", tools);
            body.put("tool_choice", turn == 0 ? "required" : "auto");

            HttpRequest httpReq = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + properties.llm().apiKey())
                    .timeout(Duration.ofSeconds(properties.llm().timeoutSeconds()))
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();

            HttpResponse<String> resp = httpClient.send(httpReq, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                String snippet = resp.body() != null ? resp.body().substring(0, Math.min(200, resp.body().length())) : "";
                throw new IllegalStateException("LLM HTTP " + resp.statusCode() + " " + snippet);
            }

            JsonNode root = objectMapper.readTree(resp.body());
            JsonNode messageNode = root.path("choices").get(0).path("message");
            JsonNode toolCallsNode = messageNode.path("tool_calls");

            if (toolCallsNode.isArray() && !toolCallsNode.isEmpty()) {
                messages.add(objectMapper.convertValue(messageNode, new TypeReference<>() {}));
                for (JsonNode tc : toolCallsNode) {
                    String callId = tc.path("id").asText();
                    String fnName = tc.path("function").path("name").asText();
                    // Force authorized orderId so LLM can never query another customer's order
                    Map<String, Object> result = invokeAndRecord(recordedCalls, fnName, orderId);
                    messages.add(Map.of(
                            "role", "tool",
                            "tool_call_id", callId,
                            "content", objectMapper.writeValueAsString(result)
                    ));
                }
                continue;
            }

            String finalAnswer = messageNode.path("content").asText("").trim();
            if (finalAnswer.isEmpty()) {
                break;
            }
            return new AskSupportResponse(
                    orderId,
                    finalAnswer,
                    order.getStatus(),
                    delay.isDelayed(),
                    delay.reasonCode(),
                    delay.summary(),
                    recordedCalls,
                    "llm"
            );
        }

        return runDeterministic(order, delay, question);
    }

    private Map<String, Object> invokeAndRecord(List<ToolCallRecord> records, String toolName, String orderId) {
        Map<String, Object> args = Map.of("order_id", orderId);
        Map<String, Object> result = supportTools.executeTool(toolName, orderId);
        records.add(new ToolCallRecord(toolName, args, result));
        return result;
    }

    private String resolveOrderId(AuthPrincipal principal, AskSupportRequest request) {
        if (StringUtils.hasText(request.orderId())) {
            return request.orderId().trim();
        }
        Matcher m = ORDER_ID_PATTERN.matcher(request.question());
        if (m.find()) {
            return m.group(1);
        }
        if (principal.role() == Role.CUSTOMER) {
            return orderRepository.findByCustomerIdOrderByPlacedAtDesc(principal.id())
                    .stream().findFirst().map(Order::getId)
                    .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "No orders found for this customer"));
        }
        throw ApiException.badRequest("MISSING_ORDER_ID", "Please provide order_id in the request body or question");
    }

    private List<Map<String, Object>> buildOpenAiToolSchemas() {
        return List.of(
                toolSchema("get_order_status", "Fetch the current authoritative status, payment status, total, and assignment of an order."),
                toolSchema("get_rider_location_and_eta", "Fetch the assigned rider's live online status, coordinates, distance, and ETA."),
                toolSchema("get_order_timeline", "Fetch the chronological status transition history of an order."),
                toolSchema("classify_delay_reason", "Classify whether the order is delayed and determine the operational delay reason.")
        );
    }

    private Map<String, Object> toolSchema(String name, String description) {
        return Map.of(
                "type", "function",
                "function", Map.of(
                        "name", name,
                        "description", description,
                        "parameters", Map.of(
                                "type", "object",
                                "properties", Map.of(
                                        "order_id", Map.of("type", "string", "description", "The order ID")
                                ),
                                "required", List.of("order_id")
                        )
                )
        );
    }
}
