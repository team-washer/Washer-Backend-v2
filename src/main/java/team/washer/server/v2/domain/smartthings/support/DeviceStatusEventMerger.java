package team.washer.server.v2.domain.smartthings.support;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.springframework.stereotype.Component;

import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.AttributeState;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.ComponentStatus;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.DryerOperatingState;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.SwitchCapability;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.WasherOperatingState;
import team.washer.server.v2.domain.smartthings.entity.SmartThingsDeviceEvent;
import team.washer.server.v2.domain.smartthings.enums.MachineOperatingState;
import team.washer.server.v2.global.util.DateTimeUtil;

/**
 * SmartThings 상태 조회 snapshot에 webhook으로 받은 attribute event를 병합한다.
 *
 * <p>
 * webhook event는 attribute 한 건의 변경이라 완전한 snapshot이 아니다. 빠진 attribute를 null로 채워
 * 판정에 넘기지 않도록 항상 직접 조회한 snapshot을 기준으로 두고, 아래 규칙으로만 값을 바꾼다.
 * </p>
 * <ol>
 * <li>attribute별 watermark: 같은 attribute의 event 중 가장 늦은 event가 snapshot의 그
 * attribute 갱신 시각보다 늦을 때만 event 값으로 바꾼다. 다른 attribute의 시각과는 비교하지 않으므로, 한
 * attribute의 오래된 event가 다른 attribute의 최신 값을 되돌리거나 유효한 event가 다른 attribute 시각
 * 때문에 버려지지 않는다.</li>
 * <li>완료 신호 복원: 사이클 시작 이후 finish(세탁기)/finished(건조기) event를 받았는데, 병합한 jobState가
 * none/공백으로 리셋됐고 기기가 run/pause가 아니면 jobState를 그 완료 event 값으로 되돌린다. 완료 신호는 수십 초만
 * 유지돼 조회 시점에는 이미 사라졌을 수 있기 때문이다. 완료 event 뒤에 다른 진행 단계 event가 있으면 새 사이클이 시작된 것으로
 * 보고 복원하지 않는다. 일반 병합 event의 조회 범위 상한 밖으로 밀려난 완료 event는 호출 측이 따로 넘긴 완료 이력으로 함께
 * 본다.</li>
 * </ol>
 * <p>
 * 병합 대상은 snapshot의 main component이므로 main component event만 쓴다. 다른 component의 같은
 * capability/attribute event가 main 상태를 덮어쓰거나 완료 신호로 쓰이지 않도록 하기 위함이다.
 * </p>
 * <p>
 * 병합과 함께, snapshot에는 바뀐 값이 있는데 그 값을 알리는 event가 없던 attribute를 event 누락 후보로 반환한다.
 * 보정 조회가 실제로 잡아낸 누락을 운영 로그로 남기기 위한 관측값이며 판정에는 쓰지 않는다.
 * </p>
 */
@Component
public class DeviceStatusEventMerger {

    private static final String WASHER_CAPABILITY = "washerOperatingState";
    private static final String DRYER_CAPABILITY = "dryerOperatingState";
    private static final String SWITCH_CAPABILITY = "switch";
    private static final String MACHINE_STATE = "machineState";
    private static final String WASHER_JOB_STATE = "washerJobState";
    private static final String DRYER_JOB_STATE = "dryerJobState";
    private static final String COMPLETION_TIME = "completionTime";
    private static final String SWITCH = "switch";
    private static final String WASHER_FINISHED = "finish";
    private static final String DRYER_FINISHED = "finished";
    private static final String IDLE_JOB_STATE = "none";
    private static final String MAIN_COMPONENT = "main";

    /** 같은 attribute의 event 사이에서 더 늦은 event를 고르는 순서. 병합과 병합 결과 검증에 같은 기준을 쓴다. */
    static final Comparator<SmartThingsDeviceEvent> EVENT_ORDER = Comparator
            .comparing(SmartThingsDeviceEvent::getEventTime)
            .thenComparing(SmartThingsDeviceEvent::getId, Comparator.nullsFirst(Comparator.naturalOrder()));

