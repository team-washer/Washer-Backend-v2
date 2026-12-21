package team.washer.server.v2.global.thirdparty.smartthings;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * SmartThings API 호출을 일으킨 흐름. 호출 수를 출처별로 집계할 때 쓴다.
 */
@Getter
@RequiredArgsConstructor
public enum SmartThingsCallSource {

    /** 기기 현황 화면 표시용 상태 조회 */
    DISPLAY("display"),

    /** 예약 lifecycle 처리와 RESERVED 예약 타임아웃 정리 */
    LIFECYCLE("lifecycle"),

    /** 예약 없이 켜진 기기의 유휴 전원 차단 */
    IDLE_SHUTDOWN("idle_shutdown"),

    /** 위 흐름 밖에서 보낸 기기 명령 */
    COMMAND("command"),

    /** 위 어디에도 속하지 않는 호출 */
    OTHER("other");

    /** 로그에 남기는 이름 */
    private final String label;
}
