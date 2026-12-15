package team.washer.server.v2.domain.smartthings.support;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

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
 * 값은 webhook event와 직접 조회한 값 중 더 최근 것을 쓴다. 값이 {@code on}이거나 알 수 없는 기기만 조회해 전원이
 * 켜진 유휴 기기를 찾는다.
 * </p>
 *
 * <p>
 * event 누락이나 구독 중단에 대비해 기기마다 {@link #DIRECT_CHECK_INTERVAL} 안에 직접 조회한 기록이 없으면
 * 마지막 값과 관계없이 조회한다. 보정 여부를 기기별 직접 조회 성공 시각으로 판단하므로, 조회에 실패한 기기는 다음 주기에 다시 조회된다.
 * webhook 수신이 꺼져 있으면 event가 쌓이지 않으므로 매 주기 전체를 조회한다.
 * </p>
 *
 * <p>
 * 직접 조회한 값은 인스턴스 메모리에만 둔다. 재기동 직후에는 기록이 없으므로 첫 주기에 전체를 조회한다.
 * </p>
 */
@Component
@Slf4j
public class IdleShutdownTargetSelector {

    public static final Duration DIRECT_CHECK_INTERVAL = Duration.ofMinutes(60);

    private static final String SWITCH_OFF = "off";

    private final SmartThingsDeviceEventRepository deviceEventRepository;
    private final SmartThingsWebhookEnvironment webhookEnvironment;
    private final Clock clock;
    private final Map<String, KnownSwitch> observedSwitches = new ConcurrentHashMap<>();

    @Autowired
    public IdleShutdownTargetSelector(final SmartThingsDeviceEventRepository deviceEventRepository,
            final SmartThingsWebhookEnvironment webhookEnvironment) {
        // 시간대는 호출할 때마다 정하므로 시계는 시각만 쓴다
        this(deviceEventRepository, webhookEnvironment, Clock.systemUTC());
    }

    IdleShutdownTargetSelector(final SmartThingsDeviceEventRepository deviceEventRepository,
            final SmartThingsWebhookEnvironment webhookEnvironment,
            final Clock clock) {
        this.deviceEventRepository = deviceEventRepository;
        this.webhookEnvironment = webhookEnvironment;
        this.clock = clock;
    }

    /**
     * 전원 차단 후보 중 이번 주기에 SmartThings 상태를 조회할 기기를 고른다. 반환한 선택 시각은 조회 직전 시각이므로, 조회 결과를
     * {@link #recordObservedSwitch}로 기록할 때 관측 시각으로 넘긴다.
     *
     * @param candidates
     *            활성 예약이 없고 통세척 중이 아닌 기기
     * @return 상태를 조회할 기기와 선택 시각. 선택되지 않은 기기는 전원이 꺼져 있다고 보고 이번 주기에 처리하지 않는다
     */
    public Selection selectQueryTargets(final List<Machine> candidates) {
        final var now = now();
        if (candidates.isEmpty() || !webhookEnvironment.enabled()) {
            return new Selection(candidates, now);
        }

        final Map<String, KnownSwitch> latestEvents;
        try {
            latestEvents = findLatestSwitchEvents(candidates.stream().map(Machine::getDeviceId).toList());
        } catch (Exception e) {
            log.warn("idle shutdown switch event lookup failed, querying all candidates errorType={}",
                    e.getClass().getSimpleName());
            return new Selection(candidates, now);
        }

        final var targets = candidates.stream().filter(machine -> needsQuery(machine.getDeviceId(), latestEvents, now))
                .toList();
        return new Selection(targets, now);
    }

    /**
     * 마지막으로 알려진 {@code switch} 값이 {@code off}라서 {@link #selectQueryTargets}가 조회하지
     * 않을 기기 중, 그 {@code off} 값을 {@code maxAge} 안에 확인한 기기를 고른다. 규칙은
     * {@link #selectQueryTargets}와 같다. 직접 조회 기록이 {@link #DIRECT_CHECK_INTERVAL} 안에
     * 있고, 그 기록과 webhook event 중 더 최근 값이 {@code off}이며, 그 값의 시각이 {@code maxAge} 안인
     * 기기만 포함한다.
     *
     * <p>
     * 직접 조회 기록은 유휴 기기 전원 차단 주기만 남긴다. 이 메서드는 기록을 바꾸지 않으므로 다른 경로에서 호출해도 전원 차단 대상 선택에
     * 영향을 주지 않는다.
     * </p>
     *
     * <p>
     * 켜짐 event가 유실되면 {@code off} 값이 실제 상태와 달라도 직접 조회 전까지 바로잡히지 않는다. {@code maxAge}는
     * 그렇게 틀린 값을 믿는 시간의 상한이다.
     * </p>
     *
     * @param deviceIds
     *            확인할 기기 ID
     * @param maxAge
     *            {@code off} 값을 믿을 최대 시간. 이보다 오래된 값만 있는 기기는 포함하지 않는다
     * @return 전원이 꺼져 있다고 볼 수 있는 기기 ID. webhook 수신이 꺼져 있거나 event 조회에 실패하면 빈 집합
     */
    public Set<String> findKnownOffDeviceIds(final Collection<String> deviceIds, final Duration maxAge) {
        if (deviceIds == null || deviceIds.isEmpty() || maxAge == null || !webhookEnvironment.enabled()) {
            return Set.of();
        }
        final var now = now();
        final var trustedSince = now.minus(maxAge);
        final Map<String, KnownSwitch> latestEvents;
        try {
            latestEvents = findLatestSwitchEvents(deviceIds);
        } catch (Exception e) {
            log.warn("known off device lookup failed, treating all devices as unknown errorType={}",
                    e.getClass().getSimpleName());
            return Set.of();
        }
        return deviceIds.stream()
                .filter(deviceId -> deviceId != null && !needsQuery(deviceId, latestEvents, now)
                        && latestKnownAt(deviceId, latestEvents).isAfter(trustedSince))
                .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * 직접 조회해 확인한 {@code switch} 값을 기록한다. 값이 없으면 기록하지 않는다.
     *
     * @param observedAt
     *            조회를 시작한 시각. 기록하는 시각을 쓰면 조회 중에 들어온 더 새로운 event를 오래된 관측값이 가릴 수 있다.
     *            webhook {@code eventTime}이 초 단위이므로 초 단위로 내려 같은 기준으로 비교한다
     */
    public void recordObservedSwitch(final String deviceId, final String switchValue, final LocalDateTime observedAt) {
        if (deviceId == null || switchValue == null || switchValue.isBlank() || observedAt == null) {
            return;
        }
        observedSwitches.put(deviceId, new KnownSwitch(switchValue, observedAt.truncatedTo(ChronoUnit.SECONDS)));
    }

    private Map<String, KnownSwitch> findLatestSwitchEvents(final Collection<String> candidateDeviceIds) {
        final var deviceIds = candidateDeviceIds.stream().filter(id -> id != null).toList();
        final var latest = new HashMap<String, KnownSwitch>();
        for (final SmartThingsDeviceEvent event : deviceEventRepository.findLatestSwitchEvents(deviceIds)) {
            final var known = new KnownSwitch(event.getValue(), event.getEventTime());
            // 같은 시각에 값이 갈리면 켜져 있을 수 있다고 본다
            latest.merge(event.getDeviceId(), known, (existing, incoming) -> existing.isOff() ? incoming : existing);
        }
        return latest;
    }

    /**
     * webhook event 시각은 저장할 때의 서버 기본 시간대로 바꾸므로 같은 기준으로 현재 시각을 구한다. 기본 시간대는 기동 중에 바뀔
     * 수 있어 빈을 만들 때 고정하지 않고 호출할 때마다 읽는다.
     */
    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneId.systemDefault());
    }

    /** {@link #needsQuery}가 false인 기기에만 쓴다. 그런 기기는 직접 조회 기록이 반드시 있다. */
    private LocalDateTime latestKnownAt(final String deviceId, final Map<String, KnownSwitch> latestEvents) {
        final var observedAt = observedSwitches.get(deviceId).at();
        final var fromEvent = latestEvents.get(deviceId);
        if (fromEvent == null || fromEvent.at().isBefore(observedAt)) {
            return observedAt;
        }
        return fromEvent.at();
    }

    private boolean needsQuery(final String deviceId,
            final Map<String, KnownSwitch> latestEvents,
            final LocalDateTime now) {
        if (deviceId == null) {
            return true;
        }
        final var observed = observedSwitches.get(deviceId);
        if (observed == null || !now.isBefore(observed.at().plus(DIRECT_CHECK_INTERVAL))) {
            return true;
        }
        final var fromEvent = latestEvents.get(deviceId);
        if (fromEvent == null || fromEvent.at().isBefore(observed.at())) {
            return !observed.isOff();
        }
        if (fromEvent.at().isAfter(observed.at())) {
            return !fromEvent.isOff();
        }
        // 같은 초 안의 event와 관측값은 선후를 알 수 없으므로 하나라도 off가 아니면 켜져 있을 수 있다고 본다
        return !(fromEvent.isOff() && observed.isOff());
    }

    /**
     * 상태를 조회할 기기와 선택 시각
     *
     * @param targets
     *            상태를 조회할 기기
     * @param selectedAt
     *            조회 직전 시각. 조회 결과의 관측 시각으로 쓴다
     */
    public record Selection(List<Machine> targets, LocalDateTime selectedAt) {
    }

    private record KnownSwitch(String value, LocalDateTime at) {

        private boolean isOff() {
            return SWITCH_OFF.equalsIgnoreCase(value);
        }
    }
}
