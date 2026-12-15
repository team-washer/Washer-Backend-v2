package team.washer.server.v2.domain.reservation.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import team.washer.server.v2.domain.reservation.service.impl.ProcessReservationLifecycleServiceImpl;
import team.washer.server.v2.domain.reservation.service.impl.ReservationLifecycleProcessor;
import team.washer.server.v2.domain.reservation.service.impl.ReservationLifecycleProcessor.CompletedMachine;
import team.washer.server.v2.domain.reservation.service.impl.ReservationLifecycleProcessor.LifecycleTarget;
import team.washer.server.v2.domain.reservation.service.impl.ReservationLifecycleProcessor.RunningTarget;
import team.washer.server.v2.domain.reservation.support.LifecycleReconciliationTracker;
import team.washer.server.v2.domain.reservation.support.LongRunningReservationMonitor;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto;
import team.washer.server.v2.domain.smartthings.support.DeviceEventTriggerSupport;
import team.washer.server.v2.domain.smartthings.support.DeviceObservationSupport;
import team.washer.server.v2.domain.smartthings.support.DeviceShutdownSupport;
import team.washer.server.v2.domain.smartthings.support.MachineShutdownClaimSupport;
import team.washer.server.v2.global.common.error.code.ErrorCode;
import team.washer.server.v2.global.common.error.exception.ErrorCodeException;
import team.washer.server.v2.global.thirdparty.discord.service.DiscordErrorNotificationService;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsEventDrivenPolicy;

@ExtendWith(MockitoExtension.class)
@DisplayName("ProcessReservationLifecycleService 조율")
class ProcessReservationLifecycleServiceTest {

    @InjectMocks
    private ProcessReservationLifecycleServiceImpl processReservationLifecycleService;

    @Mock
    private ReservationLifecycleProcessor reservationLifecycleProcessor;

    @Mock
    private DeviceObservationSupport deviceObservationSupport;

    @Mock
    private DeviceEventTriggerSupport deviceEventTriggerSupport;

    @Mock
    private LifecycleReconciliationTracker reconciliationTracker;

    @Mock
    private SmartThingsEventDrivenPolicy eventDrivenPolicy;

    @Mock
    private DeviceShutdownSupport deviceShutdownSupport;

    @Mock
    private MachineShutdownClaimSupport machineShutdownClaimSupport;

    @Mock
    private DiscordErrorNotificationService discordErrorNotificationService;

    @Mock
    private LongRunningReservationMonitor longRunningReservationMonitor;

    @BeforeEach
    void setUp() {
        lenient().when(machineShutdownClaimSupport.isActive(any())).thenReturn(true);
        lenient().when(machineShutdownClaimSupport.beginCommand(any())).thenReturn(true);
        lenient().when(reconciliationTracker.isDue(anyLong(), anyBoolean(), any())).thenReturn(true);
    }

    private RunningTarget buildRunningTarget(Long reservationId, String deviceId, boolean longRunning) {
        return new RunningTarget(reservationId,
                deviceId,
                "W-2F-L1",
                LocalDateTime.of(2026, 9, 22, 9, 0),
                LocalDateTime.of(2026, 9, 22, 10, 0),
                longRunning,
                false,
                false);
    }

    private SmartThingsDeviceStatusResDto buildDeviceStatus(String completionTime) {
        var completionTimeAttr = new SmartThingsDeviceStatusResDto.AttributeState(completionTime, null, null);
        var washerOpState = new SmartThingsDeviceStatusResDto.WasherOperatingState(null, null, completionTimeAttr);
        var componentStatus = new SmartThingsDeviceStatusResDto.ComponentStatus(washerOpState, null, null, null);
        return new SmartThingsDeviceStatusResDto(Map.of("main", componentStatus));
    }

    @Test
    @DisplayName("대상별로 트랜잭션 밖에서 기기 상태를 조회한 뒤 프로세서에 위임한다")
    void execute_ShouldQueryStatusOutsideTransactionThenDelegate() {
        // Given
        var reservedStatus = buildDeviceStatus("2026-01-26T15:30:00Z");
        var runningStatus = buildDeviceStatus("2026-01-26T16:00:00Z");
        when(reservationLifecycleProcessor.findReservedTargets())
                .thenReturn(List.of(new LifecycleTarget(1L, "device-1")));
        when(reservationLifecycleProcessor.findRunningTargets())
                .thenReturn(List.of(buildRunningTarget(2L, "device-2", false)));
        when(deviceObservationSupport.observe(eq("device-1"), any(), anyString())).thenReturn(reservedStatus);
        when(deviceObservationSupport.observe(eq("device-2"), any(), anyString())).thenReturn(runningStatus);

        // When
        processReservationLifecycleService.execute();

        // Then
        verify(reservationLifecycleProcessor, times(1)).processReservedToRunning(1L, reservedStatus);
        verify(reservationLifecycleProcessor, times(1)).processRunningToCompleted(2L, runningStatus);
        verify(deviceShutdownSupport, never()).shutdownAfterCompletion(any(), any(), anyBoolean(), any(), any());
    }

