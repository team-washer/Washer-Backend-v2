package team.washer.server.v2.domain.smartthings.support;

import java.time.Duration;
import java.util.HashSet;
import java.util.Set;

import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import team.washer.server.v2.domain.smartthings.entity.SmartThingsDeviceEvent;
import team.washer.server.v2.domain.smartthings.enums.SmartThingsDeviceEventStatus;
import team.washer.server.v2.domain.smartthings.repository.SmartThingsDeviceEventRepository;
import team.washer.server.v2.global.util.DateTimeUtil;

/**
 * webhook inbox에서 아직 처리하지 않은 event를 가져가고, 예약 lifecycle을 바로 처리해야 하는 기기를 골라낸다.
 *
 * <p>
 * 가져간 event는 처리 전에 {@code PROCESSED}로 바꾼다. 처리 계기 event는 행마다 아직
 * {@code RECEIVED}일 때만 바꾸고, 이 호출이 실제로 바꾼 event의 기기만 반환한다. 여러 인스턴스가 같은 event를
 * 동시에 가져가려 해도 한쪽만 처리하며, 일부 event만 먼저 가져간 경우에도 다른 인스턴스 몫의 기기를 처리하지 않는다. 처리 계기가
 * 아닌 event는 한 번에 바꾼다. 가져간 뒤 처리에 실패하면 event로는 다시 처리하지 않고, 보정 조회가 그 예약을 다시 확인한다.
 * </p>
 * <p>
 * 발생한 지 {@link #TRIGGER_LOOKBACK}이 지난 event는 처리 계기로 쓰지 않고 바로 {@code PROCESSED}로
 * 바꾼다. event 기반 처리를 꺼 둔 동안 쌓인 event가 나중에 켰을 때 새 event보다 먼저 처리되어 처리를 늦추지 않도록 하기
 * 위함이다. 이런 event도 상태 병합에는 그대로 쓰이며, 그 사이의 상태 변화는 보정 조회가 반영한다.
 * </p>
 * <p>
 * 작동 상태, 진행 단계, 전원 event만 처리 계기로 삼는다. 완료 예정 시각만 바뀐 event는 판정 결과를 바꾸지 않으므로 보정 조회
 * 때 반영한다.
 * </p>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DeviceEventTriggerSupport {

    private static final int CLAIM_BATCH_SIZE = 500;
    /** 처리 계기로 쓰는 event의 발생 시각 범위 */
    static final Duration TRIGGER_LOOKBACK = Duration.ofMinutes(10);
    private static final Set<String> TRIGGER_ATTRIBUTES = Set
            .of("machineState", "washerJobState", "dryerJobState", "switch");

    private final SmartThingsDeviceEventRepository deviceEventRepository;

    /**
     * 처리하지 않은 event를 가져가고, 그중 lifecycle 처리 계기가 되는 event가 있는 기기 ID를 반환한다.
     */
    @Transactional
    public Set<String> claimTriggeredDeviceIds() {
        final var since = DateTimeUtil.nowInKorea().minus(TRIGGER_LOOKBACK);
        final var skipped = deviceEventRepository.updateStatusByEventTimeBefore(SmartThingsDeviceEventStatus.RECEIVED,
                SmartThingsDeviceEventStatus.PROCESSED,
                since);
        if (skipped > 0) {
            log.info("lifecycle event=stale_device_events_skipped count={} since={}", skipped, since);
        }
        final var events = deviceEventRepository.findByStatusAndEventTimeGreaterThanEqualOrderByEventTimeAsc(
                SmartThingsDeviceEventStatus.RECEIVED,
                since,
                Limit.of(CLAIM_BATCH_SIZE));
        if (events.isEmpty()) {
            return Set.of();
        }
        final var nonTriggerIds = events.stream().filter(event -> !isTrigger(event)).map(SmartThingsDeviceEvent::getId)
                .toList();
        if (!nonTriggerIds.isEmpty()) {
            deviceEventRepository.updateStatusByIdIn(nonTriggerIds,
                    SmartThingsDeviceEventStatus.RECEIVED,
                    SmartThingsDeviceEventStatus.PROCESSED);
        }
        final var deviceIds = new HashSet<String>();
        for (final var event : events) {
            if (isTrigger(event) && deviceEventRepository.updateStatusById(event.getId(),
                    SmartThingsDeviceEventStatus.RECEIVED,
                    SmartThingsDeviceEventStatus.PROCESSED) == 1) {
                deviceIds.add(event.getDeviceId());
            }
        }
        return Set.copyOf(deviceIds);
    }

    private static boolean isTrigger(SmartThingsDeviceEvent event) {
        return TRIGGER_ATTRIBUTES.contains(event.getAttribute());
    }
}
