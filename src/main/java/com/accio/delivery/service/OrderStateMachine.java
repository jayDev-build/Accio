package com.accio.delivery.service;

import com.accio.delivery.common.ApiException;
import com.accio.delivery.domain.OrderStatus;
import com.accio.delivery.security.Role;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

@Component
public class OrderStateMachine {

    private static final Map<OrderStatus, Set<OrderStatus>> ALLOWED_TRANSITIONS = new EnumMap<>(OrderStatus.class);

    static {
        ALLOWED_TRANSITIONS.put(OrderStatus.PLACED, EnumSet.of(OrderStatus.ACCEPTED, OrderStatus.CANCELLED));
        ALLOWED_TRANSITIONS.put(OrderStatus.ACCEPTED, EnumSet.of(OrderStatus.READY, OrderStatus.CANCELLED));
        ALLOWED_TRANSITIONS.put(OrderStatus.READY, EnumSet.of(OrderStatus.PICKED_UP, OrderStatus.CANCELLED));
        ALLOWED_TRANSITIONS.put(OrderStatus.PICKED_UP, EnumSet.of(OrderStatus.DELIVERED, OrderStatus.CANCELLED));
        ALLOWED_TRANSITIONS.put(OrderStatus.DELIVERED, EnumSet.noneOf(OrderStatus.class));
        ALLOWED_TRANSITIONS.put(OrderStatus.CANCELLED, EnumSet.noneOf(OrderStatus.class));
    }

    public boolean canTransition(OrderStatus from, OrderStatus to) {
        return ALLOWED_TRANSITIONS.getOrDefault(from, Set.of()).contains(to);
    }

    public void validateTransition(OrderStatus from, OrderStatus to, Role actorRole) {
        if (!canTransition(from, to)) {
            throw ApiException.conflict(
                    "INVALID_STATE_TRANSITION",
                    "Cannot transition order from " + from + " to " + to
            );
        }

        if (actorRole == Role.ADMIN) {
            return;
        }

        switch (to) {
            case ACCEPTED, READY -> {
                if (actorRole != Role.RESTAURANT) {
                    throw ApiException.forbidden("FORBIDDEN_ROLE", "Only the restaurant or admin can mark an order " + to);
                }
            }
            case PICKED_UP, DELIVERED -> {
                if (actorRole != Role.RIDER) {
                    throw ApiException.forbidden("FORBIDDEN_ROLE", "Only the assigned rider or admin can mark an order " + to);
                }
            }
            case CANCELLED -> {
                if (from == OrderStatus.PICKED_UP) {
                    throw ApiException.forbidden("CANCELLATION_NOT_ALLOWED", "Orders cannot be cancelled after pickup except by an admin");
                }
                if (from == OrderStatus.READY && actorRole == Role.CUSTOMER) {
                    throw ApiException.forbidden("CANCELLATION_NOT_ALLOWED", "Customers cannot cancel an order once it is ready for pickup");
                }
                if (actorRole == Role.RIDER) {
                    throw ApiException.forbidden("FORBIDDEN_ROLE", "Riders cannot cancel orders");
                }
            }
            case PLACED -> throw ApiException.conflict("INVALID_STATE_TRANSITION", "Cannot transition back to PLACED");
        }
    }
}
