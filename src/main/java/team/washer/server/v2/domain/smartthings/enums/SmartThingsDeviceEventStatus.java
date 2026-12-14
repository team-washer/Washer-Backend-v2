package team.washer.server.v2.domain.smartthings.enums;

/**
 * SmartThings webhook으로 수신한 기기 event의 처리 상태
 */
public enum SmartThingsDeviceEventStatus {
    /** 수신해 저장했고 아직 lifecycle 처리 대상으로 가져가지 않은 상태 */
    RECEIVED,
    /**
     * lifecycle 처리 대상으로 가져간 상태. 가져간 뒤 처리에 실패해도 되돌리지 않으며, 보정 조회가 그 예약을 다시 확인한다
     */
    PROCESSED
}