    /**
     * 병합 대상 attribute({@code capability.attribute}). 이 밖의 attribute event는 병합하지
     * 않는다.
     */
    static final Set<String> MERGED_ATTRIBUTES = Set.of(key(WASHER_CAPABILITY, MACHINE_STATE),
            key(WASHER_CAPABILITY, WASHER_JOB_STATE),
            key(WASHER_CAPABILITY, COMPLETION_TIME),
            key(DRYER_CAPABILITY, MACHINE_STATE),
            key(DRYER_CAPABILITY, DRYER_JOB_STATE),
            key(DRYER_CAPABILITY, COMPLETION_TIME),
            key(SWITCH_CAPABILITY, SWITCH));

    /** 조회 직전에 바뀌어 event가 아직 도착하지 않았을 수 있는 값은 누락 후보로 보지 않는다. */
    private static final Duration EVENT_GAP_GRACE = Duration.ofSeconds(60);

    /**
     * 병합 결과
     *
     * @param status
     *            병합한 기기 상태
     * @param eventAppliedAttributes
     *            event 값으로 바뀐 attribute 목록({@code capability.attribute})
     * @param completionRecovered
     *            리셋된 jobState를 완료 event로 복원했는지 여부
     * @param eventGapAttributes
     *            event 누락 후보 attribute 목록({@code capability.attribute})
     */
    public record MergeResult(SmartThingsDeviceStatusResDto status, List<String> eventAppliedAttributes,
            boolean completionRecovered, List<String> eventGapAttributes) {
    }

    /**
     * snapshot에 event를 병합한다.
     *
     * @param snapshot
     *            SmartThings에서 직접 조회한 기기 상태
     * @param events
     *            같은 기기의 event 목록. main 이외 component의 event는 무시한다
     * @param completionHistory
     *            {@code events} 조회 범위 밖에서 따로 조회한 완료 event와 그 뒤 같은 attribute event.
     *            완료 신호 복원에만 쓰고 attribute 병합과 누락 후보 판정에는 쓰지 않는다
     * @param cycleStart
     *            완료 신호 복원 기준이 되는 예약 시작 시각. RUNNING 예약이 아니면 {@code null}로 두어 복원하지
     *            않는다
     * @param since
     *            event를 조회한 시작 시각. 이보다 앞서 바뀐 값은 누락 후보로 보지 않는다
     * @param now
     *            현재 시각
     */
    public MergeResult merge(SmartThingsDeviceStatusResDto snapshot,
            List<SmartThingsDeviceEvent> events,
            List<SmartThingsDeviceEvent> completionHistory,
            LocalDateTime cycleStart,
            LocalDateTime since,
            LocalDateTime now) {
        final var main = snapshot.components() == null ? null : snapshot.components().get(MAIN_COMPONENT);
        if (main == null) {
            return new MergeResult(snapshot, List.of(), false, List.of());
        }

        final var mainEvents = events.stream().filter(event -> MAIN_COMPONENT.equals(event.getComponentId())).toList();
        final var latestEvents = latestEventsByAttribute(mainEvents);
        final var applied = new ArrayList<String>();
        final var gaps = new ArrayList<String>();
        final var gapBefore = now.minus(EVENT_GAP_GRACE);
        final var context = new MergeContext(latestEvents, applied, gaps, since, gapBefore);

        final var washer = main.washerOperatingState();
        final var dryer = main.dryerOperatingState();
        final var switchCapability = main.switchCapability();

        var washerMachineState = context
                .resolve(WASHER_CAPABILITY, MACHINE_STATE, washer == null ? null : washer.machineState(), true);
        var washerJobState = context
                .resolve(WASHER_CAPABILITY, WASHER_JOB_STATE, washer == null ? null : washer.washerJobState(), true);
        var washerCompletionTime = context
                .resolve(WASHER_CAPABILITY, COMPLETION_TIME, washer == null ? null : washer.completionTime(), false);
        var dryerMachineState = context
                .resolve(DRYER_CAPABILITY, MACHINE_STATE, dryer == null ? null : dryer.machineState(), true);
        var dryerJobState = context
                .resolve(DRYER_CAPABILITY, DRYER_JOB_STATE, dryer == null ? null : dryer.dryerJobState(), true);
        var dryerCompletionTime = context
                .resolve(DRYER_CAPABILITY, COMPLETION_TIME, dryer == null ? null : dryer.completionTime(), false);
        final var switchState = context.resolve(SWITCH_CAPABILITY,
                SWITCH,
                switchCapability == null ? null : switchCapability.switchState(),
                true);

        var completionRecovered = false;
        if (cycleStart != null) {
            final var completionEvents = Stream.concat(completionHistory.stream(), events.stream())
                    .filter(event -> MAIN_COMPONENT.equals(event.getComponentId())).toList();
            final var recoveredWasherJob = recoverCompletion(completionEvents,
                    WASHER_CAPABILITY,
                    WASHER_JOB_STATE,
                    WASHER_FINISHED,
                    washerJobState,
                    washerMachineState,
                    cycleStart);
            if (recoveredWasherJob != washerJobState) {
                washerJobState = recoveredWasherJob;
                completionRecovered = true;
            }
            final var recoveredDryerJob = recoverCompletion(completionEvents,
                    DRYER_CAPABILITY,
                    DRYER_JOB_STATE,
                    DRYER_FINISHED,
                    dryerJobState,
                    dryerMachineState,
                    cycleStart);
            if (recoveredDryerJob != dryerJobState) {
                dryerJobState = recoveredDryerJob;
                completionRecovered = true;
            }
        }

        if (applied.isEmpty() && !completionRecovered) {
            return new MergeResult(snapshot, List.of(), false, List.copyOf(gaps));
        }

        final var mergedWasher = washer == null && washerMachineState == null && washerJobState == null
                && washerCompletionTime == null
                        ? null
                        : new WasherOperatingState(washerMachineState, washerJobState, washerCompletionTime);
        final var mergedDryer = dryer == null && dryerMachineState == null && dryerJobState == null
                && dryerCompletionTime == null
                        ? null
                        : new DryerOperatingState(dryerMachineState, dryerJobState, dryerCompletionTime);
        final var mergedSwitch = switchCapability == null && switchState == null
                ? null
                : new SwitchCapability(switchState);
        final var mergedMain = new ComponentStatus(mergedWasher, mergedDryer, mergedSwitch, main.remoteControlStatus());

        final var components = new HashMap<>(snapshot.components());
        components.put(MAIN_COMPONENT, mergedMain);
        return new MergeResult(new SmartThingsDeviceStatusResDto(Map.copyOf(components)),
                List.copyOf(applied),
                completionRecovered,
                List.copyOf(gaps));
    }

