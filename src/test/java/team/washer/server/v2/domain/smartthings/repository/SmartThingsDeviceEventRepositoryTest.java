package team.washer.server.v2.domain.smartthings.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jpa.test.autoconfigure.TestEntityManager;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import team.washer.server.v2.domain.smartthings.entity.SmartThingsDeviceEvent;
import team.washer.server.v2.global.config.JpaAuditingConfig;
import team.washer.server.v2.global.config.QueryDslConfig;

@DataJpaTest
@Import({QueryDslConfig.class, JpaAuditingConfig.class})
@TestPropertySource(properties = {"spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop", "spring.docker.compose.enabled=false"})
@DisplayName("SmartThingsDeviceEventRepository 최신 switch event 조회 쿼리 테스트")
class SmartThingsDeviceEventRepositoryTest {

    private static final LocalDateTime BASE = LocalDateTime.of(2026, 12, 14, 21, 0);

    @Autowired
    private SmartThingsDeviceEventRepository deviceEventRepository;

    @Autowired
    private TestEntityManager entityManager;

    private int sequence;

    private void persist(final String deviceId,
            final String capability,
            final String attribute,
            final String value,
            final LocalDateTime eventTime) {
        entityManager.persist(
                SmartThingsDeviceEvent.builder().eventId("event-" + sequence++).deviceId(deviceId).componentId("main")
                        .capability(capability).attribute(attribute).value(value).eventTime(eventTime).build());
    }

    @Test
    @DisplayName("요청한 기기마다 가장 최근 시각의 switch event만 반환한다")
    void returnsLatestSwitchEventPerDevice() {
        // Given
        persist("device-1", "switch", "switch", "on", BASE);
        persist("device-1", "switch", "switch", "off", BASE.plusMinutes(30));
        // 더 최근이어도 switch가 아닌 event는 기준이 되지 않는다
        persist("device-1", "washerOperatingState", "machineState", "run", BASE.plusMinutes(40));
        persist("device-2", "switch", "switch", "off", BASE);
        persist("device-2", "switch", "switch", "on", BASE.plusMinutes(10));
        persist("device-3", "switch", "switch", "on", BASE.plusMinutes(50));
        entityManager.flush();
        entityManager.clear();

        // When
        final var events = deviceEventRepository.findLatestSwitchEvents(List.of("device-1", "device-2"));

        // Then
        assertThat(events).extracting(SmartThingsDeviceEvent::getDeviceId, SmartThingsDeviceEvent::getValue)
                .containsExactlyInAnyOrder(tuple("device-1", "off"), tuple("device-2", "on"));
    }

    @Test
    @DisplayName("switch event가 없는 기기는 결과에 없다")
    void omitsDevicesWithoutSwitchEvent() {
        // Given
        persist("device-1", "washerOperatingState", "machineState", "stop", BASE);
        entityManager.flush();

        // When
        final var events = deviceEventRepository.findLatestSwitchEvents(List.of("device-1"));

        // Then
        assertThat(events).isEmpty();
    }
}
