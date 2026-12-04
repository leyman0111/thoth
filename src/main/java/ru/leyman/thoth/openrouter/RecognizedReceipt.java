package ru.leyman.thoth.openrouter;

import java.math.BigDecimal;
import java.util.List;

/**
 * Позиции чека, как их вернула модель (до проверки и конвертации валюты).
 *
 * @param items непустой список
 */
public record RecognizedReceipt(List<Line> items) {

    /**
     * @param price    стоимость всей строки (с учётом количества)
     * @param quantity количество из чека; null, если не указано
     * @param currency как вернула модель; null, если не указана
     */
    public record Line(String name, BigDecimal price, BigDecimal quantity, String currency) {
    }
}
