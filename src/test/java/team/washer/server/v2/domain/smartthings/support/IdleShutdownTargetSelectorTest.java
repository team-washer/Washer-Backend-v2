package team.washer.server.v2.domain.smartthings.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import team.washer.server.v2.domain.machine.entity.Machine;
import team.washer.server.v2.domain.machine.enums.MachineAvailability;
import team.washer.server.v2.domain.machine.enums.MachineStatus;
import team.washer.server.v2.domain.machine.enums.MachineType;
import team.washer.server.v2.domain.machine.enums.Position;
import team.washer.server.v2.domain.smartthings.entity.SmartThingsDeviceEvent;
import team.washer.server.v2.domain.smartthings.repository.SmartThingsDeviceEventRepository;
import team.washer.server.v2.global.thirdparty.smartthings.config.SmartThingsWebhookEnvironment;

@DisplayName("IdleShutdownTargetSelector 클래스의")
class IdleShutdownTargetSelectorTest {

    /** 선택기는 호출 시점의 서버 기본 시간대로 현재 시각을 구하므로 테스트도 같은 기준으로 시각을 만든다. */
    private static final ZoneId ZONE = ZoneId.systemDefault();
    private static final Instant START = Instant.parse("2026-12-14T12:00:00Z");

    private SmartThingsDeviceEventRepository deviceEventRepository;
    private MutableClock clock;

    private final Machine onMachine = machine(1L, "device-on");
    private final Machine offMachine = machine(2L, "device-off");
    private final Machine unknownMachine = machine(3L, "device-unknown");
    private final List<Machine> candidates = List.of(onMachine, offMachine, unknownMachine);

    @BeforeEach
    void setUp() {
        deviceEventRepository = mock(SmartThingsDeviceEventRepository.class);
        clock = new MutableClock(START);
    }

    private IdleShutdownTargetSelector selector(final boolean webhookEnabled) {
        final var environment = new SmartThingsWebhookEnvironment(webhookEnabled, "app-id", null, 0, 0, 0, 0);
        return new IdleShutdownTargetSelector(deviceEventRepository, environment, clock);
    }

    private static Machine machine(final Long id, final String deviceId) {
        final var machine = Machine.builder().name("W-" + id).type(MachineType.WASHER).deviceId(deviceId).floor(2)
                .position(Position.LEFT).number(id.intValue()).status(MachineStatus.NORMAL)
                .availability(MachineAvailability.AVAILABLE).build();
        ReflectionTestUtils.setField(machine, "id", id);
        return machine;
    }

    private SmartThingsDeviceEvent switchEvent(final String deviceId, final String value, final LocalDateTime time) {
        return SmartThingsDeviceEvent.builder().eventId(deviceId + "-" + value + "-" + time).deviceId(deviceId)
                .componentId("main").capability("switch").attribute("switch").value(value).eventTime(time).build();
    }

    private LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    /** 기기의 직접 조회 값을 현재 시각으로 기록한다. */
    private void observe(final IdleShutdownTargetSelector selector, final String deviceId, final String value) {
        selector.recordObservedSwitch(deviceId, value, now());
    }

    @Nested
    @DisplayName("selectQueryTargets 메서드는")
    class Describe_selectQueryTargets {

        @Test
        @DisplayName("선택 시각으로 조회 직전의 현재 시각을 반환한다")
        void it_returns_selected_time() {
            // Given
            final var selector = selector(true);
            given(deviceEventRepository.findLatestSwitchEvents(anyCollection())).willReturn(List.of());

            // When
            final var selection = selector.selectQueryTargets(candidates);

            // Then
            assertThat(selection.selectedAt()).isEqualTo(now());
        }

        @Test
        @DisplayName("시계의 시간대와 관계없이 호출 시점의 서버 기본 시간대로 선택 시각을 정한다")
        void it_uses_current_default_zone() {
            // Given
            final var otherZoneClock = Clock.fixed(START, ZoneId.of("Pacific/Kiritimati"));
            final var environment = new SmartThingsWebhookEnvironment(true, "app-id", null, 0, 0, 0, 0);
            final var selector = new IdleShutdownTargetSelector(deviceEventRepository, environment, otherZoneClock);
            given(deviceEventRepository.findLatestSwitchEvents(anyCollection())).willReturn(List.of());

            // When
            final var selection = selector.selectQueryTargets(candidates);

            // Then
            assertThat(selection.selectedAt()).isEqualTo(LocalDateTime.ofInstant(START, ZoneId.systemDefault()));
        }

