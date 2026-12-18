package com.autota.server.global.config;

import com.autota.server.domain.assignment.dto.ProfessorAssignmentRequest;
import com.autota.server.domain.assignment.dto.ProfessorAssignmentResponse;
import com.autota.server.domain.course.dto.ProfessorCourseResponse;
import com.autota.server.domain.course.dto.StudentCourseResponse;
import com.autota.server.global.common.ApiResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 스프링 부트가 만드는 JsonMapper(실제 응답에 쓰는 것)에 JacksonConfig가 적용돼
 * 응답의 시각이 명세 형식(초까지)으로 나가는지 본다. DB 없이 Jackson 자동 설정만 올린다.
 */
class JacksonConfigTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class))
            .withUserConfiguration(JacksonConfig.class);

    /** 초 아래 7자리가 붙은 시각. 수정 전에는 "2026-11-27T17:18:19.9670856"으로 나갔다. */
    private static final LocalDateTime WITH_FRACTION = LocalDateTime.of(2026, 11, 27, 17, 18, 19, 967_085_600);

    @Test
    void 설정이_없으면_소수점이_그대로_나간다_수정_전_동작() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class))
                .run(context -> assertEquals("\"2026-11-27T17:18:19.9670856\"",
                        print("설정 없음", context.getBean(JsonMapper.class).writeValueAsString(WITH_FRACTION))));
    }

    @Test
    void 초_아래_값이_있어도_초까지만_나간다() {
        withMapper(mapper -> {
            assertEquals("\"2026-11-27T17:18:19\"", print("소수점 있음", mapper.writeValueAsString(WITH_FRACTION)));
            assertEquals("\"2026-11-21T23:59:00\"",
                    print("초가 0", mapper.writeValueAsString(LocalDateTime.of(2026, 11, 21, 23, 59, 0))));
            assertEquals("\"2026-11-21T00:00:00\"",
                    print("자정", mapper.writeValueAsString(LocalDateTime.of(2026, 11, 21, 0, 0))));
        });
    }

    @Test
    void 실제_응답_DTO의_시각이_명세_형식으로_나간다() {
        withMapper(mapper -> {
            // 서비스와 같은 방식: Instant.now()로 만든 값을 서울 시각으로 바꿔 DTO에 넣는다
            LocalDateTime now = LocalDateTime.ofInstant(Instant.now(), ZoneId.of("Asia/Seoul"));
            String pattern = "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}";

            String created = print("수업 개설", mapper.writeValueAsString(
                    ApiResponse.created(new ProfessorCourseResponse(3L, "자료구조", "2026-2", "DS-7K92-QX", 0, now))));
            assertEquals(true, created.matches(".*\"createdAt\":\"" + pattern + "\"}}"), created);

            String joined = print("수업 참여", mapper.writeValueAsString(
                    ApiResponse.created(new StudentCourseResponse(3L, "자료구조", "2026-2", "박서연", now))));
            assertEquals(true, joined.matches(".*\"joinedAt\":\"" + pattern + "\"}}"), joined);

            // 명세 3-2 예시와 글자 그대로 같아야 한다
            assertEquals("{\"success\":true,\"code\":\"COMMON-201\",\"message\":\"요청에 성공했습니다.\","
                            + "\"data\":{\"id\":7,\"courseId\":3,\"title\":\"2주차 과제\",\"dueAt\":\"2026-11-21T23:59:00\","
                            + "\"fullscreenRequired\":false,\"pasteBlocked\":false,\"activityLogged\":false,\"problemCount\":0}}",
                    print("과제 생성", mapper.writeValueAsString(ApiResponse.created(new ProfessorAssignmentResponse(
                            7L, 3L, "2주차 과제", LocalDateTime.of(2026, 11, 21, 23, 59, 0, 123_456_789), false, false, false, 0)))));
        });
    }

    @Test
    void 요청_파싱은_그대로다() {
        withMapper(mapper -> {
            ProfessorAssignmentRequest request = mapper.readValue(
                    "{\"title\":\"2주차 과제\",\"dueAt\":\"2026-11-21T23:59:00\"}", ProfessorAssignmentRequest.class);
            assertEquals(LocalDateTime.of(2026, 11, 21, 23, 59, 0), request.dueAt());
        });
    }

    private void withMapper(ThrowingConsumer test) {
        runner.run(context -> test.accept(context.getBean(JsonMapper.class)));
    }

    private static String print(String label, String json) {
        System.out.println("RESULT " + label + " -> " + json);
        return json;
    }

    @FunctionalInterface
    interface ThrowingConsumer {
        void accept(JsonMapper mapper) throws Exception;
    }
}