    @Test
    @DisplayName("예약이 완료되면 트랜잭션 밖에서 완료 판정에 쓴 상태로 기기 전원 차단을 요청한다")
    void execute_ShouldShutdownMachine_WhenReservationCompleted() {
        // Given
        var runningStatus = buildDeviceStatus("2026-01-26T16:00:00Z");
        when(reservationLifecycleProcessor.findReservedTargets()).thenReturn(List.of());
        when(reservationLifecycleProcessor.findRunningTargets())
                .thenReturn(List.of(buildRunningTarget(2L, "device-2", false)));
        when(deviceObservationSupport.observe(eq("device-2"), any(), anyString())).thenReturn(runningStatus);
        when(reservationLifecycleProcessor.processRunningToCompleted(2L, runningStatus))
                .thenReturn(Optional.of(new CompletedMachine(2L, "D-2F-L1", "device-2", false, "claim-token")));

        // When
        processReservationLifecycleService.execute();

        // Then
        verify(deviceShutdownSupport, times(1))
                .shutdownAfterCompletion(eq("D-2F-L1"), eq("device-2"), eq(false), eq(runningStatus), any());
    }

    @Test
    @DisplayName("UNKNOWN 결과여도 신규 종료 claim은 해제한다")
    void execute_ShouldReleaseClaim_WhenShutdownResultIsUnknown() {
        // Given
        var runningStatus = buildDeviceStatus("2026-01-26T16:00:00Z");
        when(reservationLifecycleProcessor.findReservedTargets()).thenReturn(List.of());
        when(reservationLifecycleProcessor.findRunningTargets())
                .thenReturn(List.of(buildRunningTarget(2L, "device-2", false)));
        when(deviceObservationSupport.observe(eq("device-2"), any(), anyString())).thenReturn(runningStatus);
        when(reservationLifecycleProcessor.processRunningToCompleted(2L, runningStatus))
                .thenReturn(Optional.of(new CompletedMachine(2L, "D-2F-L1", "device-2", false, "claim-token")));
        when(deviceShutdownSupport
                .shutdownAfterCompletion(eq("D-2F-L1"), eq("device-2"), eq(false), eq(runningStatus), any()))
                .thenReturn(DeviceShutdownSupport.ShutdownResult.SKIPPED_UNKNOWN);

        // When
        processReservationLifecycleService.execute();

        // Then
        verify(machineShutdownClaimSupport).release(new MachineShutdownClaimSupport.ShutdownClaim(2L, "claim-token"));
    }

    @Test
    @DisplayName("완료 후 전원 차단이 SmartThings 권한 오류로 실패하면 Discord로 알리고 남은 예약 처리를 중단한다")
    void execute_ShouldNotifyAndStop_WhenShutdownRejectedByPermission() {
        // Given
        var firstStatus = buildDeviceStatus("2026-01-26T16:00:00Z");
        when(reservationLifecycleProcessor.findReservedTargets()).thenReturn(List.of());
        when(reservationLifecycleProcessor.findRunningTargets()).thenReturn(
                List.of(buildRunningTarget(2L, "device-2", false), buildRunningTarget(3L, "device-3", false)));
        when(deviceObservationSupport.observe(eq("device-2"), any(), anyString())).thenReturn(firstStatus);
        when(reservationLifecycleProcessor.processRunningToCompleted(2L, firstStatus))
                .thenReturn(Optional.of(new CompletedMachine(2L, "D-2F-L1", "device-2", false, "claim-token")));
        when(deviceShutdownSupport
                .shutdownAfterCompletion(eq("D-2F-L1"), eq("device-2"), eq(false), eq(firstStatus), any()))
                .thenThrow(new ErrorCodeException(ErrorCode.SMARTTHINGS_PERMISSION_DENIED));
        ReflectionTestUtils.setField(processReservationLifecycleService,
                "discordErrorNotificationService",
                discordErrorNotificationService);

        // When
        processReservationLifecycleService.execute();

        // Then
        verify(discordErrorNotificationService, times(1)).notifyError(any(ErrorCodeException.class), any());
        verify(machineShutdownClaimSupport, times(1)).release(any());
        verify(deviceObservationSupport, never()).observe(eq("device-3"), any(), any());
        verify(reservationLifecycleProcessor, never()).processRunningToCompleted(eq(3L), any());
    }