        @Nested
        @DisplayName("webhook 수신이 꺼져 있으면")
        class Context_with_webhook_disabled {

            @Test
            @DisplayName("event를 조회하지 않고 후보 전체를 반환한다")
            void it_returns_all_candidates() {
                // Given
                final var selector = selector(false);
                observe(selector, "device-off", "off");

                // When
                final var targets = selector.selectQueryTargets(candidates).targets();

                // Then
                assertThat(targets).containsExactlyElementsOf(candidates);
                then(deviceEventRepository).shouldHaveNoInteractions();
            }
        }

        @Nested
        @DisplayName("직접 조회한 기록이 없거나 오래됐으면")
        class Context_with_direct_check_due {

            @Test
            @DisplayName("마지막 event가 off여도 조회한다")
            void it_queries_without_recent_direct_check() {
                // Given
                final var selector = selector(true);
                given(deviceEventRepository.findLatestSwitchEvents(anyCollection()))
                        .willReturn(List.of(switchEvent("device-off", "off", now().minusMinutes(5))));

                // When
                final var targets = selector.selectQueryTargets(List.of(offMachine)).targets();

                // Then
                assertThat(targets).containsExactly(offMachine);
            }

            @Test
            @DisplayName("직접 조회 후 보정 주기가 지나면 off였던 기기도 다시 조회한다")
            void it_queries_after_direct_check_interval() {
                // Given
                final var selector = selector(true);
                observe(selector, "device-off", "off");
                given(deviceEventRepository.findLatestSwitchEvents(anyCollection())).willReturn(List.of());

                // When
                final var before = selector.selectQueryTargets(List.of(offMachine)).targets();
                clock.advance(IdleShutdownTargetSelector.DIRECT_CHECK_INTERVAL);
                final var after = selector.selectQueryTargets(List.of(offMachine)).targets();

                // Then
                assertThat(before).isEmpty();
                assertThat(after).containsExactly(offMachine);
            }
        }

        @Nested
        @DisplayName("보정 주기 안에 직접 조회한 기기는")
        class Context_with_recent_direct_check {

            @Test
            @DisplayName("마지막 값이 off인 기기만 제외한다")
            void it_excludes_devices_last_seen_off() {
                // Given
                final var selector = selector(true);
                observe(selector, "device-on", "on");
                observe(selector, "device-off", "off");
                given(deviceEventRepository.findLatestSwitchEvents(anyCollection())).willReturn(List.of());
                clock.advance(Duration.ofMinutes(1));

                // When
                final var targets = selector.selectQueryTargets(candidates).targets();

                // Then
                assertThat(targets).containsExactly(onMachine, unknownMachine);
            }

            @Test
            @DisplayName("직접 조회 이후 켜짐 event가 오면 다시 조회한다")
            void it_prefers_newer_event() {
                // Given
                final var selector = selector(true);
                observe(selector, "device-off", "off");
                clock.advance(Duration.ofSeconds(30));
                given(deviceEventRepository.findLatestSwitchEvents(anyCollection()))
                        .willReturn(List.of(switchEvent("device-off", "on", now())));

                // When
                final var targets = selector.selectQueryTargets(List.of(offMachine)).targets();

                // Then
                assertThat(targets).containsExactly(offMachine);
            }

            @Test
            @DisplayName("직접 조회 값이 event보다 최근이면 그 값을 따른다")
            void it_prefers_newer_observation() {
                // Given
                final var selector = selector(true);
                given(deviceEventRepository.findLatestSwitchEvents(anyCollection()))
                        .willReturn(List.of(switchEvent("device-on", "on", now().minusMinutes(5))));
                observe(selector, "device-on", "off");

                // When
                final var targets = selector.selectQueryTargets(List.of(onMachine)).targets();

                // Then
                assertThat(targets).isEmpty();
            }

            @Test
            @DisplayName("조회를 시작한 시각 이후의 켜짐 event는 늦게 기록된 off 관측값보다 우선한다")
            void it_uses_query_start_time_for_observation() {
                // Given
                final var selector = selector(true);
                final var queryStartedAt = now();
                clock.advance(Duration.ofSeconds(20));
                final var turnedOnAt = now().minusSeconds(10);
                selector.recordObservedSwitch("device-off", "off", queryStartedAt);
                given(deviceEventRepository.findLatestSwitchEvents(anyCollection()))
                        .willReturn(List.of(switchEvent("device-off", "on", turnedOnAt)));

                // When
                final var targets = selector.selectQueryTargets(List.of(offMachine)).targets();

                // Then
                assertThat(targets).containsExactly(offMachine);
            }

