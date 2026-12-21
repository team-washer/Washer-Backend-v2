package team.washer.server.v2.domain.smartthings.scheduler;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsApiCallCounter;
import team.washer.server.v2.global.thirdparty.smartthings.SmartThingsCallSource;

@DisplayName("SmartThingsApiCallStatsScheduler 출처별 호출 수 주기 로그")
class SmartThingsApiCallStatsSchedulerTest {

    private final Logger logger = (Logger) LoggerFactory.getLogger(SmartThingsApiCallStatsScheduler.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final SmartThingsApiCallCounter callCounter = new SmartThingsApiCallCounter();
    private final SmartThingsApiCallStatsScheduler scheduler = new SmartThingsApiCallStatsScheduler(callCounter);

    @BeforeEach
    void setUp() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(appender);
    }

    @Nested
    @DisplayName("report 실행 시")
    class ReportTest {

        @Test
        @DisplayName("모든 출처의 호출 수와 차단 수를 출처마다 한 줄씩 남긴다")
        void shouldLogEverySource() {
            // Given
            callCounter.recordSent(SmartThingsCallSource.DISPLAY);
            callCounter.recordSent(SmartThingsCallSource.DISPLAY);
            callCounter.recordBlocked(SmartThingsCallSource.IDLE_SHUTDOWN);

            // When
            scheduler.report();

            // Then
            assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage).containsExactly(
                    "smartthings api calls source=display count=2 blocked=0",
                    "smartthings api calls source=lifecycle count=0 blocked=0",
                    "smartthings api calls source=idle_shutdown count=0 blocked=1",
                    "smartthings api calls source=command count=0 blocked=0",
                    "smartthings api calls source=other count=0 blocked=0");
        }

        @Test
        @DisplayName("이미 남긴 값은 다음 주기에 다시 세지 않는다")
        void shouldNotRepeatReportedCounts() {
            // Given
            callCounter.recordSent(SmartThingsCallSource.LIFECYCLE);
            scheduler.report();
            appender.list.clear();

            // When
            scheduler.report();

            // Then
            assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage)
                    .contains("smartthings api calls source=lifecycle count=0 blocked=0");
        }
    }
}
