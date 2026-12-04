package ru.leyman.thoth.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.leyman.thoth.api.dto.SessionResponse;
import ru.leyman.thoth.domain.Guest;
import ru.leyman.thoth.domain.Item;
import ru.leyman.thoth.domain.ItemAssignment;
import ru.leyman.thoth.domain.Session;
import ru.leyman.thoth.domain.SessionStatus;
import ru.leyman.thoth.repository.GuestRepository;
import ru.leyman.thoth.repository.ItemAssignmentRepository;
import ru.leyman.thoth.repository.ItemRepository;
import ru.leyman.thoth.repository.SessionRepository;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Логика разделения счёта по потреблённому количеству: s = v * S / P, где
 * v — количество гостя, S — стоимость позиции, P — сумма количеств всех гостей на позиции.
 * <p>
 * Каждое изменение затрагивает только строку одного гостя (другие гости не добавляются
 * и не пересчитываются) и выполняется под блокировкой строки сессии (SELECT ... FOR UPDATE).
 * Расхождение P с количеством чека более чем на 10% — предупреждение ({@link #quantityMatches}),
 * расчёт при этом не блокируется.
 */
@Service
public class BillSplitterService {

    private static final Logger log = LoggerFactory.getLogger(BillSplitterService.class);

    static final BigDecimal MAX_ROUNDING_DIFF = new BigDecimal("0.02");
    static final BigDecimal MAX_QUANTITY = new BigDecimal("99999999.99"); // NUMERIC(10,2)
    /** Допустимое расхождение суммы потреблённых количеств с количеством чека: 10%. */
    static final BigDecimal QUANTITY_TOLERANCE = new BigDecimal("0.10");
    /** Промежуточная точность деления v * S / P — с запасом до округления в копейки. */
    private static final int DIVISION_SCALE = 10;

    private final SessionRepository sessionRepository;
    private final ItemRepository itemRepository;
    private final GuestRepository guestRepository;
    private final ItemAssignmentRepository assignmentRepository;
    private final SessionService sessionService;

    public BillSplitterService(SessionRepository sessionRepository,
                               ItemRepository itemRepository,
                               GuestRepository guestRepository,
                               ItemAssignmentRepository assignmentRepository,
                               SessionService sessionService) {
        this.sessionRepository = sessionRepository;
        this.itemRepository = itemRepository;
        this.guestRepository = guestRepository;
        this.assignmentRepository = assignmentRepository;
        this.sessionService = sessionService;
    }

    // ===================================================================== количества

    /**
     * Ставит гостю потреблённое количество на позиции. Количество округляется до 2 знаков
     * HALF_UP и проверяется на [0; MAX_QUANTITY]. null — гость добавляется с количеством 0.
     * Строки других гостей не меняются.
     *
     * @return обновлённая сессия
     */
    @Transactional
    public SessionResponse assign(UUID sessionId, long userId, long itemId, long guestId, BigDecimal quantity) {
        BigDecimal consumed = normalizeQuantity(quantity);

        Session session = sessionRepository.findOwnedForUpdate(sessionId, userId)
                .orElseThrow(() -> ApiException.notFound("Сессия не найдена"));
        if (session.getStatus() != SessionStatus.READY) {
            throw ApiException.conflict("Назначать позиции можно после распознавания чека");
        }
        Item item = itemRepository.findByIdAndSessionId(itemId, sessionId)
                .orElseThrow(() -> ApiException.notFound("Позиция " + itemId + " не найдена в сессии"));
        guestRepository.findByIdAndSessionId(guestId, sessionId)
                .orElseThrow(() -> ApiException.notFound("Гость " + guestId + " не найден в сессии"));

        // Строки не удаляются (количество 0 остаётся): только обновление существующей и вставка новой
        ItemAssignment assignment = assignmentRepository.findByItemIdAndGuestId(itemId, guestId).orElse(null);
        if (assignment != null) {
            assignment.setQuantity(consumed);
        } else {
            assignmentRepository.save(new ItemAssignment(item, guestRepository.getReferenceById(guestId), consumed));
        }
        assignmentRepository.flush();
        return sessionService.get(sessionId, userId);
    }

    /** Округление до сотых HALF_UP, затем проверка 0 ≤ x ≤ MAX_QUANTITY. */
    static BigDecimal normalizeQuantity(BigDecimal raw) {
        if (raw == null) {
            return BigDecimal.ZERO.setScale(2);
        }
        BigDecimal quantity = raw.setScale(2, RoundingMode.HALF_UP);
        if (quantity.signum() < 0 || quantity.compareTo(MAX_QUANTITY) > 0) {
            throw ApiException.badRequest("Количество должно быть от 0 до " + MAX_QUANTITY.toPlainString()
                    + ", получено " + raw.toPlainString());
        }
        return quantity;
    }

    /** Сумма потреблённых количеств отличается от количества чека не более чем на 10%. */
    public static boolean quantityMatches(BigDecimal receiptQuantity, BigDecimal consumedTotal) {
        return consumedTotal.subtract(receiptQuantity).abs()
                .compareTo(receiptQuantity.multiply(QUANTITY_TOLERANCE)) <= 0;
    }

    // ==================================================================== финальный расчёт

    @Transactional(readOnly = true)
    public FinalSplit finalCalculation(UUID sessionId, long userId) {
        sessionService.requireOwned(sessionId, userId);
        return calculate(
                itemRepository.findAllBySessionIdOrderByIdAsc(sessionId).stream()
                        .map(i -> new ItemLine(i.getId(), i.getPrice(), i.getQuantity())).toList(),
                guestRepository.findAllBySessionIdOrderByCreatedAtAscIdAsc(sessionId).stream()
                        .map(Guest::getId).toList(),
                assignmentRepository.findAllBySessionIdFetched(sessionId).stream()
                        .map(a -> new Consumption(a.getItem().getId(), a.getGuest().getId(), a.getQuantity())).toList());
    }

    /** @param quantity количество позиции из чека (V) */
    public record ItemLine(long itemId, BigDecimal price, BigDecimal quantity) {
    }

    /** @param quantity потреблённое гостем количество (v) */
    public record Consumption(long itemId, long guestId, BigDecimal quantity) {
    }

    /**
     * @param guestTotals     guestId → к оплате, в сумме ровно assignedTotal
     * @param assignedTotal   сумма цен позиций, у которых есть потреблённое количество
     * @param unassignedItems позиции, которые никому не назначены (P = 0)
     * @param roundingDiff    сколько копеек добавлено (или снято) гостю с наибольшей суммой
     * @param roundingGuestId кому добавлена разница, null если разницы не было
     */
    public record FinalSplit(Map<Long, BigDecimal> guestTotals,
                             BigDecimal receiptTotal,
                             BigDecimal assignedTotal,
                             BigDecimal unassignedTotal,
                             List<Long> unassignedItems,
                             BigDecimal roundingDiff,
                             Long roundingGuestId) {
        public boolean complete() {
            return unassignedItems.isEmpty() && receiptTotal.signum() > 0;
        }
    }

    /**
     * Для каждого гостя Σ (v * S / P) по позициям, округление до копеек HALF_UP.
     * Разница между суммой округлённых итогов и суммой назначенных позиций добавляется
     * гостю с наибольшей неокруглённой суммой (при равенстве — добавленному раньше).
     * Итоги гостей всегда сходятся с чеком до копейки, даже если P ≠ V.
     */
    public static FinalSplit calculate(List<ItemLine> items, Collection<Long> guestIds, List<Consumption> consumptions) {
        BigDecimal zero = BigDecimal.ZERO.setScale(2);
        Map<Long, BigDecimal> exact = new LinkedHashMap<>();
        guestIds.forEach(id -> exact.put(id, BigDecimal.ZERO));

        Map<Long, BigDecimal> prices = items.stream()
                .collect(Collectors.toMap(ItemLine::itemId, i -> i.price().setScale(2, RoundingMode.HALF_UP),
                        (a, b) -> a, LinkedHashMap::new));

        // P = v1 + v2 + ... + vn по каждой позиции
        Map<Long, BigDecimal> consumedTotals = new LinkedHashMap<>();
        for (Consumption c : consumptions) {
            if (prices.containsKey(c.itemId())) {
                consumedTotals.merge(c.itemId(), c.quantity(), BigDecimal::add);
            }
        }
        Set<Long> assignedItems = consumedTotals.entrySet().stream()
                .filter(e -> e.getValue().signum() > 0)
                .map(Map.Entry::getKey)
                .collect(Collectors.toSet());

        for (Consumption c : consumptions) {
            BigDecimal price = prices.get(c.itemId());
            BigDecimal total = consumedTotals.get(c.itemId());
            if (price != null && total.signum() > 0) {
                exact.merge(c.guestId(),
                        price.multiply(c.quantity()).divide(total, DIVISION_SCALE, RoundingMode.HALF_UP),
                        BigDecimal::add);
            }
        }

        Map<Long, BigDecimal> totals = new LinkedHashMap<>();
        exact.forEach((guestId, amount) -> totals.put(guestId, amount.setScale(2, RoundingMode.HALF_UP)));

        BigDecimal receiptTotal = prices.values().stream().reduce(zero, BigDecimal::add);
        BigDecimal assignedTotal = prices.entrySet().stream()
                .filter(e -> assignedItems.contains(e.getKey()))
                .map(Map.Entry::getValue)
                .reduce(zero, BigDecimal::add);
        List<Long> unassigned = prices.keySet().stream().filter(id -> !assignedItems.contains(id)).toList();

        // «Умное округление»: копейки разницы — гостю с наибольшей суммой
        BigDecimal diff = assignedTotal.subtract(totals.values().stream().reduce(zero, BigDecimal::add));
        Long roundingGuest = null;
        if (diff.signum() != 0 && !totals.isEmpty()) {
            roundingGuest = exact.entrySet().stream()
                    .max(Comparator.comparing(Map.Entry<Long, BigDecimal>::getValue))
                    .map(Map.Entry::getKey)
                    .orElseThrow();
            totals.merge(roundingGuest, diff, BigDecimal::add);
            if (diff.abs().compareTo(MAX_ROUNDING_DIFF) > 0) {
                log.warn("Погрешность округления {} больше 2 копеек (гостей: {})", diff, totals.size());
            }
        }

        return new FinalSplit(totals, receiptTotal, assignedTotal, receiptTotal.subtract(assignedTotal),
                unassigned, diff, roundingGuest);
    }

    /** Сумма гостя по одной позиции для отображения: v * S / P (без «умного округления»). */
    public static BigDecimal amountFor(BigDecimal price, BigDecimal consumed, BigDecimal consumedTotal) {
        if (consumedTotal.signum() == 0) {
            return BigDecimal.ZERO.setScale(2);
        }
        return price.multiply(consumed).divide(consumedTotal, 2, RoundingMode.HALF_UP);
    }

}
