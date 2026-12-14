package team.washer.server.v2.domain.smartthings.support;

import java.time.Duration;
import java.time.LocalDateTime;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto;
import team.washer.server.v2.domain.smartthings.repository.SmartThingsDeviceEventRepository;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsEventDrivenPolicy;
import team.washer.server.v2.global.util.DateTimeUtil;

/**
 * 예약 lifecycle 판정에 쓸 기기 상태를 만든다.
 *
 * <p>
 * SmartThings에서 상태를 직접 조회하고, webhook event 기반 처리가 켜져 있으면 inbox의 event를
 * {@link DeviceStatusEventMerger} 규칙으로 병합한다. 꺼져 있으면 조회한 상태를 그대로 반환해 기존 polling
 * 판정과 같게 동작한다. event 조회나 병합에 실패해도 조회한 상태로 판정을 이어간다.
 * </p>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DeviceObservationSupport {

    /** RUNNING 예약이 아닐 때 병합에 쓰는 event 조회 범위 */
    private static final Duration DEFAULT_EVENT_LOOKBACK = Duration.ofMinutes(30);
    /** 오래 끝나지 않은 예약이 event를 과도하게 읽지 않도록 두는 조회 범위 상한 */
    private static final Duration MAX_EVENT_LOOKBACK = Duration.ofHours(6);

    private final DeviceStatusQuerySupport deviceStatusQuerySupport;
    private final SmartThingsDeviceEventRepository deviceEventRepository;
    private final DeviceStatusEventMerger deviceStatusEventMerger;
    private final SmartThingsEventDrivenPolicy eventDrivenPolicy;

    /**
     * 기기 상태를 조회하고 event를 병합한다. SmartThings 조회 실패는 호출 측으로 그대로 전파한다.
     *
     * @param deviceId
     *            SmartThings 기기 ID
     * @param cycleStart
     *            RUNNING 예약의 시작 시각. 완료 신호 복원 기준이며, RUNNING 예약이 아니면 {@code null}
     * @param trigger
     *            조회 계기. 운영 로그 구분용이다
     * @return 판정에 쓸 기기 상태
     */
    public SmartThingsDeviceStatusResDto observe(String deviceId, LocalDateTime cycleStart, String trigger) {
        final var snapshot = deviceStatusQuerySupport.queryDeviceStatus(deviceId);
        if (!eventDrivenPolicy.isEnabled()) {
            return snapshot;
        }
        try {
            final var now = DateTimeUtil.nowInKorea();
            final var since = resolveSince(cycleStart, now);
            final var events = deviceEventRepository
                    .findByDeviceIdAndEventTimeGreaterThanEqualOrderByEventTimeAscIdAsc(deviceId, since);
            final var result = deviceStatusEventMerger.merge(snapshot, events, cycleStart, since, now);
            if (!result.eventAppliedAttributes().isEmpty() || result.completionRecovered()) {
                log.info(
                        "lifecycle event=observation_merged deviceId={} trigger={} eventAppliedAttributes={} completionRecovered={}",
                        deviceId,
                        trigger,
                        result.eventAppliedAttributes(),
                        result.completionRecovered());
            }
            if (!result.eventGapAttributes().isEmpty()) {
                log.info("lifecycle event=reconciliation_event_gap deviceId={} trigger={} attributes={}",
                        deviceId,
                        trigger,
                        result.eventGapAttributes());
            }
            return result.status();
        } catch (Exception e) {
            log.warn("lifecycle event=observation_merge_failed deviceId={} errorType={}",
                    deviceId,
                    e.getClass().getSimpleName());
            return snapshot;
        }
    }

    private LocalDateTime resolveSince(LocalDateTime cycleStart, LocalDateTime now) {
        final var earliest = now.minus(MAX_EVENT_LOOKBACK);
        if (cycleStart == null) {
            return now.minus(DEFAULT_EVENT_LOOKBACK);
        }
        return cycleStart.isBefore(earliest) ? earliest : cycleStart;
    }
}
