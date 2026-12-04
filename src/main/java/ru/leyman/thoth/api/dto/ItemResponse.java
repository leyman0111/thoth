package ru.leyman.thoth.api.dto;

import java.math.BigDecimal;
import java.util.List;

/**
 * Позиция чека с количеством из чека (quantity) и потреблёнными количествами гостей.
 *
 * @param quantityMismatch сумма потреблённых количеств отличается от количества чека более
 *                         чем на 10% — предупреждение для интерфейса, расчёт не блокируется
 * @param assignments      потреблённые количества в порядке добавления гостей на позицию (в том числе нулевые)
 */
public record ItemResponse(
        Long id,
        String name,
        BigDecimal price,
        BigDecimal quantity,
        String currency,
        Status status,
        boolean quantityMismatch,
        List<Assignment> assignments
) {
    public enum Status {UNASSIGNED, ASSIGNED}

    /** amount — v * S / P с округлением до копеек, для отображения. Итог гостя считается в summary. */
    public record Assignment(Long guestId, String guestName, BigDecimal quantity, BigDecimal amount) {
    }
}