    @Test
    @DisplayName("완료 후 전원 차단이 실패해도 다음 예약 처리를 계속한다")
    void execute_ShouldContinue_WhenShutdownAfterCompletionFails() {
        // Given
        var firstStatus = buildDeviceStatus("2026-01-26T16:00:00Z");
        var secondStatus = buildDeviceStatus("2026-01-26T16:10:00Z");
        when(reservationLifecycleProcessor.findReservedTargets()).thenReturn(List.of());
        when(reservationLifecycleProcessor.findRunningTargets()).thenReturn(
                List.of(buildRunningTarget(2L, "device-2", false), buildRunningTarget(3L, "device-3", false)));
        when(deviceObservationSupport.observe(eq("device-2"), any(), anyString())).thenReturn(firstStatus);
        when(deviceObservationSupport.observe(eq("device-3"), any(), anyString())).thenReturn(secondStatus);
        when(reservationLifecycleProcessor.processRunningToCompleted(2L, firstStatus))
                .thenReturn(Optional.of(new CompletedMachine(2L, "D-2F-L1", "device-2", false, "claim-token")));
        when(deviceShutdownSupport
                .shutdownAfterCompletion(eq("D-2F-L1"), eq("device-2"), eq(false), eq(firstStatus), any()))
                .thenThrow(new RuntimeException("api error"));

        // When
        processReservationLifecycleService.execute();

        // Then
        verify(reservationLifecycleProcessor, times(1)).processRunningToCompleted(3L, secondStatus);
        verify(machineShutdownClaimSupport, never()).release(any());
    }

    @Test
    @DisplayName("기기 상태 조회가 실패하면 해당 예약은 건너뛰고 처리를 계속한다")
    void execute_ShouldSkipReservation_WhenStatusQueryFails() {
        // Given
        when(reservationLifecycleProcessor.findReservedTargets())
                .thenReturn(List.of(new LifecycleTarget(1L, "device-1")));
        when(reservationLifecycleProcessor.findRunningTargets()).thenReturn(List.of());
        when(deviceObservationSupport.observe(eq("device-1"), any(), anyString()))
                .thenThrow(new RuntimeException("api error"));

        // When
        processReservationLifecycleService.execute();

        // Then
        verify(reservationLifecycleProcessor, never()).processReservedToRunning(anyLong(),
                any(SmartThingsDeviceStatusResDto.class));
    }

    @Test
    @DisplayName("처리 대상이 없으면 기기 상태를 조회하지 않는다")
    void execute_ShouldNotQueryStatus_WhenNoTargets() {
        // Given
        when(reservationLifecycleProcessor.findReservedTargets()).thenReturn(List.of());
        when(reservationLifecycleProcessor.findRunningTargets()).thenReturn(List.of());

        // When
        processReservationLifecycleService.execute();

        // Then
        verify(deviceObservationSupport, never()).observe(eq("device-1"), any(), any());
        verify(reservationLifecycleProcessor, never()).processReservedToRunning(anyLong(),
                any(SmartThingsDeviceStatusResDto.class));
        verify(reservationLifecycleProcessor, never()).processRunningToCompleted(anyLong(),
                any(SmartThingsDeviceStatusResDto.class));
    }

    @Test
    @DisplayName("RUNNING 예약의 기기 상태 조회가 실패하면 연속 실패를 기록하고 다음 예약 처리를 계속한다")
    void execute_ShouldRecordFailureAndContinue_WhenRunningStatusQueryFails() {
        // Given
        var secondStatus = buildDeviceStatus("2026-01-26T16:10:00Z");
        when(reservationLifecycleProcessor.findReservedTargets()).thenReturn(List.of());
        when(reservationLifecycleProcessor.findRunningTargets()).thenReturn(
                List.of(buildRunningTarget(2L, "device-2", false), buildRunningTarget(3L, "device-3", false)));
        when(deviceObservationSupport.observe(eq("device-2"), any(), anyString()))
                .thenThrow(new RuntimeException("timeout"));
        when(deviceObservationSupport.observe(eq("device-3"), any(), anyString())).thenReturn(secondStatus);

        // When
        processReservationLifecycleService.execute();

        // Then
        verify(longRunningReservationMonitor, times(1)).retainOnly(List.of(2L, 3L));
        verify(longRunningReservationMonitor, times(1)).recordQueryFailure(2L);
        verify(longRunningReservationMonitor, times(1)).recordQuerySuccess(3L);
        verify(reservationLifecycleProcessor, never()).processRunningToCompleted(eq(2L), any());
        verify(reservationLifecycleProcessor, times(1)).processRunningToCompleted(3L, secondStatus);
    }