            @Test
            @DisplayName("초 단위 event가 같은 초의 밀리초 관측값보다 앞서 보여도 켜짐이면 조회한다")
            void it_queries_when_event_in_same_second_as_observation_is_on() {
                // Given
                final var selector = selector(true);
                final var secondStart = now();
                selector.recordObservedSwitch("device-off", "off", secondStart.plusNanos(300_000_000));
                given(deviceEventRepository.findLatestSwitchEvents(anyCollection()))
                        .willReturn(List.of(switchEvent("device-off", "on", secondStart)));

                // When
                final var targets = selector.selectQueryTargets(List.of(offMachine)).targets();

                // Then
                assertThat(targets).containsExactly(offMachine);
            }

            @Test
            @DisplayName("같은 초의 event와 관측값이 모두 off면 조회하지 않는다")
            void it_skips_when_event_and_observation_in_same_second_are_off() {
                // Given
                final var selector = selector(true);
                final var secondStart = now();
                selector.recordObservedSwitch("device-off", "off", secondStart.plusNanos(300_000_000));
                given(deviceEventRepository.findLatestSwitchEvents(anyCollection()))
                        .willReturn(List.of(switchEvent("device-off", "off", secondStart)));

                // When
                final var targets = selector.selectQueryTargets(List.of(offMachine)).targets();

                // Then
                assertThat(targets).isEmpty();
            }

            @Test
            @DisplayName("같은 시각 event의 값이 갈리면 켜져 있을 수 있다고 보고 조회한다")
            void it_queries_when_latest_events_conflict() {
                // Given
                final var selector = selector(true);
                observe(selector, "device-off", "off");
                clock.advance(Duration.ofMinutes(1));
                final var time = now();
                given(deviceEventRepository.findLatestSwitchEvents(anyCollection())).willReturn(
                        List.of(switchEvent("device-off", "off", time), switchEvent("device-off", "on", time)));

                // When
                final var targets = selector.selectQueryTargets(List.of(offMachine)).targets();

                // Then
                assertThat(targets).containsExactly(offMachine);
            }
        }

        @Test
        @DisplayName("event 조회에 실패하면 후보 전체를 반환한다")
        void it_returns_all_candidates_when_lookup_fails() {
            // Given
            final var selector = selector(true);
            observe(selector, "device-off", "off");
            given(deviceEventRepository.findLatestSwitchEvents(anyCollection()))
                    .willThrow(new IllegalStateException("db down"));

            // When
            final var targets = selector.selectQueryTargets(candidates).targets();

            // Then
            assertThat(targets).containsExactlyElementsOf(candidates);
        }

        @Test
        @DisplayName("deviceId가 없는 기기는 조회 대상에 남긴다")
        void it_keeps_machine_without_device_id() {
            // Given
            final var selector = selector(true);
            final var noDevice = machine(4L, null);
            given(deviceEventRepository.findLatestSwitchEvents(anyCollection())).willReturn(List.of());

            // When
            final var targets = selector.selectQueryTargets(List.of(noDevice)).targets();

            // Then
            assertThat(targets).containsExactly(noDevice);
        }
    }

    @Nested
    @DisplayName("findKnownOffDeviceIds 메서드는")
    class Describe_findKnownOffDeviceIds {

