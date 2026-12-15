package team.washer.server.v2.domain.smartthings.dto.response;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.AttributeState;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.ComponentStatus;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.DryerOperatingState;
import team.washer.server.v2.domain.smartthings.dto.response.SmartThingsDeviceStatusResDto.WasherOperatingState;

@DisplayName("SmartThingsDeviceStatusResDto 클래스의")
class SmartThingsDeviceStatusResDtoTest {

    private static SmartThingsDeviceStatusResDto washerStatus(String jobState) {
        var washer = new WasherOperatingState(null, new AttributeState(jobState, null, null), null);
        return new SmartThingsDeviceStatusResDto(Map.of("main", new ComponentStatus(washer, null, null, null)));
    }

    private static SmartThingsDeviceStatusResDto dryerStatus(String jobState) {
        var dryer = new DryerOperatingState(null, new AttributeState(jobState, null, null), null);
        return new SmartThingsDeviceStatusResDto(Map.of("main", new ComponentStatus(null, dryer, null, null)));
    }

    @Nested
    @DisplayName("isJobStateActive 메서드는")
    class Describe_isJobStateActive {

        @Nested
        @DisplayName("세탁기 jobState가 진행 단계이면")
        class Context_washerActive {

            @ParameterizedTest(name = "{0}")
            @ValueSource(strings = {"weightSensing", "wash", "rinse", "spin", "aIWash", "aIRinse", "aISpin", "AIRINSE",
                    "airinse"})
            @DisplayName("AI 코스 접두어와 대소문자에 관계없이 진행 중으로 판정한다")
            void it_returns_true(String jobState) {
                // Given
                var status = washerStatus(jobState);

                // When
                var result = status.isJobStateActive(true);

                // Then
                assertThat(result).isTrue();
            }
        }

        @Nested
        @DisplayName("건조기 jobState가 진행 단계이면")
        class Context_dryerActive {

            @ParameterizedTest(name = "{0}")
            @ValueSource(strings = {"weightSensing", "drying", "cooling", "aIDrying", "AIDRYING"})
            @DisplayName("AI 코스 접두어와 대소문자에 관계없이 진행 중으로 판정한다")
            void it_returns_true(String jobState) {
                // Given
                var status = dryerStatus(jobState);

                // When
                var result = status.isJobStateActive(false);

                // Then
                assertThat(result).isTrue();
            }
        }

        @Nested
        @DisplayName("세탁기 jobState가 완료·대기·알 수 없는 값이면")
        class Context_washerInactive {

            @ParameterizedTest(name = "{0}")
            @ValueSource(strings = {"finish", "none", "", "ai", "airWash", "aIFinish", "drying"})
            @DisplayName("진행 중으로 판정하지 않는다")
            void it_returns_false(String jobState) {
                // Given
                var status = washerStatus(jobState);

                // When
                var result = status.isJobStateActive(true);

                // Then
                assertThat(result).isFalse();
            }
        }

        @Nested
        @DisplayName("건조기 jobState가 완료·대기·세탁기 전용 값이면")
        class Context_dryerInactive {

            @ParameterizedTest(name = "{0}")
            @ValueSource(strings = {"finished", "none", "", "aISpin", "wash"})
            @DisplayName("진행 중으로 판정하지 않는다")
            void it_returns_false(String jobState) {
                // Given
                var status = dryerStatus(jobState);

                // When
                var result = status.isJobStateActive(false);

                // Then
                assertThat(result).isFalse();
            }
        }
    }

    @Nested
    @DisplayName("완료·리셋 판정 메서드는")
    class Describe_finishedAndReset {

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"aIRinse", "aISpin", "weightSensing"})
        @DisplayName("AI 코스·무게 감지 jobState를 완료나 리셋으로 판정하지 않는다")
        void it_keeps_active_states_out_of_finished_and_reset(String jobState) {
            // Given
            var status = washerStatus(jobState);

            // When & Then
            assertThat(status.isJobStateFinished(true)).isFalse();
            assertThat(status.isJobStateReset(true)).isFalse();
        }

        @ParameterizedTest(name = "isWasher={0}")
        @ValueSource(booleans = {true, false})
        @DisplayName("finish/finished는 기존처럼 완료로, none은 리셋으로 판정한다")
        void it_keeps_finish_and_none_behavior(boolean isWasher) {
            // Given
            var finished = isWasher ? washerStatus("finish") : dryerStatus("finished");
            var reset = isWasher ? washerStatus("none") : dryerStatus("none");

            // When & Then
            assertThat(finished.isJobStateFinished(isWasher)).isTrue();
            assertThat(finished.isJobStateActive(isWasher)).isFalse();
            assertThat(reset.isJobStateReset(isWasher)).isTrue();
            assertThat(reset.isJobStateActive(isWasher)).isFalse();
        }
    }
}
