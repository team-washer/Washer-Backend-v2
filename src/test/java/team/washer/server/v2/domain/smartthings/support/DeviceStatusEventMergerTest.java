package team.washer.server.v2.domain.smartthings.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.AttributeState;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.ComponentStatus;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.DryerOperatingState;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.RemoteControlStatus;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.SwitchCapability;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.WasherOperatingState;
import team.washer.server.v2.domain.smartthings.entity.SmartThingsDeviceEvent;
import team.washer.server.v2.domain.smartthings.enums.MachineOperatingState;
import team.washer.server.v2.global.util.DateTimeUtil;

@DisplayName("DeviceStatusEventMerger 클래스의")
class DeviceStatusEventMergerTest {

    private static final LocalDateTime CYCLE_START = LocalDateTime.of(2026, 12, 14, 10, 0);
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 14, 11, 0);

    private final DeviceStatusEventMerger merger = new DeviceStatusEventMerger();

    private static String timestamp(LocalDateTime koreaTime) {
        return koreaTime.atZone(DateTimeUtil.KOREA_ZONE).toInstant().toString();
    }

    private static AttributeState attribute(String value, LocalDateTime koreaTime) {
        return new AttributeState(value, timestamp(koreaTime), null);
    }

    private static SmartThingsDeviceStatusResDto washerStatus(AttributeState machineState,
            AttributeState jobState,
            AttributeState switchState) {
        var washer = new WasherOperatingState(machineState, jobState, null);
        var remote = new RemoteControlStatus(new AttributeState("true", null, null));
        return new SmartThingsDeviceStatusResDto(
                Map.of("main", new ComponentStatus(washer, null, new SwitchCapability(switchState), remote)));
    }

    private static SmartThingsDeviceStatusResDto dryerStatus(AttributeState machineState,
            AttributeState jobState,
            AttributeState switchState) {
        var dryer = new DryerOperatingState(machineState, jobState, null);
        return new SmartThingsDeviceStatusResDto(
                Map.of("main", new ComponentStatus(null, dryer, new SwitchCapability(switchState), null)));
    }

    private static SmartThingsDeviceEvent event(String capability,
            String attribute,
            String value,
            LocalDateTime eventTime) {
        return SmartThingsDeviceEvent.builder().eventId(capability + attribute + eventTime).deviceId("device-1")
                .componentId("main").capability(capability).attribute(attribute).value(value).eventTime(eventTime)
                .build();
    }

    private static SmartThingsDeviceEvent subComponentEvent(String capability,
            String attribute,
            String value,
            LocalDateTime eventTime) {
        return SmartThingsDeviceEvent.builder().eventId("sub" + capability + attribute + eventTime).deviceId("device-1")
                .componentId("sub").capability(capability).attribute(attribute).value(value).eventTime(eventTime)
                .build();
    }

    private DeviceStatusEventMerger.MergeResult merge(SmartThingsDeviceStatusResDto snapshot,
            List<SmartThingsDeviceEvent> events) {
        return merger.merge(snapshot, events, List.of(), CYCLE_START, CYCLE_START, NOW);
    }

    @Nested
    @DisplayName("merge 메서드는")
    class Describe_merge {

        @Nested
        @DisplayName("attribute별 갱신 시각을 비교할 때")
        class Context_attributeWatermark {

            @Test
            @DisplayName("event가 snapshot보다 늦으면 그 attribute만 event 값으로 바꾼다")
            void it_applies_newer_event() {
                // Given
                var snapshot = washerStatus(attribute("run", CYCLE_START.plusMinutes(1)),
                        attribute("wash", CYCLE_START.plusMinutes(1)),
                        attribute("on", CYCLE_START));
                var events = List.of(event("washerOperatingState", "machineState", "pause", NOW.minusSeconds(10)));

                // When
                var result = merge(snapshot, events);

                // Then
                assertThat(result.status().getOperatingState(true)).isEqualTo(MachineOperatingState.PAUSE);
                assertThat(result.status().getJobState(true)).isEqualTo("wash");
                assertThat(result.status().getSwitchStatus()).isEqualTo("on");
                assertThat(result.status().isRemoteControlEnabled()).isTrue();
                assertThat(result.eventAppliedAttributes()).containsExactly("washerOperatingState.machineState");
            }

            @Test
            @DisplayName("event가 snapshot보다 오래됐으면 최신 snapshot 값을 되돌리지 않는다")
            void it_ignores_older_event() {
                // Given
                var snapshot = washerStatus(attribute("stop", NOW.minusMinutes(5)),
                        attribute("none", NOW.minusMinutes(5)),
                        attribute("on", CYCLE_START));
                var events = List.of(event("washerOperatingState", "machineState", "run", CYCLE_START.plusMinutes(1)),
                        event("washerOperatingState", "machineState", "stop", NOW.minusMinutes(5)));

                // When
                var result = merge(snapshot, events);

                // Then
                assertThat(result.status()).isSameAs(snapshot);
                assertThat(result.eventAppliedAttributes()).isEmpty();
            }

            @Test
            @DisplayName("snapshot 값의 갱신 시각을 알 수 없으면 event로 덮어쓰지 않는다")
            void it_keeps_snapshot_without_timestamp() {
                // Given
                var snapshot = washerStatus(new AttributeState("stop", null, null),
                        attribute("none", NOW.minusMinutes(1)),
                        attribute("off", NOW.minusMinutes(1)));
                var events = List.of(event("washerOperatingState", "machineState", "run", NOW.minusMinutes(20)));

                // When
                var result = merger.merge(snapshot, events, List.of(), null, NOW.minusMinutes(30), NOW);

                // Then
                assertThat(result.status()).isSameAs(snapshot);
                assertThat(result.status().getOperatingState(true)).isEqualTo(MachineOperatingState.STOP);
            }

            @Test
            @DisplayName("snapshot에 attribute가 아예 없으면 event 값을 쓴다")
            void it_applies_event_when_snapshot_attribute_missing() {
                // Given
                var snapshot = washerStatus(null, attribute("wash", NOW.minusMinutes(1)), attribute("on", CYCLE_START));
                var events = List.of(event("washerOperatingState", "machineState", "run", NOW.minusMinutes(2)));

                // When
                var result = merge(snapshot, events);

                // Then
                assertThat(result.status().getOperatingState(true)).isEqualTo(MachineOperatingState.RUN);
                assertThat(result.eventAppliedAttributes()).containsExactly("washerOperatingState.machineState");
            }

            @Test
            @DisplayName("다른 attribute의 시각이 더 늦어도 해당 attribute의 최신 event는 반영한다")
            void it_does_not_compare_across_attributes() {
                // Given
                var snapshot = washerStatus(attribute("run", NOW.minusSeconds(5)),
                        attribute("wash", CYCLE_START.plusMinutes(1)),
                        attribute("on", CYCLE_START));
                var events = List.of(event("washerOperatingState", "washerJobState", "rinse", NOW.minusMinutes(2)));

                // When
                var result = merge(snapshot, events);

                // Then
                assertThat(result.status().getJobState(true)).isEqualTo("rinse");
                assertThat(result.status().getOperatingState(true)).isEqualTo(MachineOperatingState.RUN);
            }
        }

        @Nested
        @DisplayName("main 이외 component의 event가 있으면")
        class Context_otherComponentEvent {

            @Test
            @DisplayName("더 최신이어도 main 상태에 반영하지 않는다")
            void it_ignores_other_component_attribute() {
                // Given
                var snapshot = washerStatus(attribute("run", CYCLE_START.plusMinutes(1)),
                        attribute("wash", CYCLE_START.plusMinutes(1)),
                        attribute("on", CYCLE_START));
                var events = List
                        .of(subComponentEvent("washerOperatingState", "machineState", "stop", NOW.minusSeconds(10)));

                // When
                var result = merge(snapshot, events);

                // Then
                assertThat(result.status()).isSameAs(snapshot);
                assertThat(result.eventAppliedAttributes()).isEmpty();
            }

            @Test
            @DisplayName("완료 event여도 jobState를 복원하지 않는다")
            void it_ignores_other_component_finish() {
                // Given
                var snapshot = washerStatus(attribute("stop", NOW.minusMinutes(1)),
                        attribute("none", NOW.minusMinutes(1)),
                        attribute("off", NOW.minusMinutes(1)));
                var events = List
                        .of(subComponentEvent("washerOperatingState", "washerJobState", "finish", NOW.minusMinutes(2)));

                // When
                var result = merge(snapshot, events);

                // Then
                assertThat(result.completionRecovered()).isFalse();
                assertThat(result.status().isJobStateFinished(true)).isFalse();
            }
        }

        @Nested
        @DisplayName("사이클 시작 이후 완료 event를 받았고 jobState가 리셋됐으면")
        class Context_completionEventBeforeReset {

            @Test
            @DisplayName("세탁기 jobState를 finish로 복원한다")
            void it_recovers_washer_finish() {
                // Given
                var finishedAt = NOW.minusMinutes(3);
                var snapshot = washerStatus(attribute("stop", finishedAt.plusSeconds(30)),
                        attribute("none", finishedAt.plusSeconds(30)),
                        attribute("off", finishedAt.plusSeconds(30)));
                var events = List.of(event("washerOperatingState", "washerJobState", "spin", NOW.minusMinutes(10)),
                        event("washerOperatingState", "washerJobState", "finish", finishedAt),
                        event("washerOperatingState", "washerJobState", "none", finishedAt.plusSeconds(30)));

                // When
                var result = merge(snapshot, events);

                // Then
                assertThat(result.completionRecovered()).isTrue();
                assertThat(result.status().isJobStateFinished(true)).isTrue();
                assertThat(result.status().getJobStateTimestamp(true)).isEqualTo(timestamp(finishedAt));
                assertThat(result.status().isSwitchOff()).isTrue();
            }

            @Test
            @DisplayName("건조기 jobState를 finished로 복원한다")
            void it_recovers_dryer_finished() {
                // Given
                var finishedAt = NOW.minusMinutes(1);
                var snapshot = dryerStatus(attribute("stop", finishedAt.plusSeconds(9)),
                        attribute("none", finishedAt.plusSeconds(9)),
                        attribute("off", finishedAt.plusSeconds(9)));
                var events = List.of(event("dryerOperatingState", "dryerJobState", "finished", finishedAt));

                // When
                var result = merge(snapshot, events);

                // Then
                assertThat(result.completionRecovered()).isTrue();
                assertThat(result.status().isJobStateFinished(false)).isTrue();
            }

            @Test
            @DisplayName("기기가 아직 작동 중이면 복원하지 않는다")
            void it_does_not_recover_while_operating() {
                // Given
                var snapshot = washerStatus(attribute("run", NOW.minusMinutes(1)),
                        attribute("none", NOW.minusMinutes(1)),
                        attribute("on", CYCLE_START));
                var events = List.of(event("washerOperatingState", "washerJobState", "finish", NOW.minusMinutes(2)));

                // When
                var result = merge(snapshot, events);

                // Then
                assertThat(result.completionRecovered()).isFalse();
                assertThat(result.status().isJobStateFinished(true)).isFalse();
            }

            @Test
            @DisplayName("완료 event 뒤에 다른 진행 단계 event가 있으면 새 사이클로 보고 복원하지 않는다")
            void it_does_not_recover_after_restart() {
                // Given
                var snapshot = washerStatus(attribute("stop", NOW.minusMinutes(1)),
                        attribute("none", NOW.minusMinutes(1)),
                        attribute("off", NOW.minusMinutes(1)));
                var events = List.of(event("washerOperatingState", "washerJobState", "finish", NOW.minusMinutes(20)),
                        event("washerOperatingState", "washerJobState", "wash", NOW.minusMinutes(15)));

                // When
                var result = merge(snapshot, events);

                // Then
                assertThat(result.completionRecovered()).isFalse();
                assertThat(result.status().isJobStateReset(true)).isTrue();
            }

            @Test
            @DisplayName("완료 event와 같은 시각의 진행 단계 event가 더 뒤에 저장됐으면 새 사이클로 보고 복원하지 않는다")
            void it_does_not_recover_after_restart_at_same_time() {
                // Given
                var eventTime = NOW.minusMinutes(5);
                var snapshot = washerStatus(attribute("stop", NOW.minusMinutes(1)),
                        attribute("none", NOW.minusMinutes(1)),
                        attribute("off", NOW.minusMinutes(1)));
                var finished = event("washerOperatingState", "washerJobState", "finish", eventTime);
                var restarted = event("washerOperatingState", "washerJobState", "wash", eventTime);
                ReflectionTestUtils.setField(finished, "id", 1L);
                ReflectionTestUtils.setField(restarted, "id", 2L);

                // When
                var result = merge(snapshot, List.of(restarted, finished));

                // Then
                assertThat(result.completionRecovered()).isFalse();
                assertThat(result.status().isJobStateReset(true)).isTrue();
            }
        }

        @Nested
        @DisplayName("완료 event가 일반 병합 조회 범위 밖에 있어 완료 이력으로 따로 받으면")
        class Context_completionHistoryOutsideWindow {

            private final LocalDateTime longCycleStart = NOW.minusHours(9);
            private final LocalDateTime since = NOW.minusHours(6);

            @Test
            @DisplayName("완료 이력의 finish로 리셋된 jobState를 복원하고 attribute 병합에는 쓰지 않는다")
            void it_recovers_from_history() {
                // Given
                var finishedAt = NOW.minusHours(8);
                var snapshot = washerStatus(attribute("stop", finishedAt.plusMinutes(1)),
                        attribute("none", finishedAt.plusMinutes(1)),
                        attribute("off", finishedAt.plusMinutes(1)));
                var history = List.of(event("washerOperatingState", "washerJobState", "finish", finishedAt),
                        event("washerOperatingState", "washerJobState", "none", finishedAt.plusMinutes(1)));

                // When
                var result = merger.merge(snapshot, List.of(), history, longCycleStart, since, NOW);

                // Then
                assertThat(result.completionRecovered()).isTrue();
                assertThat(result.status().isJobStateFinished(true)).isTrue();
                assertThat(result.status().getJobStateTimestamp(true)).isEqualTo(timestamp(finishedAt));
                assertThat(result.eventAppliedAttributes()).isEmpty();
            }

            @Test
            @DisplayName("완료 이력 안에서 완료 뒤 새 사이클이 시작됐으면 복원하지 않는다")
            void it_does_not_recover_after_restart_in_history() {
                // Given
                var finishedAt = NOW.minusHours(8);
                var snapshot = washerStatus(attribute("stop", NOW.minusHours(7)),
                        attribute("none", NOW.minusHours(7)),
                        attribute("off", NOW.minusHours(7)));
                var history = List.of(event("washerOperatingState", "washerJobState", "finish", finishedAt),
                        event("washerOperatingState", "washerJobState", "aIRinse", finishedAt.plusMinutes(30)));

                // When
                var result = merger.merge(snapshot, List.of(), history, longCycleStart, since, NOW);

                // Then
                assertThat(result.completionRecovered()).isFalse();
                assertThat(result.status().isJobStateReset(true)).isTrue();
            }

            @Test
            @DisplayName("일반 병합 event에서 완료 뒤 새 사이클이 시작됐으면 복원하지 않는다")
            void it_does_not_recover_after_restart_in_window() {
                // Given
                var finishedAt = NOW.minusHours(8);
                var snapshot = washerStatus(attribute("stop", NOW.minusMinutes(5)),
                        attribute("none", NOW.minusMinutes(5)),
                        attribute("off", NOW.minusMinutes(5)));
                var history = List.of(event("washerOperatingState", "washerJobState", "finish", finishedAt));
                var events = List.of(
                        event("washerOperatingState", "washerJobState", "weightSensing", NOW.minusHours(1)),
                        event("washerOperatingState", "washerJobState", "none", NOW.minusMinutes(5)));

                // When
                var result = merger.merge(snapshot, events, history, longCycleStart, since, NOW);

                // Then
                assertThat(result.completionRecovered()).isFalse();
                assertThat(result.status().isJobStateReset(true)).isTrue();
            }
        }

        @Nested
        @DisplayName("완료 event가 복원 조건을 벗어나면")
        class Context_completionEventOutOfCycle {

            @Test
            @DisplayName("사이클 시작 전 완료 event로는 복원하지 않는다")
            void it_ignores_previous_cycle_finish() {
                // Given
                var snapshot = washerStatus(attribute("stop", NOW.minusMinutes(1)),
                        attribute("none", NOW.minusMinutes(1)),
                        attribute("off", NOW.minusMinutes(1)));
                var events = List
                        .of(event("washerOperatingState", "washerJobState", "finish", CYCLE_START.minusMinutes(5)));

                // When
                var result = merge(snapshot, events);

                // Then
                assertThat(result.completionRecovered()).isFalse();
            }

            @Test
            @DisplayName("RUNNING 예약이 아니면(사이클 시작 시각이 없으면) 복원하지 않는다")
            void it_ignores_without_cycle_start() {
                // Given
                var snapshot = washerStatus(attribute("stop", NOW.minusMinutes(1)),
                        attribute("none", NOW.minusMinutes(1)),
                        attribute("off", NOW.minusMinutes(1)));
                var events = List.of(event("washerOperatingState", "washerJobState", "finish", NOW.minusMinutes(2)));

                // When
                var result = merger.merge(snapshot, events, List.of(), null, CYCLE_START, NOW);

                // Then
                assertThat(result.completionRecovered()).isFalse();
                assertThat(result.status().isJobStateFinished(true)).isFalse();
            }
        }

        @Nested
        @DisplayName("snapshot 값이 바뀌었는데 그 값을 알린 event가 없으면")
        class Context_eventGap {

            @Test
            @DisplayName("event 누락 후보로 반환한다")
            void it_reports_gap() {
                // Given
                var snapshot = washerStatus(attribute("stop", NOW.minusMinutes(3)),
                        attribute("wash", CYCLE_START.plusMinutes(1)),
                        attribute("on", CYCLE_START.minusMinutes(1)));
                var events = List.of(event("washerOperatingState", "machineState", "run", CYCLE_START.plusMinutes(1)),
                        event("washerOperatingState", "washerJobState", "wash", CYCLE_START.plusMinutes(1)));

                // When
                var result = merge(snapshot, events);

                // Then
                assertThat(result.eventGapAttributes()).containsExactly("washerOperatingState.machineState");
            }

            @Test
            @DisplayName("조회 직전에 바뀐 값은 event가 오는 중일 수 있어 누락으로 보지 않는다")
            void it_ignores_recent_change() {
                // Given
                var snapshot = washerStatus(attribute("stop", NOW.minusSeconds(20)),
                        attribute("wash", CYCLE_START.plusMinutes(1)),
                        attribute("on", CYCLE_START.minusMinutes(1)));
                var events = List.of(event("washerOperatingState", "machineState", "run", CYCLE_START.plusMinutes(1)),
                        event("washerOperatingState", "washerJobState", "wash", CYCLE_START.plusMinutes(1)));

                // When
                var result = merge(snapshot, events);

                // Then
                assertThat(result.eventGapAttributes()).isEmpty();
            }
        }
    }
}
