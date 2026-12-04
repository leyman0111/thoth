package ru.leyman.thoth.api.dto;

import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;

/**
 * Потреблённое гостем количество позиции.
 * quantity округляется до 2 знаков (HALF_UP) и проверяется на ≥ 0 в сервисе.
 * Не указано — гость добавляется к позиции с количеством 0.
 */
public record AssignRequest(
        @NotNull Long itemId,
        @NotNull Long guestId,
        BigDecimal quantity
) {
}
