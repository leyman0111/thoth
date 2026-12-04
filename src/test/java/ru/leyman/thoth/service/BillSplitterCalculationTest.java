package ru.leyman.thoth.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import ru.leyman.thoth.service.BillSplitterService.Consumption;
import ru.leyman.thoth.service.BillSplitterService.ItemLine;

import java.math.BigDecimal;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BillSplitterCalculationTest {

    private static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    @ParameterizedTest
    @CsvSource({"0.705, 0.71", "0.704, 0.70", "2.345, 2.35", "1.004, 1.00", "-0.004, 0.00", "0, 0.00", "3, 3.00"})
    void quantityRoundsHalfUp(String input, String expected) {
        assertThat(BillSplitterService.normalizeQuantity(d(input))).isEqualTo(d(expected));
    }

    @ParameterizedTest
    @CsvSource({"-0.01", "100000000", "99999999.995"})
    void quantityRejectsOutOfRange(String input) {
        assertThatThrownBy(() -> BillSplitterService.normalizeQuantity(d(input)))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getStatusCode().value()).isEqualTo(400));
    }

    @Test
    void nullQuantityMeansZero() {
        assertThat(BillSplitterService.normalizeQuantity(null)).isEqualByComparingTo("0");
    }

    @Test
    void sumOfQuantityTimesPriceOverTotalConsumed() {
        // s = v * S / P: позиция 1000₽, потребили 7 + 3 = 10 → 700 и 300
        var split = BillSplitterService.calculate(
                List.of(new ItemLine(1, d("1000.00"), d("10")), new ItemLine(2, d("300.00"), d("1"))),
                List.of(10L, 20L),
                List.of(new Consumption(1, 10, d("7")), new Consumption(1, 20, d("3")),
                        new Consumption(2, 20, d("1"))));

        assertThat(split.guestTotals()).containsEntry(10L, d("700.00")).containsEntry(20L, d("600.00"));
        assertThat(split.roundingDiff()).isEqualByComparingTo("0");
        assertThat(split.roundingGuestId()).isNull();
        assertThat(split.complete()).isTrue();
    }

    @Test
    void mismatchWithReceiptQuantitySplitsFullPriceAndDoesNotBlock() {
        // В чеке 3, гости указали 1 + 1 = 2 (расхождение больше 10%):
        // вся стоимость 300₽ всё равно делится поровну, итог не блокируется
        var split = BillSplitterService.calculate(
                List.of(new ItemLine(1, d("300.00"), d("3"))),
                List.of(10L, 20L),
                List.of(new Consumption(1, 10, d("1")), new Consumption(1, 20, d("1"))));

        assertThat(split.guestTotals()).containsEntry(10L, d("150.00")).containsEntry(20L, d("150.00"));
        assertThat(split.complete()).isTrue();
        assertThat(BillSplitterService.quantityMatches(d("3"), d("2"))).isFalse();
    }

    @Test
    void fractionalQuantities() {
        // 0.5 кг из 0.75 кг при цене 600₽ → 0.5 * 600 / 0.75 = 400
        var split = BillSplitterService.calculate(
                List.of(new ItemLine(1, d("600.00"), d("0.75"))),
                List.of(10L, 20L),
                List.of(new Consumption(1, 10, d("0.50")), new Consumption(1, 20, d("0.25"))));

        assertThat(split.guestTotals()).containsEntry(10L, d("400.00")).containsEntry(20L, d("200.00"));
    }

    @Test
    void extraKopeckIsTakenFromGuestWithLargestAmount() {
        // 0.05 / 2 = 0.025 → оба округляются до 0.03, итого 0.06 вместо 0.05
        var split = BillSplitterService.calculate(
                List.of(new ItemLine(1, d("0.05"), d("2")), new ItemLine(2, d("10.00"), d("1"))),
                List.of(10L, 20L),
                List.of(new Consumption(1, 10, d("1")), new Consumption(1, 20, d("1")),
                        new Consumption(2, 20, d("1"))));

        assertThat(split.roundingDiff()).isEqualByComparingTo("-0.01");
        assertThat(split.roundingGuestId()).isEqualTo(20L);
        assertThat(split.guestTotals()).containsEntry(10L, d("0.03")).containsEntry(20L, d("10.02"));
    }

    @Test
    void missingKopeckIsAddedToGuestWithLargestAmount() {
        // 100.01 × 10/41/49 от P = 100 → 10.001 + 41.0041 + 49.0049 = 100.00, не хватает 0.01
        var split = BillSplitterService.calculate(
                List.of(new ItemLine(1, d("100.01"), d("100"))),
                List.of(1L, 2L, 3L),
                List.of(new Consumption(1, 1, d("10")), new Consumption(1, 2, d("41")),
                        new Consumption(1, 3, d("49"))));

        assertThat(split.roundingDiff()).isEqualByComparingTo("0.01");
        assertThat(split.roundingGuestId()).isEqualTo(3L);
        assertThat(split.guestTotals()).containsEntry(1L, d("10.00"))
                .containsEntry(2L, d("41.00"))
                .containsEntry(3L, d("49.01"));
    }

    @Test
    void totalsAlwaysMatchReceiptOnRandomBills() {
        Random random = new Random(42);
        for (int run = 0; run < 2_000; run++) {
            int guests = 2 + random.nextInt(8);
            int items = 1 + random.nextInt(15);
            List<Long> guestIds = java.util.stream.LongStream.rangeClosed(1, guests).boxed().toList();
            List<ItemLine> lines = new java.util.ArrayList<>();
            List<Consumption> consumptions = new java.util.ArrayList<>();
            for (long item = 1; item <= items; item++) {
                BigDecimal receiptQuantity = BigDecimal.valueOf(1 + random.nextInt(2_000), 2);
                lines.add(new ItemLine(item, BigDecimal.valueOf(1 + random.nextInt(500_000), 2), receiptQuantity));
                // случайное разбиение потреблённого P (сотые) между случайными гостями;
                // P намеренно может отличаться от количества чека — итоги всё равно сходятся
                int left = 1 + random.nextInt(2_000);
                List<Long> takers = new java.util.ArrayList<>(guestIds);
                java.util.Collections.shuffle(takers, random);
                int count = 1 + random.nextInt(guests);
                for (int k = 0; k < count; k++) {
                    int part = k == count - 1 ? left : random.nextInt(left + 1);
                    left -= part;
                    consumptions.add(new Consumption(item, takers.get(k), BigDecimal.valueOf(part, 2)));
                }
            }
            var split = BillSplitterService.calculate(lines, guestIds, consumptions);
            assertThat(split.guestTotals().values().stream().reduce(BigDecimal.ZERO, BigDecimal::add))
                    .as("run %d", run)
                    .isEqualByComparingTo(split.receiptTotal());
            assertThat(split.roundingDiff().abs()).isLessThanOrEqualTo(BigDecimal.valueOf(guests, 2));
        }
    }

    @Test
    void unassignedItemsAreReportedSeparately() {
        var split = BillSplitterService.calculate(
                List.of(new ItemLine(1, d("500.00"), d("1")), new ItemLine(2, d("120.00"), d("2"))),
                List.of(10L),
                List.of(new Consumption(1, 10, d("1"))));

        assertThat(split.guestTotals()).containsEntry(10L, d("500.00"));
        assertThat(split.unassignedItems()).containsExactly(2L);
        assertThat(split.unassignedTotal()).isEqualByComparingTo("120.00");
        assertThat(split.complete()).isFalse();
    }

    @Test
    void zeroConsumedTotalMeansUnassigned() {
        var split = BillSplitterService.calculate(
                List.of(new ItemLine(1, d("500.00"), d("2"))),
                List.of(10L, 20L),
                List.of(new Consumption(1, 10, d("0")), new Consumption(1, 20, d("0"))));

        assertThat(split.guestTotals()).containsEntry(10L, d("0.00")).containsEntry(20L, d("0.00"));
        assertThat(split.unassignedItems()).containsExactly(1L);
        assertThat(split.complete()).isFalse();
    }

    @ParameterizedTest
    @CsvSource({
            "2, 2, true",      // точное совпадение
            "2, 1.8, true",    // ровно −10%
            "2, 2.2, true",    // ровно +10%
            "2, 1.79, false",  // больше −10%
            "2, 2.21, false",  // больше +10%
            "1, 0, false",     // никто не потребил
            "0.5, 0.45, true", // дробное количество, ровно −10%
    })
    void quantityToleranceIsTenPercent(String receipt, String consumed, boolean expected) {
        assertThat(BillSplitterService.quantityMatches(d(receipt), d(consumed))).isEqualTo(expected);
    }

    @Test
    void amountForDisplaysGuestShareOfOneItem() {
        assertThat(BillSplitterService.amountFor(d("300"), d("1"), d("3"))).isEqualByComparingTo("100.00");
        assertThat(BillSplitterService.amountFor(d("100"), d("1"), d("3"))).isEqualByComparingTo("33.33");
        assertThat(BillSplitterService.amountFor(d("300"), d("0"), d("0"))).isEqualByComparingTo("0.00");
    }
}
