package team.washer.server.v2.domain.smartthings.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.Limit;
import org.springframework.test.context.TestPropertySource;

import jakarta.persistence.EntityManager;
import team.washer.server.v2.domain.smartthings.entity.SmartThingsDeviceEvent;
import team.washer.server.v2.domain.smartthings.enums.SmartThingsDeviceEventStatus;
import team.washer.server.v2.global.config.JpaAuditingConfig;
import team.washer.server.v2.global.config.QueryDslConfig;

/**
 * 예약 lifecycle 처리에 쓰는 webhook inbox 조회·상태 변경 쿼리를 실제 JPA로 검증합니다.
 */
@DataJpaTest
@Import({QueryDslConfig.class, JpaAuditingConfig.class})
@TestPropertySource(properties = {"spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop", "spring.docker.compose.enabled=false"})
@DisplayName("SmartThingsDeviceEventRepository lifecycle 쿼리 통합 테스트")
class SmartThingsDeviceEventLifecycleQueryTest {

    private static final LocalDateTime BASE = LocalDateTime.of(2026, 12, 14, 10, 0);

    @Autowired
    private SmartThingsDeviceEventRepository repository;

    @Autowired
    private EntityManager entityManager;

    private SmartThingsDeviceEvent first;
    private SmartThingsDeviceEvent second;

    @BeforeEach
    void setUp() {
        first = repository.save(event("event-1", "device-1", "machineState", BASE.plusMinutes(2)));
        second = repository.save(event("event-2", "device-1", "washerJobState", BASE.plusMinutes(1)));
        repository.save(event("event-3", "device-2", "machineState", BASE.plusMinutes(3)));
        entityManager.flush();
        entityManager.clear();
    }

    private static SmartThingsDeviceEvent event(String eventId,
            String deviceId,
            String attribute,
            LocalDateTime eventTime) {
        return SmartThingsDeviceEvent.builder().eventId(eventId).deviceId(deviceId).componentId("main")
                .capability("washerOperatingState").attribute(attribute).value("run").eventTime(eventTime).build();
    }

    @Nested
    @DisplayName("updateStatusByIdIn 메서드는")
    class Describe_updateStatusByIdIn {

        @Test
        @DisplayName("아직 RECEIVED인 event만 바꾸고 이미 바뀐 event는 다시 세지 않는다")
        void it_updates_only_received_events() {
            // Given
            repository.updateStatusByIdIn(List.of(first.getId()),
                    SmartThingsDeviceEventStatus.RECEIVED,
                    SmartThingsDeviceEventStatus.PROCESSED);

            // When
            var updated = repository.updateStatusByIdIn(List.of(first.getId(), second.getId()),
                    SmartThingsDeviceEventStatus.RECEIVED,
                    SmartThingsDeviceEventStatus.PROCESSED);
            entityManager.clear();

            // Then
            assertThat(updated).isEqualTo(1);
            assertThat(repository.findByStatusAndEventTimeGreaterThanEqualOrderByEventTimeAsc(
                    SmartThingsDeviceEventStatus.RECEIVED,
                    BASE,
                    Limit.of(10))).extracting(SmartThingsDeviceEvent::getEventId).containsExactly("event-3");
        }
    }

    @Nested
    @DisplayName("findByStatusAndEventTimeGreaterThanEqualOrderByEventTimeAsc 메서드는")
    class Describe_findByStatusSince {

        @Test
        @DisplayName("기준 시각 이후 event를 발생 시각 순서대로 limit 건수까지만 반환한다")
        void it_returns_limited_events_in_event_time_order() {
            // When
            var events = repository.findByStatusAndEventTimeGreaterThanEqualOrderByEventTimeAsc(
                    SmartThingsDeviceEventStatus.RECEIVED,
                    BASE.plusMinutes(1),
                    Limit.of(2));

            // Then
            assertThat(events).extracting(SmartThingsDeviceEvent::getEventId).containsExactly("event-2", "event-1");
        }
    }

    @Nested
    @DisplayName("updateStatusById 메서드는")
    class Describe_updateStatusById {

        @Test
        @DisplayName("아직 RECEIVED인 event면 1을, 다른 쪽이 먼저 바꿨으면 0을 반환한다")
        void it_reports_whether_this_call_claimed() {
            // When
            var firstClaim = repository.updateStatusById(first.getId(),
                    SmartThingsDeviceEventStatus.RECEIVED,
                    SmartThingsDeviceEventStatus.PROCESSED);
            var secondClaim = repository.updateStatusById(first.getId(),
                    SmartThingsDeviceEventStatus.RECEIVED,
                    SmartThingsDeviceEventStatus.PROCESSED);

            // Then
            assertThat(firstClaim).isEqualTo(1);
            assertThat(secondClaim).isZero();
        }
    }

    @Nested
    @DisplayName("updateStatusByEventTimeBefore 메서드는")
    class Describe_updateStatusByEventTimeBefore {

        @Test
        @DisplayName("기준 시각보다 먼저 발생한 RECEIVED event만 바꾼다")
        void it_updates_only_older_received_events() {
            // When
            var updated = repository.updateStatusByEventTimeBefore(SmartThingsDeviceEventStatus.RECEIVED,
                    SmartThingsDeviceEventStatus.PROCESSED,
                    BASE.plusMinutes(2));
            entityManager.clear();

            // Then
            assertThat(updated).isEqualTo(1);
            assertThat(repository.findByStatusAndEventTimeGreaterThanEqualOrderByEventTimeAsc(
                    SmartThingsDeviceEventStatus.RECEIVED,
                    BASE,
                    Limit.of(10))).extracting(SmartThingsDeviceEvent::getEventId).containsExactly("event-1", "event-3");
        }
    }

    @Nested
    @DisplayName("findByDeviceIdAndEventTimeGreaterThanEqualOrderByEventTimeAscIdAsc 메서드는")
    class Describe_findByDeviceIdSince {

        @Test
        @DisplayName("해당 기기의 기준 시각 이후 event를 발생 시각 순서대로 반환한다")
        void it_returns_device_events_since() {
            // When
            var events = repository.findByDeviceIdAndEventTimeGreaterThanEqualOrderByEventTimeAscIdAsc("device-1",
                    BASE.plusMinutes(1));

            // Then
            assertThat(events).extracting(SmartThingsDeviceEvent::getEventId).containsExactly("event-2", "event-1");
        }
    }
}
