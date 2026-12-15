package team.washer.server.v2.domain.reservation.scheduler;

import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.never;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import team.washer.server.v2.domain.reservation.service.ProcessReservationLifecycleService;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsOperationTimePolicy;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsQuotaGuard;

@ExtendWith(MockitoExtension.class)
@DisplayName("ReservationLifecycleScheduler 클래스의")
class ReservationLifecycleSchedulerTest {

    @InjectMocks
    private ReservationLifecycleScheduler reservationLifecycleScheduler;

    @Mock
    private ProcessReservationLifecycleService processReservationLifecycleService;

    @Mock
    private SmartThingsOperationTimePolicy operationTimePolicy;

    @Mock
    private SmartThingsQuotaGuard quotaGuard;

    @Nested
    @DisplayName("processLifecycle 메서드는")
    class Describe_processLifecycle {

        @Test
        @DisplayName("SmartThings 호출이 중단되지 않았으면 라이프사이클을 처리한다")
        void it_processes_lifecycle() {
            // Given
            given(operationTimePolicy.isOperationAllowed()).willReturn(true);

            // When
            reservationLifecycleScheduler.processLifecycle();

            // Then
            then(processReservationLifecycleService).should().execute();
        }

        @Test
        @DisplayName("호출 한도 초과로 중단된 동안에는 라이프사이클 처리를 건너뛴다")
        void it_skips_while_paused() {
            // Given
            given(operationTimePolicy.isOperationAllowed()).willReturn(true);
            given(quotaGuard.isPaused()).willReturn(true);

            // When
            reservationLifecycleScheduler.processLifecycle();

            // Then
            then(processReservationLifecycleService).should(never()).execute();
        }
    }
}
