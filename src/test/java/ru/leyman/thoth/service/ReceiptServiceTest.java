package ru.leyman.thoth.service;

import org.junit.jupiter.api.Test;
import ru.leyman.thoth.config.ThothProperties;
import ru.leyman.thoth.openrouter.RecognizedReceipt;
import ru.leyman.thoth.openrouter.RecognizedReceipt.Line;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReceiptServiceTest {

    static ThothProperties properties(Map<String, BigDecimal> rates) {
        return new ThothProperties(
                new ThothProperties.OpenRouter("https://openrouter.ai/api/v1", "k", "m", List.of(),
                        Duration.ofSeconds(1), Duration.ofSeconds(1), null, "Thoth"),
                new ThothProperties.Receipt("RUB", rates, 200),
                new ThothProperties.Cors(List.of()),
                null);
    }

    private final ThothProperties props = properties(Map.of("usd", new BigDecimal("90.50")));
    private final ReceiptService service = new ReceiptService(null, null, new CurrencyConverter(props), props);

    private static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    @Test
    void keepsRublesAndConvertsForeignCurrencyByFixedRate() {
        var items = service.normalize(new RecognizedReceipt(List.of(
                new Line("Пицца  Маргарита", d("890"), d("2"), "RUB"),
                new Line("Чай", d("150.5"), null, null),
                new Line("Burger", d("12.99"), d("1"), "usd"),
                new Line("Кофе", d("200"), null, "₽"))));

        assertThat(items).containsExactly(
                new SessionService.ReceiptItem("Пицца Маргарита", d("890.00"), d("2.00"), "RUB"),
                new SessionService.ReceiptItem("Чай", d("150.50"), d("1.00"), "RUB"),
                new SessionService.ReceiptItem("Burger", d("1175.60"), d("1.00"), "RUB"),   // 12.99 × 90.50 = 1175.595
                new SessionService.ReceiptItem("Кофе", d("200.00"), d("1.00"), "RUB"));
    }

    @Test
    void invalidQuantityFallsBackToOneAndFractionalRoundsHalfUp() {
        var items = service.normalize(new RecognizedReceipt(List.of(
                new Line("А", d("100"), d("0"), "RUB"),
                new Line("Б", d("100"), d("-2"), "RUB"),
                new Line("В", d("100"), d("100000000"), "RUB"),
                new Line("Г", d("100"), d("0.001"), "RUB"),
                new Line("Д", d("100"), d("2.345"), "RUB"))));

        assertThat(items).extracting(SessionService.ReceiptItem::quantity)
                .containsExactly(d("1.00"), d("1.00"), d("1.00"), d("1.00"), d("2.35"));
    }

    @Test
    void currencyWithoutRateIsUnprocessable() {
        assertThatThrownBy(() -> service.normalize(new RecognizedReceipt(List.of(new Line("Beer", d("5"), null, "EUR")))))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("EUR")
                .satisfies(e -> assertThat(((ApiException) e).getStatusCode().value()).isEqualTo(422));
    }

    @Test
    void skipsInvalidLinesButFailsWhenNothingLeft() {
        var items = service.normalize(new RecognizedReceipt(List.of(
                new Line(" ", d("100"), null, "RUB"),
                new Line("Скидка", d("-50"), null, "RUB"),
                new Line("Хлеб", d("40"), null, "RUB"))));
        assertThat(items).extracting(SessionService.ReceiptItem::name).containsExactly("Хлеб");

        assertThatThrownBy(() -> service.normalize(new RecognizedReceipt(List.of(new Line("Скидка", d("-50"), null, "RUB")))))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getStatusCode().value()).isEqualTo(422));
    }
}