    /**
     * 사이클 시작 이후 받은 완료 event로 리셋된 jobState를 되돌린다. 복원 조건이 아니면 받은 값을 그대로 반환한다.
     */
    private AttributeState recoverCompletion(List<SmartThingsDeviceEvent> events,
            String capability,
            String jobAttribute,
            String finishedValue,
            AttributeState mergedJobState,
            AttributeState mergedMachineState,
            LocalDateTime cycleStart) {
        if (!isReset(mergedJobState) || isOperating(mergedMachineState)) {
            return mergedJobState;
        }
        final var finishedEvent = events.stream()
                .filter(event -> isAttribute(event, capability, jobAttribute)
                        && finishedValue.equalsIgnoreCase(event.getValue())
                        && !event.getEventTime().isBefore(cycleStart))
                .max(EVENT_ORDER).orElse(null);
        if (finishedEvent == null) {
            return mergedJobState;
        }
        final var restartedAfterFinish = events.stream()
                .anyMatch(event -> isAttribute(event, capability, jobAttribute)
                        && EVENT_ORDER.compare(event, finishedEvent) > 0
                        && !finishedValue.equalsIgnoreCase(event.getValue()) && !isResetValue(event.getValue()));
        if (restartedAfterFinish) {
            return mergedJobState;
        }
        return new AttributeState(finishedEvent.getValue(), toTimestamp(finishedEvent.getEventTime()), null);
    }

    /**
     * main component에서 병합 대상 attribute 하나의 값을 읽는다.
     *
     * @param main
     *            main component 상태
     * @param attributeKey
     *            {@link #MERGED_ATTRIBUTES}에 속한 {@code capability.attribute}
     * @return attribute 값. capability나 attribute가 없거나 병합 대상이 아니면 null
     */
    static String mergedAttributeValue(ComponentStatus main, String attributeKey) {
        final var washer = main.washerOperatingState();
        final var dryer = main.dryerOperatingState();
        final var switchCapability = main.switchCapability();
        final AttributeState state = switch (attributeKey) {
            case WASHER_CAPABILITY + "." + MACHINE_STATE -> washer == null ? null : washer.machineState();
            case WASHER_CAPABILITY + "." + WASHER_JOB_STATE -> washer == null ? null : washer.washerJobState();
            case WASHER_CAPABILITY + "." + COMPLETION_TIME -> washer == null ? null : washer.completionTime();
            case DRYER_CAPABILITY + "." + MACHINE_STATE -> dryer == null ? null : dryer.machineState();
            case DRYER_CAPABILITY + "." + DRYER_JOB_STATE -> dryer == null ? null : dryer.dryerJobState();
            case DRYER_CAPABILITY + "." + COMPLETION_TIME -> dryer == null ? null : dryer.completionTime();
            case SWITCH_CAPABILITY + "." + SWITCH -> switchCapability == null ? null : switchCapability.switchState();
            default -> null;
        };
        return state == null ? null : state.value();
    }