    @Test
    @DisplayName("주기 끝에 장기 실행 예약을 조회해 보고하며 예약 상태는 바꾸지 않는다")
    void execute_ShouldReportLongRunningReservations() {
        // Given
        var longRunning = buildRunningTarget(2L, "device-2", true);
        var normal = buildRunningTarget(3L, "device-3", false);
        var status = buildDeviceStatus("2026-01-26T16:00:00Z");
        when(reservationLifecycleProcessor.findReservedTargets()).thenReturn(List.of());
        when(reservationLifecycleProcessor.findRunningTargets()).thenReturn(List.of(longRunning, normal));
        when(deviceObservationSupport.observe(any(), any(), anyString())).thenReturn(status);

        // When
        processReservationLifecycleService.execute();

        // Then
        verify(longRunningReservationMonitor, times(1)).report(eq(List.of(longRunning)), any(LocalDateTime.class));
        verify(reservationLifecycleProcessor, times(1)).findRunningTargets();
    }

    @Test
    @DisplayName("명령이 확실히 거절되면 SmartThings 오류여도 shutdown claim을 해제한다")
    void execute_ShouldReleaseClaim_WhenCommandIsDefinitelyRejected() {
        // Given
        var status = buildDeviceStatus("2026-01-26T16:00:00Z");
        when(reservationLifecycleProcessor.findReservedTargets()).thenReturn(List.of());
        when(reservationLifecycleProcessor.findRunningTargets())
                .thenReturn(List.of(buildRunningTarget(2L, "device-2", false)));
        when(deviceObservationSupport.observe(eq("device-2"), any(), anyString())).thenReturn(status);
        when(reservationLifecycleProcessor.processRunningToCompleted(2L, status))
                .thenReturn(Optional.of(new CompletedMachine(2L, "D-2F-L1", "device-2", false, "claim-token")));
        when(deviceShutdownSupport.shutdownAfterCompletion(eq("D-2F-L1"), eq("device-2"), eq(false), eq(status), any()))
                .thenThrow(new ErrorCodeException(ErrorCode.SMARTTHINGS_RATE_LIMITED));

        // When
        processReservationLifecycleService.execute();

        // Then
        verify(machineShutdownClaimSupport, times(1)).release(any());
    }

    @Nested
    @DisplayName("webhook event 기반 처리가 켜져 있으면")
    class Context_eventDriven {

        @BeforeEach
        void setUp() {
            when(eventDrivenPolicy.isEnabled()).thenReturn(true);
        }

        @Test
        @DisplayName("새 event가 온 기기의 예약은 보정 주기가 아니어도 바로 처리한다")
        void it_processes_triggered_device_immediately() {
            // Given
            var status = buildDeviceStatus("2026-01-26T16:00:00Z");
            when(deviceEventTriggerSupport.claimTriggeredDeviceIds()).thenReturn(Set.of("device-1", "device-2"));
            when(reconciliationTracker.isEventDue(anyLong(), any())).thenReturn(true);
            when(reservationLifecycleProcessor.findReservedTargets())
                    .thenReturn(List.of(new LifecycleTarget(1L, "device-1")));
            when(reservationLifecycleProcessor.findRunningTargets())
                    .thenReturn(List.of(buildRunningTarget(2L, "device-2", false)));
            when(deviceObservationSupport.observe(any(), any(), anyString())).thenReturn(status);

            // When
            processReservationLifecycleService.execute();

            // Then
            verify(reconciliationTracker).markEventTriggered(1L);
            verify(reconciliationTracker).markEventTriggered(2L);
            verify(reconciliationTracker, never()).isDue(anyLong(), anyBoolean(), any());
            verify(deviceObservationSupport).observe("device-1", null, "event");
            verify(deviceObservationSupport).observe("device-2", LocalDateTime.of(2026, 9, 22, 9, 0), "event");
            verify(reconciliationTracker).recordQueried(eq(1L), any());
            verify(reconciliationTracker).recordQueried(eq(2L), any());
            verify(reservationLifecycleProcessor).processReservedToRunning(1L, status);
            verify(reservationLifecycleProcessor).processRunningToCompleted(2L, status);
        }

