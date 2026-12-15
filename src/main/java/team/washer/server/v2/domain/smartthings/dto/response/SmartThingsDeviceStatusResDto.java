package team.washer.server.v2.domain.smartthings.dto.response;

import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import io.swagger.v3.oas.annotations.media.Schema;
import team.washer.server.v2.domain.smartthings.enums.MachineOperatingState;

@Schema(description = "SmartThings 기기 상태 응답")
@JsonIgnoreProperties(ignoreUnknown = true)
public record SmartThingsDeviceStatusResDto(
        @Schema(description = "컴포넌트 목록") @JsonProperty("components") Map<String, ComponentStatus> components) {

    private static final String WASHER_FINISHED_JOB_STATE = "finish";
    private static final String DRYER_FINISHED_JOB_STATE = "finished";
    private static final String IDLE_JOB_STATE = "none";
    private static final String SWITCH_OFF = "off";
    /** AI 코스에서 진행 단계 앞에 붙는 접두어. 실기기는 aIRinse·aISpin·aIDrying처럼 보고한다 */
    private static final String AI_COURSE_PREFIX = "ai";
    private static final List<String> WASHER_ACTIVE_JOB_STATES = List.of("weightsensing", "wash", "rinse", "spin");
    private static final List<String> DRYER_ACTIVE_JOB_STATES = List.of("weightsensing", "drying", "cooling");

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ComponentStatus(@JsonProperty("washerOperatingState") WasherOperatingState washerOperatingState,
            @JsonProperty("dryerOperatingState") DryerOperatingState dryerOperatingState,
            @JsonProperty("switch") SwitchCapability switchCapability,
            @JsonProperty("remoteControlStatus") RemoteControlStatus remoteControlStatus) {
    }

    /**
     * washerOperatingState capability 내부 속성. machineState: "run" | "pause" | "stop"
     * washerJobState: "weightSensing" | "wash" | "rinse" | "spin" | "aIRinse" |
     * "aISpin" | "finish" | "none" | ... completionTime: ISO 8601 문자열
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record WasherOperatingState(@JsonProperty("machineState") AttributeState machineState,
            @JsonProperty("washerJobState") AttributeState washerJobState,
            @JsonProperty("completionTime") AttributeState completionTime) {
    }

    /**
     * dryerOperatingState capability 내부 속성. machineState: "run" | "pause" | "stop"
     * dryerJobState: "weightSensing" | "drying" | "aIDrying" | "cooling" |
     * "finished" | "none" | ... completionTime: ISO 8601 문자열
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DryerOperatingState(@JsonProperty("machineState") AttributeState machineState,
            @JsonProperty("dryerJobState") AttributeState dryerJobState,
            @JsonProperty("completionTime") AttributeState completionTime) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SwitchCapability(@JsonProperty("switch") AttributeState switchState) {
    }

    /**
     * remoteControlStatus capability 내부 속성. remoteControlEnabled: "true" | "false"
     * 원격 제어가 비활성화된 기기에는 setMachineState 등 제어 명령이 적용되지 않는다.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RemoteControlStatus(@JsonProperty("remoteControlEnabled") AttributeState remoteControlEnabled) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AttributeState(@JsonProperty("value") String value, @JsonProperty("timestamp") String timestamp,
            @JsonProperty("unit") String unit) {
    }

    /** 세탁기 machineState 값 반환: "run" | "pause" | "stop" */
    public String getWasherOperatingState() {
        var main = getMainComponent();
        if (main == null || main.washerOperatingState() == null) {
            return null;
        }
        var ms = main.washerOperatingState().machineState();
        return ms != null ? ms.value() : null;
    }

    /** 세탁기 machineState 갱신 시각 반환 */
    public String getWasherOperatingStateTimestamp() {
        var main = getMainComponent();
        if (main == null || main.washerOperatingState() == null) {
            return null;
        }
        var ms = main.washerOperatingState().machineState();
        return ms != null ? ms.timestamp() : null;
    }

    /** 건조기 machineState 값 반환: "run" | "pause" | "stop" */
    public String getDryerOperatingState() {
        var main = getMainComponent();
        if (main == null || main.dryerOperatingState() == null) {
            return null;
        }
        var ms = main.dryerOperatingState().machineState();
        return ms != null ? ms.value() : null;
    }

    /** 건조기 machineState 갱신 시각 반환 */
    public String getDryerOperatingStateTimestamp() {
        var main = getMainComponent();
        if (main == null || main.dryerOperatingState() == null) {
            return null;
        }
        var ms = main.dryerOperatingState().machineState();
        return ms != null ? ms.timestamp() : null;
    }

    /**
     * washerJobState 값 반환: "wash" | "rinse" | "spin" | "aISpin" | "finish" | ...
     */
    public String getWasherJobState() {
        var main = getMainComponent();
        if (main == null || main.washerOperatingState() == null) {
            return null;
        }
        var js = main.washerOperatingState().washerJobState();
        return js != null ? js.value() : null;
    }

    /** washerJobState 갱신 시각 반환 */
    public String getWasherJobStateTimestamp() {
        var main = getMainComponent();
        if (main == null || main.washerOperatingState() == null) {
            return null;
        }
        var js = main.washerOperatingState().washerJobState();
        return js != null ? js.timestamp() : null;
    }

    /** dryerJobState 값 반환: "drying" | "aIDrying" | "cooling" | "finished" | ... */
    public String getDryerJobState() {
        var main = getMainComponent();
        if (main == null || main.dryerOperatingState() == null) {
            return null;
        }
        var js = main.dryerOperatingState().dryerJobState();
        return js != null ? js.value() : null;
    }

    /** dryerJobState 갱신 시각 반환 */
    public String getDryerJobStateTimestamp() {
        var main = getMainComponent();
        if (main == null || main.dryerOperatingState() == null) {
            return null;
        }
        var js = main.dryerOperatingState().dryerJobState();
        return js != null ? js.timestamp() : null;
    }

    /** 세탁기 완료 예정 시간 반환 */
    public String getWasherCompletionTime() {
        var main = getMainComponent();
        if (main == null || main.washerOperatingState() == null
                || main.washerOperatingState().completionTime() == null) {
            return null;
        }
        return main.washerOperatingState().completionTime().value();
    }

    /** 건조기 완료 예정 시간 반환 */
    public String getDryerCompletionTime() {
        var main = getMainComponent();
        if (main == null || main.dryerOperatingState() == null || main.dryerOperatingState().completionTime() == null) {
            return null;
        }
        return main.dryerOperatingState().completionTime().value();
    }

    /** 완료 예정 시간 반환 (세탁기 우선, 없으면 건조기) */
    public String getCompletionTime() {
        var main = getMainComponent();
        if (main == null) {
            return null;
        }
        if (main.washerOperatingState() != null && main.washerOperatingState().completionTime() != null) {
            return main.washerOperatingState().completionTime().value();
        }
        if (main.dryerOperatingState() != null && main.dryerOperatingState().completionTime() != null) {
            return main.dryerOperatingState().completionTime().value();
        }
        return null;
    }

    /** 기기 타입에 해당하는 완료 예정 시간 반환 */
    public String getCompletionTime(boolean isWasher) {
        return isWasher ? getWasherCompletionTime() : getDryerCompletionTime();
    }

    /**
     * 기기 타입에 해당하는 machineState를 {@link MachineOperatingState}로 반환한다. 세탁기·건조기
     * capability를 동시에 노출하는 기기에서 반대쪽 값을 읽지 않도록, 분기는 이 메서드로 일원화한다.
     */
    public MachineOperatingState getOperatingState(boolean isWasher) {
        return MachineOperatingState.from(isWasher ? getWasherOperatingState() : getDryerOperatingState());
    }

    /** 기기 타입에 해당하는 machineState 갱신 시각 반환 */
    public String getOperatingStateTimestamp(boolean isWasher) {
        return isWasher ? getWasherOperatingStateTimestamp() : getDryerOperatingStateTimestamp();
    }

    /** 기기 타입에 해당하는 jobState 반환 */
    public String getJobState(boolean isWasher) {
        return isWasher ? getWasherJobState() : getDryerJobState();
    }

    /** 기기 타입에 해당하는 jobState 갱신 시각 반환 */
    public String getJobStateTimestamp(boolean isWasher) {
        return isWasher ? getWasherJobStateTimestamp() : getDryerJobStateTimestamp();
    }

    /** jobState가 사이클 종료 직후 리셋된 값(none·공백·null)인지 여부 반환 */
    public boolean isJobStateReset(boolean isWasher) {
        var jobState = getJobState(isWasher);
        return jobState == null || jobState.isBlank() || IDLE_JOB_STATE.equalsIgnoreCase(jobState);
    }

    /**
     * jobState가 정상 완료를 뜻하는 값인지 여부 반환. 세탁기는 finish, 건조기는 finished로 보고한다.
     */
    public boolean isJobStateFinished(boolean isWasher) {
        return (isWasher ? WASHER_FINISHED_JOB_STATE : DRYER_FINISHED_JOB_STATE)
                .equalsIgnoreCase(getJobState(isWasher));
    }

    /**
     * jobState가 사이클 진행 중을 뜻하는 값인지 여부 반환. 세탁기는 weightSensing/wash/rinse/spin, 건조기는
     * weightSensing/drying/cooling을 진행 신호로 본다. weightSensing(무게 감지)은 사이클 시작 직후 단계다.
     *
     * <p>
     * AI 코스는 같은 단계를 aIRinse·aISpin·aIDrying처럼 접두어를 붙여 보고하므로, 대소문자를 구분하지 않고
     * {@code ai} 접두어를 뗀 값도 함께 비교한다. 접두어를 뗀 값이 진행 단계가 아니면(예: airWash) 기존처럼 진행 중으로 보지
     * 않는다. 완료(finish/finished)와 대기(none) 값은 접두어 없이 보고되므로 이 정규화의 영향을 받지 않는다.
     * </p>
     */
    public boolean isJobStateActive(boolean isWasher) {
        var jobState = getJobState(isWasher);
        if (jobState == null || jobState.isBlank()) {
            return false;
        }
        var activeJobStates = isWasher ? WASHER_ACTIVE_JOB_STATES : DRYER_ACTIVE_JOB_STATES;
        var normalized = jobState.toLowerCase(Locale.ROOT);
        return activeJobStates.contains(normalized) || activeJobStates.contains(stripAiCoursePrefix(normalized));
    }

    /** 소문자로 바꾼 jobState에서 AI 코스 접두어를 뗀 값을 반환한다. 접두어가 없으면 그대로 반환한다. */
    private static String stripAiCoursePrefix(String normalizedJobState) {
        return normalizedJobState.startsWith(AI_COURSE_PREFIX)
                ? normalizedJobState.substring(AI_COURSE_PREFIX.length())
                : normalizedJobState;
    }

    /** 기기 전원이 꺼진 상태(switch=off)인지 여부 반환 */
    public boolean isSwitchOff() {
        return SWITCH_OFF.equalsIgnoreCase(getSwitchStatus());
    }

    /** 스위치 상태 값 반환: "on" | "off" */
    public String getSwitchStatus() {
        var main = getMainComponent();
        if (main == null || main.switchCapability() == null) {
            return null;
        }
        var sw = main.switchCapability().switchState();
        return sw != null ? sw.value() : null;
    }

    /** 원격 제어(Smart Control) 활성화 여부 반환. 명령 전송 가능 여부 판단에 사용한다. */
    public boolean isRemoteControlEnabled() {
        var main = getMainComponent();
        if (main == null || main.remoteControlStatus() == null
                || main.remoteControlStatus().remoteControlEnabled() == null) {
            return false;
        }
        return "true".equalsIgnoreCase(main.remoteControlStatus().remoteControlEnabled().value());
    }

    private ComponentStatus getMainComponent() {
        if (components == null) {
            return null;
        }
        return components.get("main");
    }
}