    private Map<String, SmartThingsDeviceEvent> latestEventsByAttribute(List<SmartThingsDeviceEvent> events) {
        final var latest = new HashMap<String, SmartThingsDeviceEvent>();
        for (final var event : events) {
            latest.merge(key(event.getCapability(), event.getAttribute()),
                    event,
                    (current, candidate) -> EVENT_ORDER.compare(candidate, current) > 0 ? candidate : current);
        }
        return latest;
    }

    private static boolean isAttribute(SmartThingsDeviceEvent event, String capability, String attribute) {
        return capability.equals(event.getCapability()) && attribute.equals(event.getAttribute());
    }

    private static boolean isReset(AttributeState jobState) {
        return jobState == null || isResetValue(jobState.value());
    }

    private static boolean isResetValue(String value) {
        return value == null || value.isBlank() || IDLE_JOB_STATE.equalsIgnoreCase(value);
    }

    private static boolean isOperating(AttributeState machineState) {
        return machineState != null && MachineOperatingState.from(machineState.value()).isOperating();
    }

    static String key(String capability, String attribute) {
        return capability + "." + attribute;
    }

    private static String toTimestamp(LocalDateTime eventTime) {
        return eventTime.atZone(DateTimeUtil.KOREA_ZONE).toInstant().toString();
    }

    private static LocalDateTime parseTimestamp(AttributeState state) {
        if (state == null || state.timestamp() == null || state.timestamp().isBlank()) {
            return null;
        }
        return DateTimeUtil.parseAndConvertToKoreaTime(state.timestamp());
    }

    private record MergeContext(Map<String, SmartThingsDeviceEvent> latestEvents, List<String> applied,
            List<String> gaps, LocalDateTime since, LocalDateTime gapBefore) {

        /**
         * attribute 하나의 병합 값을 정한다. event가 snapshot보다 늦으면 event 값을, 아니면 snapshot 값을 쓴다.
         * snapshot에 attribute가 아예 없을 때만 시각 비교 없이 event 값을 쓰고, 값은 있는데 갱신 시각을 알 수 없으면 조회
         * 범위 안의 오래된 event가 현재 값을 덮어쓰지 않도록 snapshot 값을 유지한다.
         */
        AttributeState resolve(String capability, String attribute, AttributeState snapshotState, boolean gapTracked) {
            final var attributeKey = key(capability, attribute);
            final var event = latestEvents.get(attributeKey);
            final var snapshotTime = parseTimestamp(snapshotState);
            if (event != null && (snapshotState == null
                    || (snapshotTime != null && event.getEventTime().isAfter(snapshotTime)))) {
                applied.add(attributeKey);
                return new AttributeState(event.getValue(),
                        toTimestamp(event.getEventTime()),
                        snapshotState == null ? null : snapshotState.unit());
            }
            if (gapTracked && isEventGap(event, snapshotState, snapshotTime)) {
                gaps.add(attributeKey);
            }
            return snapshotState;
        }

        /**
         * 조회 범위 안에서 바뀐 snapshot 값을 알리는 event가 없었는지 판단한다. 마지막 event 값이 snapshot 값과 같으면
         * 같은 값이 다시 보고된 것으로 보고 누락으로 세지 않는다.
         */
        private boolean isEventGap(SmartThingsDeviceEvent latestEvent,
                AttributeState snapshotState,
                LocalDateTime snapshotTime) {
            if (snapshotState == null || snapshotTime == null || snapshotTime.isBefore(since)
                    || !snapshotTime.isBefore(gapBefore)) {
                return false;
            }
            return latestEvent == null || latestEvent.getValue() == null
                    || !latestEvent.getValue().equalsIgnoreCase(snapshotState.value());
        }
    }
}