        @Test
        @DisplayName("webhook 수신이 꺼져 있으면 event를 조회하지 않고 빈 집합을 반환한다")
        void it_returns_empty_when_webhook_disabled() {
            // Given
            final var selector = selector(false);
            observe(selector, "device-off", "off");

            // When
            final var knownOff = selector.findKnownOffDeviceIds(List.of("device-off"));

            // Then
            assertThat(knownOff).isEmpty();
            then(deviceEventRepository).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("selectQueryTargets가 조회하지 않을 기기와 같은 기기를 반환한다")
        void it_matches_select_query_targets_rule() {
            // Given
            final var selector = selector(true);
            observe(selector, "device-on", "on");
            observe(selector, "device-off", "off");
            given(deviceEventRepository.findLatestSwitchEvents(anyCollection())).willReturn(List.of());
            clock.advance(Duration.ofMinutes(1));

            // When
            final var knownOff = selector.findKnownOffDeviceIds(List.of("device-on", "device-off", "device-unknown"));
            final var targets = selector.selectQueryTargets(candidates).targets();

            // Then
            assertThat(knownOff).containsExactly("device-off");
            assertThat(targets).doesNotContain(offMachine);
        }

        @Test
        @DisplayName("직접 조회 이후 켜짐 event가 오면 꺼진 기기로 보지 않는다")
        void it_excludes_device_with_newer_on_event() {
            // Given
            final var selector = selector(true);
            observe(selector, "device-off", "off");
            clock.advance(Duration.ofSeconds(30));
            given(deviceEventRepository.findLatestSwitchEvents(anyCollection()))
                    .willReturn(List.of(switchEvent("device-off", "on", now())));

            // When
            final var knownOff = selector.findKnownOffDeviceIds(List.of("device-off"));

            // Then
            assertThat(knownOff).isEmpty();
        }

        @Test
        @DisplayName("직접 조회 기록이 없으면 off event만으로는 꺼진 기기로 보지 않는다")
        void it_requires_recent_direct_check() {
            // Given
            final var selector = selector(true);
            given(deviceEventRepository.findLatestSwitchEvents(anyCollection()))
                    .willReturn(List.of(switchEvent("device-off", "off", now().minusMinutes(5))));

            // When
            final var knownOff = selector.findKnownOffDeviceIds(List.of("device-off"));

            // Then
            assertThat(knownOff).isEmpty();
        }

        @Test
        @DisplayName("꺼짐 event 이후 켜짐 event가 없으면 꺼짐을 확인한 지 오래됐어도 꺼진 기기로 본다")
        void it_includes_device_with_old_off_event_and_no_on_event() {
            // Given
            final var selector = selector(true);
            observe(selector, "device-off", "on");
            clock.advance(Duration.ofSeconds(30));
            given(deviceEventRepository.findLatestSwitchEvents(anyCollection()))
                    .willReturn(List.of(switchEvent("device-off", "off", now())));
            clock.advance(Duration.ofMinutes(55));

            // When
            final var knownOff = selector.findKnownOffDeviceIds(List.of("device-off"));

            // Then
            assertThat(knownOff).containsExactly("device-off");
        }

        @Test
        @DisplayName("직접 조회한 꺼짐 값도 확인한 지 오래됐어도 꺼진 기기로 본다")
        void it_includes_device_with_old_observed_off_value() {
            // Given
            final var selector = selector(true);
            observe(selector, "device-off", "off");
            given(deviceEventRepository.findLatestSwitchEvents(anyCollection())).willReturn(List.of());
            clock.advance(IdleShutdownTargetSelector.DIRECT_CHECK_INTERVAL.minusSeconds(1));

            // When
            final var knownOff = selector.findKnownOffDeviceIds(List.of("device-off"));

            // Then
            assertThat(knownOff).containsExactly("device-off");
        }

        @Test
        @DisplayName("직접 조회한 지 DIRECT_CHECK_INTERVAL이 지났으면 꺼진 기기로 보지 않는다")
        void it_excludes_device_past_direct_check_interval() {
            // Given
            final var selector = selector(true);
            observe(selector, "device-off", "off");
            clock.advance(Duration.ofMinutes(1));
            given(deviceEventRepository.findLatestSwitchEvents(anyCollection()))
                    .willReturn(List.of(switchEvent("device-off", "off", now())));
            clock.advance(IdleShutdownTargetSelector.DIRECT_CHECK_INTERVAL);

            // When
            final var knownOff = selector.findKnownOffDeviceIds(List.of("device-off"));
            final var targets = selector.selectQueryTargets(candidates).targets();

            // Then
            assertThat(knownOff).isEmpty();
            assertThat(targets).contains(offMachine);
        }

        @Test
        @DisplayName("event 조회에 실패하면 빈 집합을 반환한다")
        void it_returns_empty_when_lookup_fails() {
            // Given
            final var selector = selector(true);
            observe(selector, "device-off", "off");
            given(deviceEventRepository.findLatestSwitchEvents(anyCollection()))
                    .willThrow(new IllegalStateException("db down"));

            // When
            final var knownOff = selector.findKnownOffDeviceIds(List.of("device-off"));

            // Then
            assertThat(knownOff).isEmpty();
        }
    }

    private static final class MutableClock extends Clock {

        private Instant instant;

        private MutableClock(final Instant instant) {
            this.instant = instant;
        }

        private void advance(final Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZONE;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