        @Test
        @DisplayName("같은 주기에 RESERVED에서 RUNNING으로 바뀐 예약은 다시 조회하지 않는다")
        void it_does_not_query_started_reservation_twice() {
            // Given
            var status = buildDeviceStatus("2026-01-26T16:00:00Z");
            when(deviceEventTriggerSupport.claimTriggeredDeviceIds()).thenReturn(Set.of("device-1"));
            when(reconciliationTracker.isEventDue(eq(1L), any())).thenReturn(true);
            when(reservationLifecycleProcessor.findReservedTargets())
                    .thenReturn(List.of(new LifecycleTarget(1L, "device-1")));
            when(reservationLifecycleProcessor.findRunningTargets())
                    .thenReturn(List.of(buildRunningTarget(1L, "device-1", false)));
            when(deviceObservationSupport.observe(any(), any(), anyString())).thenReturn(status);

            // When
            processReservationLifecycleService.execute();

            // Then
            verify(deviceObservationSupport, times(1)).observe(any(), any(), any());
            verify(reservationLifecycleProcessor, never()).processRunningToCompleted(anyLong(), any());
        }

        @Test
        @DisplayName("새 event가 왔어도 최소 조회 간격이 지나지 않았으면 이번 주기에는 조회하지 않는다")
        void it_defers_event_within_min_interval() {
            // Given
            when(deviceEventTriggerSupport.claimTriggeredDeviceIds()).thenReturn(Set.of("device-2"));
            when(reconciliationTracker.isDue(anyLong(), anyBoolean(), any())).thenReturn(false);
            when(reservationLifecycleProcessor.findReservedTargets()).thenReturn(List.of());
            when(reservationLifecycleProcessor.findRunningTargets())
                    .thenReturn(List.of(buildRunningTarget(2L, "device-2", false)));

            // When
            processReservationLifecycleService.execute();

            // Then
            verify(reconciliationTracker).markEventTriggered(2L);
            verify(deviceObservationSupport, never()).observe(any(), any(), any());
        }

        @Test
        @DisplayName("event가 없고 보정 주기가 아닌 예약은 SmartThings를 조회하지 않는다")
        void it_skips_not_due_reservation() {
            // Given
            when(deviceEventTriggerSupport.claimTriggeredDeviceIds()).thenReturn(Set.of());
            when(reconciliationTracker.isDue(anyLong(), anyBoolean(), any())).thenReturn(false);
            when(reservationLifecycleProcessor.findReservedTargets())
                    .thenReturn(List.of(new LifecycleTarget(1L, "device-1")));
            when(reservationLifecycleProcessor.findRunningTargets())
                    .thenReturn(List.of(buildRunningTarget(2L, "device-2", false)));

            // When
            processReservationLifecycleService.execute();

            // Then
            verify(deviceObservationSupport, never()).observe(any(), any(), any());
            verify(reconciliationTracker, never()).recordQueried(anyLong(), any());
            verify(reconciliationTracker).retainOnly(List.of(1L, 2L));
        }

        @Test
        @DisplayName("보정 주기가 된 예약은 reconciliation 계기로 조회한다")
        void it_reconciles_due_reservation() {
            // Given
            var status = buildDeviceStatus("2026-01-26T16:00:00Z");
            when(deviceEventTriggerSupport.claimTriggeredDeviceIds()).thenReturn(Set.of());
            when(reservationLifecycleProcessor.findReservedTargets()).thenReturn(List.of());
            when(reservationLifecycleProcessor.findRunningTargets())
                    .thenReturn(List.of(buildRunningTarget(2L, "device-2", false)));
            when(deviceObservationSupport.observe(any(), any(), anyString())).thenReturn(status);

            // When
            processReservationLifecycleService.execute();

            // Then
            verify(deviceObservationSupport).observe("device-2", LocalDateTime.of(2026, 9, 22, 9, 0), "reconciliation");
        }

