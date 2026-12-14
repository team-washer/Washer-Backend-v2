package team.washer.server.v2.domain.smartthings.repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import team.washer.server.v2.domain.smartthings.entity.SmartThingsDeviceEvent;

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

    @Modifying
    @Query("delete from SmartThingsDeviceEvent e where e.createdAt < :threshold")
    int deleteCreatedBefore(@Param("threshold") LocalDateTime threshold);
}
