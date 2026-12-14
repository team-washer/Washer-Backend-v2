package team.washer.server.v2.domain.smartthings.support;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;
import team.washer.server.v2.domain.machine.entity.Machine;
import team.washer.server.v2.domain.smartthings.entity.SmartThingsDeviceEvent;
import team.washer.server.v2.domain.smartthings.repository.SmartThingsDeviceEventRepository;
import team.washer.server.v2.global.thirdparty.smartthings.config.SmartThingsWebhookEnvironment;

/**
 * 유휴 기기 전원 차단 주기에서 SmartThings 상태를 조회할 기기를 고른다.
 *
 * <p>
 * webhook 수신이 켜져 있으면 마지막으로 알려진 {@code switch} 값이 {@code off}인 기기는 조회하지 않는다. 마지막
 * 값은 webhook event와 이 주기에서 직접 조회한 값 중 더 최근 것을 쓴다. 값이 {@code on}이거나 알 수 없는 기기만
 * 조회해 전원이 켜진 유휴 기기를 찾는다.
 * </p>
 *
 * <p>
 * event 누락이나 구독 중단에 대비해 {@link #FULL_RECONCILIATION_INTERVAL}마다 한 번은 후보 전체를
 * 조회한다. webhook 수신이 꺼져 있으면 event가 쌓이지 않으므로 매 주기 전체를 조회한다.
 * </p>
 *
 * <p>
 * 직접 조회한 값과 전체 조회 시각은 인스턴스 메모리에만 둔다. 재기동 직후 첫 주기는 전체 조회이므로 값이 비어도 다시 채워진다.
 * </p>
 */
@Component
@Slf4j
public class IdleShutdownTargetSelector {

    public static final Duration FULL_RECONCILIATION_INTERVAL = Duration.ofMinutes(60);

    private static final String SWITCH_OFF = "off";

    private final SmartThingsDeviceEventRepository deviceEventRepository;
    private final SmartThingsWebhookEnvironment webhookEnvironment;
    private final Clock clock;
    private final Map<String, KnownSwitch> observedSwitches = new ConcurrentHashMap<>();

    private LocalDateTime lastFullReconciliationAt;

    @Autowired
    public IdleShutdownTargetSelector(final SmartThingsDeviceEventRepository deviceEventRepository,
            final SmartThingsWebhookEnvironment webhookEnvironment) {
        // webhook event 시각을 서버 기본 시간대로 저장하므로 같은 기준으로 비교한다
        this(deviceEventRepository, webhookEnvironment, Clock.systemDefaultZone());
    }

    IdleShutdownTargetSelector(final SmartThingsDeviceEventRepository deviceEventRepository,
            final SmartThingsWebhookEnvironment webhookEnvironment,
            final Clock clock) {
        this.deviceEventRepository = deviceEventRepository;
        this.webhookEnvironment = webhookEnvironment;
        this.clock = clock;
    }

    /**
     * 전원 차단 후보 중 이번 주기에 SmartThings 상태를 조회할 기기를 고른다.
     *
     * @param candidates
     *            활성 예약이 없고 통세척 중이 아닌 기기
     * @return 상태를 조회할 기기. 나머지는 전원이 꺼져 있다고 보고 이번 주기에 처리하지 않는다
     */
    public synchronized List<Machine> selectQueryTargets(final List<Machine> candidates) {
        if (candidates.isEmpty() || !webhookEnvironment.enabled()) {
            return candidates;
        }

        final var now = LocalDateTime.now(clock);
        if (lastFullReconciliationAt == null
                || !now.isBefore(lastFullReconciliationAt.plus(FULL_RECONCILIATION_INTERVAL))) {
            lastFullReconciliationAt = now;
            log.info("idle shutdown full reconciliation candidates={}", candidates.size());
            return candidates;
        }

        final Map<String, KnownSwitch> latestEvents;
        try {
            latestEvents = findLatestSwitchEvents(candidates);
        } catch (Exception e) {
            log.warn("idle shutdown switch event lookup failed, querying all candidates errorType={}",
                    e.getClass().getSimpleName());
            return candidates;
        }

        return candidates.stream().filter(machine -> isPossiblyPoweredOn(machine.getDeviceId(), latestEvents)).toList();
    }

    /**
     * 직접 조회했거나 명령으로 바꾼 {@code switch} 값을 기록한다. 값이 없으면 기록하지 않는다.
     */
    public void recordObservedSwitch(final String deviceId, final String switchValue) {
        if (deviceId == null || switchValue == null || switchValue.isBlank()) {
            return;
        }
        observedSwitches.put(deviceId, new KnownSwitch(switchValue, LocalDateTime.now(clock)));
    }

    private Map<String, KnownSwitch> findLatestSwitchEvents(final List<Machine> candidates) {
        final var deviceIds = candidates.stream().map(Machine::getDeviceId).filter(id -> id != null).toList();
        final var latest = new HashMap<String, KnownSwitch>();
        for (final SmartThingsDeviceEvent event : deviceEventRepository.findLatestSwitchEvents(deviceIds)) {
            final var known = new KnownSwitch(event.getValue(), event.getEventTime());
            // 같은 시각에 값이 갈리면 켜져 있을 수 있다고 본다
            latest.merge(event.getDeviceId(), known, (existing, incoming) -> existing.isOff() ? incoming : existing);
        }
        return latest;
    }

    private boolean isPossiblyPoweredOn(final String deviceId, final Map<String, KnownSwitch> latestEvents) {
        if (deviceId == null) {
            return true;
        }
        final var fromEvent = latestEvents.get(deviceId);
        final var observed = observedSwitches.get(deviceId);
        final KnownSwitch latest;
        if (fromEvent == null) {
            latest = observed;
        } else if (observed == null) {
            latest = fromEvent;
        } else {
            latest = observed.at().isBefore(fromEvent.at()) ? fromEvent : observed;
        }
        return latest == null || !latest.isOff();
    }

    private record KnownSwitch(String value, LocalDateTime at) {

        private boolean isOff() {
            return SWITCH_OFF.equalsIgnoreCase(value);
        }
    }
}
