package team.washer.server.v2.domain.reservation.support;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsEventDrivenPolicy;

/**
 * 활성 예약별 마지막 SmartThings 상태 조회 시각을 기록하고, 이번 주기에 다시 조회할 차례인지 판단한다.
 *
 * <p>
 * webhook event 기반 처리가 꺼져 있으면 기존과 같이 예약마다 30초 간격으로 조회한다. 켜져 있으면 event가 상태 변화를
 * 알려 주므로 보정
 * 주기({@link SmartThingsEventDrivenPolicy#reconciliationInterval()})마다만 조회한다. 다만
 * 중단 의심 횟수가 쌓였거나 일시정지 중인 예약은 기존 연속 감지·일시정지 시간 초과 정책과 같은 간격으로 확인하도록 30초 간격을
 * 유지한다. 일시정지 중에는 상태가 바뀌지 않아 event가 오지 않으므로 보정 주기로만 조회하면 시간 초과 취소가 늦어지기 때문이다.
 * </p>
 * <p>
 * 새 event가 온 예약은 보정 주기와 관계없이 조회하되, 직전 조회 후 {@link #EVENT_MIN_INTERVAL}이 지나야
 * 조회한다. SmartThings 상태 조회 한도가 기기당 분당 12회라서 event가 몰려도 한 기기를 그보다 자주 조회하지 않기
 * 위함이다. 간격이 차지 않았으면 event를 버리지 않고 남겨 두었다가 간격이 지난 주기에 조회한다.
 * </p>
 * <p>
 * 조회 시각은 조회 성공 여부와 관계없이 기록해 실패한 예약을 매 주기 다시 호출하지 않는다. 다만 조회나 처리에 실패한 예약은 event
 * 기반 처리 중이어도 보정 주기까지 기다리지 않고 기존 polling과 같이 30초 뒤에 다시 조회한다. event로 시작한 조회가
 * 일시적으로 실패해도 완료 처리와 전원 차단이 보정 주기만큼 늦어지지 않게 하기 위함이다. 인스턴스 메모리에만 두므로 재기동 직후에는 모든
 * 활성 예약을 한 번씩 조회한다.
 * </p>
 */
@Component
@RequiredArgsConstructor
public class LifecycleReconciliationTracker {

    /** event 기반 처리가 꺼졌거나 중단 확인·일시정지 중일 때의 조회 간격 */
    public static final Duration POLLING_INTERVAL = Duration.ofSeconds(30);
    /** 새 event로 다시 조회하기까지의 최소 간격 */
    public static final Duration EVENT_MIN_INTERVAL = Duration.ofSeconds(10);

    private final SmartThingsEventDrivenPolicy eventDrivenPolicy;
    private final Map<Long, LocalDateTime> lastQueriedAt = new ConcurrentHashMap<>();
    private final Set<Long> eventPendingReservationIds = ConcurrentHashMap.newKeySet();
    private final Set<Long> failedReservationIds = ConcurrentHashMap.newKeySet();

    /**
     * 예약의 기기에 새 event가 왔음을 기록한다. 다음에 조회할 때까지 유지된다.
     */
    public void markEventTriggered(Long reservationId) {
        eventPendingReservationIds.add(reservationId);
    }

    /**
     * 새 event를 반영하려고 예약의 기기 상태를 이번 주기에 조회할 차례인지 반환한다.
     */
    public boolean isEventDue(Long reservationId, LocalDateTime now) {
        if (!eventPendingReservationIds.contains(reservationId)) {
            return false;
        }
        final var last = lastQueriedAt.get(reservationId);
        return last == null || !now.isBefore(last.plus(EVENT_MIN_INTERVAL));
    }

    /**
     * 예약의 기기 상태를 보정 조회로 이번 주기에 조회할 차례인지 반환한다.
     *
     * @param reservationId
     *            예약 ID
     * @param pollingRequired
     *            중단 의심 횟수가 쌓였거나 일시정지 중이어서 30초 간격 조회를 유지해야 하는지 여부
     * @param now
     *            현재 시각
     */
    public boolean isDue(Long reservationId, boolean pollingRequired, LocalDateTime now) {
        final var last = lastQueriedAt.get(reservationId);
        if (last == null) {
            return true;
        }
        final var interval = eventDrivenPolicy.isEnabled() && !pollingRequired
                && !failedReservationIds.contains(reservationId)
                        ? eventDrivenPolicy.reconciliationInterval()
                        : POLLING_INTERVAL;
        return !now.isBefore(last.plus(interval));
    }

    /**
     * 예약의 기기 상태를 조회한 시각을 기록한다.
     */
    public void recordQueried(Long reservationId, LocalDateTime now) {
        lastQueriedAt.put(reservationId, now);
        eventPendingReservationIds.remove(reservationId);
        failedReservationIds.remove(reservationId);
    }

    /**
     * 예약의 기기 상태 조회나 처리에 실패했음을 기록한다. 다음 조회까지 30초 간격으로 다시 조회한다.
     */
    public void recordFailed(Long reservationId) {
        failedReservationIds.add(reservationId);
    }

    /**
     * 활성 예약이 아닌 기록을 지운다.
     */
    public void retainOnly(Collection<Long> activeReservationIds) {
        final var active = Set.copyOf(activeReservationIds);
        lastQueriedAt.keySet().removeIf(reservationId -> !active.contains(reservationId));
        eventPendingReservationIds.removeIf(reservationId -> !active.contains(reservationId));
        failedReservationIds.removeIf(reservationId -> !active.contains(reservationId));
    }
}