        @Test
        @DisplayName("중단 의심 횟수가 쌓인 예약은 그 여부를 보정 주기 판단에 넘긴다")
        void it_passes_interruption_pending() {
            // Given
            when(deviceEventTriggerSupport.claimTriggeredDeviceIds()).thenReturn(Set.of());
            when(reservationLifecycleProcessor.findReservedTargets()).thenReturn(List.of());
            when(reservationLifecycleProcessor.findRunningTargets()).thenReturn(List.of(new RunningTarget(2L,
                    "device-2",
                    "W-2F-L1",
                    LocalDateTime.of(2026, 9, 22, 9, 0),
                    LocalDateTime.of(2026, 9, 22, 10, 0),
                    false,
                    true,
                    false)));
            when(reconciliationTracker.isDue(eq(2L), eq(true), any())).thenReturn(false);

            // When
            processReservationLifecycleService.execute();

            // Then
            verify(reconciliationTracker).isDue(eq(2L), eq(true), any());
        }

        @Test
        @DisplayName("일시정지 중인 예약은 30초 간격 조회가 필요하다고 보정 주기 판단에 넘긴다")
        void it_passes_paused_as_polling_required() {
            // Given
            when(deviceEventTriggerSupport.claimTriggeredDeviceIds()).thenReturn(Set.of());
            when(reservationLifecycleProcessor.findReservedTargets()).thenReturn(List.of());
            when(reservationLifecycleProcessor.findRunningTargets()).thenReturn(List.of(new RunningTarget(2L,
                    "device-2",
                    "W-2F-L1",
                    LocalDateTime.of(2026, 9, 22, 9, 0),
                    LocalDateTime.of(2026, 9, 22, 10, 0),
                    false,
                    false,
                    true)));
            when(reconciliationTracker.isDue(eq(2L), eq(true), any())).thenReturn(false);

            // When
            processReservationLifecycleService.execute();

            // Then
            verify(reconciliationTracker).isDue(eq(2L), eq(true), any());
        }

        @Test
        @DisplayName("event로 시작한 조회가 실패하면 실패를 기록해 30초 뒤 다시 조회하게 한다")
        void it_records_failure_when_event_query_fails() {
            // Given
            when(deviceEventTriggerSupport.claimTriggeredDeviceIds()).thenReturn(Set.of("device-1", "device-2"));
            when(reconciliationTracker.isEventDue(anyLong(), any())).thenReturn(true);
            when(reservationLifecycleProcessor.findReservedTargets())
                    .thenReturn(List.of(new LifecycleTarget(1L, "device-1")));
            when(reservationLifecycleProcessor.findRunningTargets())
                    .thenReturn(List.of(buildRunningTarget(2L, "device-2", false)));
            when(deviceObservationSupport.observe(any(), any(), anyString()))
                    .thenThrow(new ErrorCodeException(ErrorCode.SMARTTHINGS_RATE_LIMITED));

            // When
            processReservationLifecycleService.execute();

            // Then
            verify(reconciliationTracker).recordFailed(1L);
            verify(reconciliationTracker).recordFailed(2L);
        }

        @Test
        @DisplayName("event를 가져오지 못해도 보정 조회는 이어간다")
        void it_continues_when_claim_fails() {
            // Given
            var status = buildDeviceStatus("2026-01-26T16:00:00Z");
            when(deviceEventTriggerSupport.claimTriggeredDeviceIds()).thenThrow(new RuntimeException("db error"));
            when(reservationLifecycleProcessor.findReservedTargets()).thenReturn(List.of());
            when(reservationLifecycleProcessor.findRunningTargets())
                    .thenReturn(List.of(buildRunningTarget(2L, "device-2", false)));
            when(deviceObservationSupport.observe(any(), any(), anyString())).thenReturn(status);

            // When
            processReservationLifecycleService.execute();

            // Then
            verify(reservationLifecycleProcessor).processRunningToCompleted(2L, status);
        }
    }

    @Test
    @DisplayName("webhook event 기반 처리가 꺼져 있으면 inbox event를 가져가지 않는다")
    void execute_ShouldNotClaimEvents_WhenEventDrivenDisabled() {
        // Given
        when(eventDrivenPolicy.isEnabled()).thenReturn(false);
        when(reservationLifecycleProcessor.findReservedTargets()).thenReturn(List.of());
        when(reservationLifecycleProcessor.findRunningTargets()).thenReturn(List.of());

        // When
        processReservationLifecycleService.execute();

        // Then
        verify(deviceEventTriggerSupport, never()).claimTriggeredDeviceIds();
    }
}
