package team.washer.server.v2.domain.smartthings.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Limit;
import org.springframework.test.util.ReflectionTestUtils;

import team.washer.server.v2.domain.smartthings.entity.SmartThingsDeviceEvent;
import team.washer.server.v2.domain.smartthings.enums.SmartThingsDeviceEventStatus;
import team.washer.server.v2.domain.smartthings.repository.SmartThingsDeviceEventRepository;

@DisplayName("DeviceEventTriggerSupport 클래스의")
class DeviceEventTriggerSupportTest {

    private SmartThingsDeviceEventRepository deviceEventRepository;
    private DeviceEventTriggerSupport support;

    @BeforeEach
    void setUp() {
        deviceEventRepository = mock(SmartThingsDeviceEventRepository.class);
        support = new DeviceEventTriggerSupport(deviceEventRepository);
    }

    private static SmartThingsDeviceEvent event(long id, String deviceId, String capability, String attribute) {
        var event = SmartThingsDeviceEvent.builder().eventId("event-" + id).deviceId(deviceId).componentId("main")
                .capability(capability).attribute(attribute).value("value")
                .eventTime(LocalDateTime.of(2026, 12, 14, 12, 0)).build();
        ReflectionTestUtils.setField(event, "id", id);
        return event;
    }

    @Nested
    @DisplayName("claimTriggeredDeviceIds 메서드는")
    class Describe_claimTriggeredDeviceIds {

        @Test
        @DisplayName("새 event를 PROCESSED로 가져가고 처리 계기 attribute가 있는 기기만 반환한다")
        void it_claims_and_returns_trigger_devices() {
            // Given
            var events = List.of(event(1L, "device-1", "washerOperatingState", "machineState"),
                    event(2L, "device-2", "washerOperatingState", "completionTime"),
                    event(3L, "device-3", "switch", "switch"));
            when(deviceEventRepository.findByStatusAndEventTimeGreaterThanEqualOrderByEventTimeAsc(
                    eq(SmartThingsDeviceEventStatus.RECEIVED),
                    any(),
                    any(Limit.class))).thenReturn(events);
            when(deviceEventRepository.updateStatusById(anyLong(), any(), any())).thenReturn(1);

            // When
            var deviceIds = support.claimTriggeredDeviceIds();

            // Then
            assertThat(deviceIds).containsExactlyInAnyOrder("device-1", "device-3");
            verify(deviceEventRepository).updateStatusByIdIn(List.of(2L),
                    SmartThingsDeviceEventStatus.RECEIVED,
                    SmartThingsDeviceEventStatus.PROCESSED);
            verify(deviceEventRepository).updateStatusById(1L,
                    SmartThingsDeviceEventStatus.RECEIVED,
                    SmartThingsDeviceEventStatus.PROCESSED);
            verify(deviceEventRepository).updateStatusById(3L,
                    SmartThingsDeviceEventStatus.RECEIVED,
                    SmartThingsDeviceEventStatus.PROCESSED);
        }

        @Test
        @DisplayName("다른 인스턴스가 일부 event를 먼저 가져갔으면 이 호출이 가져간 event의 기기만 반환한다")
        void it_returns_only_devices_of_claimed_events() {
            // Given
            when(deviceEventRepository.findByStatusAndEventTimeGreaterThanEqualOrderByEventTimeAsc(
                    eq(SmartThingsDeviceEventStatus.RECEIVED),
                    any(),
                    any(Limit.class)))
                    .thenReturn(List.of(event(1L, "device-1", "washerOperatingState", "machineState"),
                            event(2L, "device-2", "switch", "switch")));
            when(deviceEventRepository.updateStatusById(eq(1L), any(), any())).thenReturn(0);
            when(deviceEventRepository.updateStatusById(eq(2L), any(), any())).thenReturn(1);

            // When
            var deviceIds = support.claimTriggeredDeviceIds();

            // Then
            assertThat(deviceIds).containsExactly("device-2");
        }

        @Test
        @DisplayName("다른 인스턴스가 먼저 가져갔으면 빈 집합을 반환한다")
        void it_returns_empty_when_already_claimed() {
            // Given
            when(deviceEventRepository.findByStatusAndEventTimeGreaterThanEqualOrderByEventTimeAsc(
                    eq(SmartThingsDeviceEventStatus.RECEIVED),
                    any(),
                    any(Limit.class)))
                    .thenReturn(List.of(event(1L, "device-1", "washerOperatingState", "machineState")));
            when(deviceEventRepository.updateStatusById(anyLong(), any(), any())).thenReturn(0);

            // When & Then
            assertThat(support.claimTriggeredDeviceIds()).isEmpty();
        }

        @Test
        @DisplayName("처리 계기 범위보다 오래된 event는 가져가기 전에 PROCESSED로 바꾸고 범위 안 event만 조회한다")
        void it_skips_stale_events_first() {
            // Given
            when(deviceEventRepository.findByStatusAndEventTimeGreaterThanEqualOrderByEventTimeAsc(
                    eq(SmartThingsDeviceEventStatus.RECEIVED),
                    any(),
                    any(Limit.class))).thenReturn(List.of());

            // When
            support.claimTriggeredDeviceIds();

            // Then
            var thresholdCaptor = ArgumentCaptor.forClass(LocalDateTime.class);
            verify(deviceEventRepository).updateStatusByEventTimeBefore(eq(SmartThingsDeviceEventStatus.RECEIVED),
                    eq(SmartThingsDeviceEventStatus.PROCESSED),
                    thresholdCaptor.capture());
            verify(deviceEventRepository).findByStatusAndEventTimeGreaterThanEqualOrderByEventTimeAsc(
                    eq(SmartThingsDeviceEventStatus.RECEIVED),
                    eq(thresholdCaptor.getValue()),
                    any(Limit.class));
            assertThat(thresholdCaptor.getValue()).isBefore(LocalDateTime.now().minusMinutes(9));
        }

        @Test
        @DisplayName("새 event가 없으면 상태를 바꾸지 않는다")
        void it_does_nothing_without_events() {
            // Given
            when(deviceEventRepository.findByStatusAndEventTimeGreaterThanEqualOrderByEventTimeAsc(
                    eq(SmartThingsDeviceEventStatus.RECEIVED),
                    any(),
                    any(Limit.class))).thenReturn(List.of());

            // When & Then
            assertThat(support.claimTriggeredDeviceIds()).isEmpty();
            verify(deviceEventRepository, never()).updateStatusByIdIn(anyList(), any(), any());
        }
    }
}
