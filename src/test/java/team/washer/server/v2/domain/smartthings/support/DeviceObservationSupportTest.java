package team.washer.server.v2.domain.smartthings.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Limit;

import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.AttributeState;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.ComponentStatus;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.SwitchCapability;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.WasherOperatingState;
import team.washer.server.v2.domain.smartthings.entity.SmartThingsDeviceEvent;
import team.washer.server.v2.domain.smartthings.repository.SmartThingsDeviceEventRepository;
import team.washer.server.v2.global.common.error.code.ErrorCode;
import team.washer.server.v2.global.common.error.exception.ErrorCodeException;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsEventDrivenPolicy;
import team.washer.server.v2.global.util.DateTimeUtil;

@DisplayName("DeviceObservationSupport 클래스의")
class DeviceObservationSupportTest {

    private DeviceStatusQuerySupport deviceStatusQuerySupport;
    private SmartThingsDeviceEventRepository deviceEventRepository;
    private DeviceStatusEventMerger merger;
    private SmartThingsEventDrivenPolicy eventDrivenPolicy;
    private DeviceObservationSupport support;

    private final SmartThingsDeviceStatusResDto snapshot = new SmartThingsDeviceStatusResDto(Map.of("main",
            new ComponentStatus(null, null, new SwitchCapability(new AttributeState("on", null, null)), null)));

    @BeforeEach
    void setUp() {
        deviceStatusQuerySupport = mock(DeviceStatusQuerySupport.class);
        deviceEventRepository = mock(SmartThingsDeviceEventRepository.class);
        merger = mock(DeviceStatusEventMerger.class);
        eventDrivenPolicy = mock(SmartThingsEventDrivenPolicy.class);
        support = new DeviceObservationSupport(deviceStatusQuerySupport,
                deviceEventRepository,
                merger,
                eventDrivenPolicy);
        when(deviceStatusQuerySupport.queryDeviceStatus("device-1")).thenReturn(snapshot);
    }

    @Nested
    @DisplayName("observe 메서드는")
    class Describe_observe {

        @Test
        @DisplayName("event 기반 처리가 꺼져 있으면 조회한 상태를 그대로 반환하고 event를 읽지 않는다")
        void it_returns_snapshot_when_disabled() {
            // Given
            when(eventDrivenPolicy.isEnabled()).thenReturn(false);

            // When
            var result = support.observe("device-1", null, "reconciliation");

            // Then
            assertThat(result).isSameAs(snapshot);
            verify(deviceEventRepository, never())
                    .findByDeviceIdAndEventTimeGreaterThanEqualOrderByEventTimeAscIdAsc(anyString(), any());
        }

        @Test
        @DisplayName("event 기반 처리가 켜져 있으면 예약 시작 이후 event를 병합한 상태를 반환한다")
        void it_returns_merged_status_when_enabled() {
            // Given
            var cycleStart = LocalDateTime.now().minusMinutes(30);
            var merged = new SmartThingsDeviceStatusResDto(Map.of());
            when(eventDrivenPolicy.isEnabled()).thenReturn(true);
            when(deviceEventRepository.findByDeviceIdAndEventTimeGreaterThanEqualOrderByEventTimeAscIdAsc("device-1",
                    cycleStart)).thenReturn(List.of());
            when(merger.merge(eq(snapshot), eq(List.of()), eq(List.of()), eq(cycleStart), eq(cycleStart), any()))
                    .thenReturn(new DeviceStatusEventMerger.MergeResult(merged, List.of(), true, List.of()));

            // When
            var result = support.observe("device-1", cycleStart, "event");

            // Then
            assertThat(result).isSameAs(merged);
            verify(deviceEventRepository, never()).findLatestCompletionEvents(anyString(), any(), any());
        }

        @Test
        @DisplayName("event 조회에 실패하면 조회한 상태로 판정을 이어간다")
        void it_falls_back_to_snapshot_when_merge_fails() {
            // Given
            when(eventDrivenPolicy.isEnabled()).thenReturn(true);
            when(deviceEventRepository.findByDeviceIdAndEventTimeGreaterThanEqualOrderByEventTimeAscIdAsc(anyString(),
                    any())).thenThrow(new RuntimeException("db error"));

            // When
            var result = support.observe("device-1", null, "event");

            // Then
            assertThat(result).isSameAs(snapshot);
        }

        @Test
        @DisplayName("SmartThings 조회 실패는 호출 측으로 전파한다")
        void it_propagates_status_query_failure() {
            // Given
            when(deviceStatusQuerySupport.queryDeviceStatus("device-2"))
                    .thenThrow(new ErrorCodeException(ErrorCode.SMARTTHINGS_STATUS_UNAVAILABLE));

            // When & Then
            assertThatThrownBy(() -> support.observe("device-2", null, "event")).isInstanceOf(ErrorCodeException.class);
        }

        @Nested
        @DisplayName("예약 처리가 6시간 넘게 멈춘 사이 기기가 정상 완료 후 jobState를 초기화했으면")
        class Context_completionBeyondMaxLookback {

