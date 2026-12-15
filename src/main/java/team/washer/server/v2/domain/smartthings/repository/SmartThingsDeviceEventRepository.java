package team.washer.server.v2.domain.smartthings.repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import team.washer.server.v2.domain.smartthings.entity.SmartThingsDeviceEvent;
import team.washer.server.v2.domain.smartthings.enums.SmartThingsDeviceEventStatus;

public interface SmartThingsDeviceEventRepository extends JpaRepository<SmartThingsDeviceEvent, Long> {

    boolean existsByEventId(String eventId);

    /**
     * 기기별로 가장 최근 시각의 {@code switch} event를 조회한다. 같은 시각의 event가 여러 개면 모두 반환한다.
     */
    @Query("""
            select e from SmartThingsDeviceEvent e
            where e.deviceId in :deviceIds and e.capability = 'switch' and e.attribute = 'switch'
              and e.eventTime = (select max(latest.eventTime) from SmartThingsDeviceEvent latest
                                 where latest.deviceId = e.deviceId
                                   and latest.capability = 'switch' and latest.attribute = 'switch')
            """)
    List<SmartThingsDeviceEvent> findLatestSwitchEvents(@Param("deviceIds") Collection<String> deviceIds);

    /**
     * 지정한 기기의 event 중 서버가 {@code since}보다 늦게 저장한 것을 조회한다. 표시용 상태 캐시가 자기 조회 이후에 받은
     * event가 있는지 확인하는 데 쓴다. {@code since}를 최근 시각으로 주면 {@code created_at} 인덱스로 짧은
     * 범위만 읽는다.
     */
    List<SmartThingsDeviceEvent> findByCreatedAtGreaterThanAndDeviceIdIn(LocalDateTime since,
            Collection<String> deviceIds);

    @Modifying
    @Query("delete from SmartThingsDeviceEvent e where e.createdAt < :threshold")
    int deleteCreatedBefore(@Param("threshold") LocalDateTime threshold);

    /**
     * 처리 상태가 같고 {@code since} 이후에 발생한 event를 발생 시각 순서대로 최대 {@code limit}건 조회한다.
     * {@code (status, event_time)} 인덱스로 조건과 정렬을 함께 처리한다.
     */
    List<SmartThingsDeviceEvent> findByStatusAndEventTimeGreaterThanEqualOrderByEventTimeAsc(
            SmartThingsDeviceEventStatus status,
            LocalDateTime since,
            Limit limit);

    /**
     * {@code threshold}보다 먼저 발생한 {@code from} 상태 event를 {@code to} 상태로 바꾸고 바뀐 건수를
     * 반환한다.
     */
    @Modifying
    @Query("update SmartThingsDeviceEvent e set e.status = :to where e.status = :from and e.eventTime < :threshold")
    int updateStatusByEventTimeBefore(@Param("from") SmartThingsDeviceEventStatus from,
            @Param("to") SmartThingsDeviceEventStatus to,
            @Param("threshold") LocalDateTime threshold);

    /**
     * 지정한 event 중 아직 {@code from} 상태인 것만 {@code to} 상태로 바꾸고 바뀐 건수를 반환한다. 다른 인스턴스가
     * 먼저 바꾼 event는 건드리지 않는다.
     */
    @Modifying
    @Query("update SmartThingsDeviceEvent e set e.status = :to where e.id in :ids and e.status = :from")
    int updateStatusByIdIn(@Param("ids") Collection<Long> ids,
            @Param("from") SmartThingsDeviceEventStatus from,
            @Param("to") SmartThingsDeviceEventStatus to);

    /**
     * event 하나가 아직 {@code from} 상태일 때만 {@code to} 상태로 바꾸고 바뀐 건수(0 또는 1)를 반환한다. 다른
     * 인스턴스가 먼저 바꿨으면 0을 반환하므로 이 호출이 event를 실제로 가져갔는지 알 수 있다.
     */
    @Modifying
    @Query("update SmartThingsDeviceEvent e set e.status = :to where e.id = :id and e.status = :from")
    int updateStatusById(@Param("id") Long id,
            @Param("from") SmartThingsDeviceEventStatus from,
            @Param("to") SmartThingsDeviceEventStatus to);

    /**
     * 한 기기에서 {@code since} 이후에 발생한 event를 발생 시각 순서대로 조회한다.
     */
    List<SmartThingsDeviceEvent> findByDeviceIdAndEventTimeGreaterThanEqualOrderByEventTimeAscIdAsc(String deviceId,
            LocalDateTime since);
}
