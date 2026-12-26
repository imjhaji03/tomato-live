package com.tomato.live.support;

import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.auth.AuthenticatedActor;
import com.tomato.live.operations.DelayClassifier;
import com.tomato.live.operations.DelayClassifier.Observation;
import com.tomato.live.operations.DelayClassifier.Reason;
import com.tomato.live.order.OrderStatus;
import org.springframework.stereotype.Service;

@Service
class SupportService {
    record Answer(String answer, String source, @JsonProperty("tools_used") List<String> toolsUsed,
                  @JsonProperty("order_id") UUID orderId, OrderStatus status,
                  @JsonProperty("eta_seconds") Long etaSeconds, @JsonProperty("eta_minutes") Long etaMinutes,
                  @JsonProperty("eta_reason") String etaReason, @JsonProperty("delay_reason") Reason delayReason,
                  @JsonProperty("promised_at") String promisedAt, @JsonProperty("is_late") Boolean isLate) {}

    private record StatusResult(OrderStatus status, Long etaSeconds, Long etaMinutes, String etaReason) {}
    private record DelayResult(Reason reason, String promisedAt, Boolean late) {}

    private final DelayClassifier facts;
    private final CloudflareToolProvider provider;

    SupportService(DelayClassifier facts, CloudflareToolProvider provider) {
        this.facts = facts;
        this.provider = provider;
    }

    Answer ask(AuthenticatedActor customer, UUID order, String question) {
        facts.requireOwner(customer, order);
        // No transaction spans the provider call. The model has no order identifier or backend credentials.
        List<SupportTool> calls = provider.select(question);
        ToolContext context = new ToolContext(customer, order);
        StatusResult status = null;
        DelayResult delay = null;
        // Execute only validated, model-requested tools against the authorized, committed observation.
        for (SupportTool call : calls) {
            switch (call) {
                case ORDER_STATUS -> status = getOrderStatus(context);
                case DELAY_REASON -> delay = getDelayReason(context);
            }
        }
        // Supplement either tool with the remaining verified fields required by the response contract.
        if (status == null) {
            status = getOrderStatus(context);
        }
        if (delay == null) {
            delay = getDelayReason(context);
        }
        String statusText = renderStatus(status);
        String delayText = renderDelay(delay);
        boolean delayFirst = !calls.isEmpty() && calls.getFirst() == SupportTool.DELAY_REASON;
        return new Answer(delayFirst ? delayText + " " + statusText : statusText + " " + delayText,
                calls.isEmpty() ? "FALLBACK" : "AI_TOOL_CALLS", calls.stream().map(tool -> tool.name).toList(),
                order, status.status(), status.etaSeconds(), status.etaMinutes(), status.etaReason(),
                delay.reason(), delay.promisedAt(), delay.late());
    }

    private StatusResult getOrderStatus(ToolContext context) {
        var tracking = context.observation().tracking();
        return new StatusResult(tracking.status(), tracking.etaSeconds(), tracking.etaMinutes(), tracking.etaReason());
    }

    private DelayResult getDelayReason(ToolContext context) {
        var observation = context.observation();
        return new DelayResult(observation.reason(), observation.promisedAt(), observation.late());
    }

    /** Both functions share one fresh observation, scoped to the authenticated customer and requested order. */
    private final class ToolContext {
        private final AuthenticatedActor customer;
        private final UUID order;
        private Observation observation;

        private ToolContext(AuthenticatedActor customer, UUID order) {
            this.customer = customer;
            this.order = order;
        }

        private Observation observation() {
            if (observation == null) {
                observation = facts.observe(customer, order);
            }
            return observation;
        }
    }

    private static String renderStatus(StatusResult status) {
        String description = switch (status.status()) {
            case PLACED -> "Your order has been placed.";
            case ACCEPTED -> "The restaurant has accepted your order.";
            case READY -> "Your order is ready for pickup.";
            case PICKED_UP -> "Your order has been picked up.";
            case CANCELLED -> "Your order has been cancelled.";
            case DELIVERED -> "Your order has been delivered.";
        };
        if (status.status() == OrderStatus.DELIVERED || status.status() == OrderStatus.CANCELLED) {
            return description;
        }
        return description + (status.etaMinutes() == null
                ? " An arrival estimate is currently unavailable."
                : " Estimated remaining travel time is " + status.etaMinutes() + " minute(s).");
    }

    private static String renderDelay(DelayResult delay) {
        String observed = switch (delay.reason()) {
            case AWAITING_PAYMENT -> "Payment confirmation is pending.";
            case AWAITING_RESTAURANT_ACCEPTANCE -> "Payment is confirmed and restaurant acceptance is pending.";
            case RESTAURANT_PREPARING -> "The order is awaiting preparation completion.";
            case AWAITING_RIDER -> "The order is awaiting rider assignment.";
            case OFFER_TIMEOUT -> "A rider offer reached its deadline before acceptance. The order is awaiting assignment.";
            case DISPATCH_FAILED -> "The latest dispatch job failed and assignment is pending.";
            case AWAITING_PICKUP -> "A rider has accepted the offer and pickup is pending.";
            case RIDER_LOCATION_STALE -> "The assigned rider's last location update is stale.";
            case RIDER_LOCATION_MISSING -> "The assigned rider's location is unavailable.";
            case DELIVERY_IN_PROGRESS -> "Delivery is in progress.";
            case CANCELLED, DELIVERED -> "";
            case UNKNOWN -> "The current waiting condition could not be established.";
        };
        String promise;
        if (delay.promisedAt() == null) {
            promise = "No promised delivery time is recorded, so lateness cannot be determined.";
        } else if (delay.late() == null) {
            promise = "Lateness cannot be determined from the available records.";
        } else if (delay.late()) {
            promise = delay.reason() == Reason.DELIVERED ? "Delivery occurred after the promised time."
                    : "The promised delivery time has passed.";
        } else {
            promise = delay.reason() == Reason.DELIVERED ? "Delivery was within the promised time."
                    : "The promised delivery time has not passed.";
        }
        return observed.isEmpty() ? promise : observed + " " + promise;
    }
}