            private final LocalDateTime now = DateTimeUtil.nowInKorea();
            private final LocalDateTime cycleStart = now.minusHours(9);
            private final LocalDateTime finishedAt = now.minusHours(8);
            private final SmartThingsDeviceStatusResDto poweredOffIdle = washerStatus("stop",
                    "none",
                    "off",
                    finishedAt.plusMinutes(1));
            private final SmartThingsDeviceEvent finished = washerJobEvent("finish", finishedAt);
            private final SmartThingsDeviceEvent reset = washerJobEvent("none", finishedAt.plusMinutes(1));

            private DeviceObservationSupport realMergerSupport;

            @BeforeEach
            void setUpRealMerger() {
                realMergerSupport = new DeviceObservationSupport(deviceStatusQuerySupport,
                        deviceEventRepository,
                        new DeviceStatusEventMerger(),
                        eventDrivenPolicy);
                when(eventDrivenPolicy.isEnabled()).thenReturn(true);
                when(deviceStatusQuerySupport.queryDeviceStatus("device-3")).thenReturn(poweredOffIdle);
                when(deviceEventRepository
                        .findByDeviceIdAndEventTimeGreaterThanEqualOrderByEventTimeAscIdAsc(eq("device-3"), any()))
                        .thenReturn(List.of());
            }

            @Test
            @DisplayName("상한 밖의 완료 event로 완료 신호를 복원해 전원 꺼짐 유휴(중단 후보)가 아닌 완료로 판정한다")
            void it_recovers_completion_instead_of_interruption() {
                // Given
                var detection = new MachineStateDetectionSupport();
                when(deviceEventRepository.findLatestCompletionEvents("device-3", cycleStart, Limit.of(1)))
                        .thenReturn(List.of(finished));
                when(deviceEventRepository.findMainAttributeEventsBetween(eq(
                        "device-3"), eq("washerOperatingState"), eq("washerJobState"), eq(finishedAt), any()))
                        .thenReturn(List.of(finished, reset));

                // When
                var result = realMergerSupport.observe("device-3", cycleStart, "reconciliation");

                // Then
                assertThat(result.isJobStateFinished(true)).isTrue();
                assertThat(detection.isCompleted(result, true)).isTrue();
                assertThat(detection.isPoweredOffIdle(result, true)).isFalse();
                assertThat(detection.isCompleted(poweredOffIdle, true)).isFalse();
                assertThat(detection.isPoweredOffIdle(poweredOffIdle, true)).isTrue();
            }

            @Test
            @DisplayName("사이클 시작 이후 완료 event가 없으면 기존처럼 조회한 상태로 판정한다")
            void it_keeps_snapshot_without_completion_event() {
                // Given
                when(deviceEventRepository.findLatestCompletionEvents("device-3", cycleStart, Limit.of(1)))
                        .thenReturn(List.of());

                // When
                var result = realMergerSupport.observe("device-3", cycleStart, "reconciliation");

                // Then
                assertThat(result).isSameAs(poweredOffIdle);
                verify(deviceEventRepository, never())
                        .findMainAttributeEventsBetween(anyString(), anyString(), anyString(), any(), any());
            }

            @Test
            @DisplayName("가장 늦은 완료 event가 일반 병합 조회 범위 안에 있으면 완료 이력을 따로 읽지 않는다")
            void it_skips_history_when_latest_completion_in_window() {
                // Given
                var recentFinish = washerJobEvent("finish", now.minusHours(1));
                when(deviceEventRepository.findLatestCompletionEvents("device-3", cycleStart, Limit.of(1)))
                        .thenReturn(List.of(recentFinish));

                // When
                realMergerSupport.observe("device-3", cycleStart, "reconciliation");

                // Then
                verify(deviceEventRepository, never())
                        .findMainAttributeEventsBetween(anyString(), anyString(), anyString(), any(), any());
            }
        }
    }

    private static SmartThingsDeviceStatusResDto washerStatus(String machineState,
            String jobState,
            String switchState,
            LocalDateTime koreaTime) {
        var timestamp = koreaTime.atZone(DateTimeUtil.KOREA_ZONE).toInstant().toString();
        var washer = new WasherOperatingState(new AttributeState(machineState, timestamp, null),
                new AttributeState(jobState, timestamp, null),
                null);
        return new SmartThingsDeviceStatusResDto(Map.of("main",
                new ComponentStatus(washer,
                        null,
                        new SwitchCapability(new AttributeState(switchState, timestamp, null)),
                        null)));
    }

    private static SmartThingsDeviceEvent washerJobEvent(String value, LocalDateTime eventTime) {
        return SmartThingsDeviceEvent.builder().eventId("washerJobState" + value + eventTime).deviceId("device-3")
                .componentId("main").capability("washerOperatingState").attribute("washerJobState").value(value)
                .eventTime(eventTime).build();
    }
}
