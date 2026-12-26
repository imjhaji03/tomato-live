package com.tomato.live.order;

import java.math.BigDecimal;
import java.util.UUID;

public record OrderResponse(UUID id, OrderStatus status, BigDecimal total) {}
