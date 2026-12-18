package com.autota.server.domain.problem;

import com.autota.server.domain.assignment.entity.Assignment;
import com.autota.server.domain.assignment.repository.AssignmentRepository;
import com.autota.server.domain.auth.jwt.JwtProvider;
import com.autota.server.domain.course.entity.Course;
import com.autota.server.domain.course.entity.Enrollment;
import com.autota.server.domain.course.repository.CourseRepository;
import com.autota.server.domain.course.repository.EnrollmentRepository;
import com.autota.server.domain.user.entity.Role;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 화면 이탈 기록(PROC-08·06) API 테스트. 보안 필터부터 DB까지 실제 빈으로 돈다(DB만 H2).
 * 시간이 흐른 것은 기다리지 않고, 저장된 기록의 시각을 과거로 옮겨서 만든다(pass).
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:away-event;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class AwayEventApiTest {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final long PROFESSOR = 1L, OTHER_PROFESSOR = 2L, ADMIN = 99L;
    /** 학번순은 KIM(…01), LEE(…02), PARK(…03). id 순서와 다르게 잡았다. */
    private static final long LEE = 10L, KIM = 11L, PARK = 12L, OUTSIDER = 13L;
    private static final String FUTURE = "2099-11-21T23:59:00", PAST = "2020-01-01T00:00:00";

    @Autowired WebApplicationContext context;
    @Autowired JwtProvider jwtProvider;
    @Autowired JdbcTemplate jdbc;
    @Autowired CourseRepository courseRepository;
    @Autowired EnrollmentRepository enrollmentRepository;
    @Autowired AssignmentRepository assignmentRepository;

    MockMvc mvc;
    Course course;
    /** 전체화면 필수만 켠, 마감 전 과제. */
    long assignmentId;
    /** 그 과제의 문제. */
    long problemId;

    @BeforeEach
    void setUp() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        for (String table : List.of("away_events", "away_summaries", "testcases", "testcase_groups", "problems",
                "assignments", "enrollments", "courses", "users")) {
            jdbc.update("delete from " + table);
        }
        saveUser(PROFESSOR, "PROFESSOR", "나교수", null);
        saveUser(LEE, "STUDENT", "이학생", "20230002");
        saveUser(KIM, "STUDENT", "김학생", "20230001");
        saveUser(PARK, "STUDENT", "박학생", "20230003");
        saveUser(OUTSIDER, "STUDENT", "외부인", "20230004");

        course = courseRepository.save(Course.create(PROFESSOR, "자료구조", "2026-2", "DS-TEST-04"));
        for (long student : new long[]{LEE, KIM, PARK}) {
            enrollmentRepository.save(Enrollment.create(course, student));
        }
        assignmentId = saveAssignment(true, false, false, FUTURE);
        problemId = saveProblem(assignmentId);
    }

    // ---------- 화면 이탈 기록 (학생) ----------

    @Test
    void 이탈을_보내면_200과_빈_data를_돌려주고_저장한다() throws Exception {
        away(LEE, Role.STUDENT, problemId, "TAB_HIDDEN")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.code").value("COMMON-200"))
                .andExpect(jsonPath("$.message").value("요청에 성공했습니다."))
                .andExpect(jsonPath("$.data").value(nullValue()));

        assertEquals(List.of("TAB_HIDDEN"), storedTypes(LEE));
    }

    @ParameterizedTest
    @ValueSource(strings = {"FULLSCREEN_EXIT", "TAB_HIDDEN", "WINDOW_BLUR"})
    void 이탈_종류_세_가지를_보낸_그대로_저장한다(String type) throws Exception {
        record(LEE, type);

        assertEquals(List.of(type), storedTypes(LEE));
    }

    @Test
    void 시각은_요청에_실려_와도_쓰지_않고_서버가_받은_시각을_쓴다() throws Exception {
        awayRaw(LEE, Role.STUDENT, problemId, "{\"type\":\"TAB_HIDDEN\",\"occurredAt\":\"2020-01-01T00:00:00\"}")
                .andExpect(status().isOk());

        Instant stored = jdbc.queryForObject("select occurred_at from away_events", OffsetDateTime.class).toInstant();
        assertTrue(Duration.between(stored, Instant.now()).abs().getSeconds() < 5, "저장된 시각: " + stored);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"type\":null}"})
    void type이_없으면_400이고_errors에_type이_있다(String body) throws Exception {
        expectError(awayRaw(LEE, Role.STUDENT, problemId, body), 400, "COMMON-400")
                .andExpect(jsonPath("$.message").value("입력값이 올바르지 않습니다"))
                .andExpect(jsonPath("$.errors[0].field").value("type"))
                .andExpect(jsonPath("$.errors[0].reason").isString());
        assertEquals(0, count("away_events"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"type\":\"LEFT\"}", "{\"type\":\"return\"}", "{\"type\":\"\"}", "{\"type\":1}",
            "{\"type\":3}", "{\"type\":\"3\"}", "{\"type\":\" RETURN \"}", "{\"type\":true}",
            "{\"type\":[\"RETURN\"]}", "{\"type\":", ""})
    void 목록에_없는_type과_깨진_본문은_400이고_errors는_null이다(String body) throws Exception {
        record(LEE, "TAB_HIDDEN"); // RETURN으로 읽혔다면 저장될 상태를 만들어 둔다

        expectError(awayRaw(LEE, Role.STUDENT, problemId, body), 400, "COMMON-400")
                .andExpect(jsonPath("$.errors").value(nullValue()));
        assertEquals(List.of("TAB_HIDDEN"), storedTypes(LEE));
    }

    @Test
    void 학생이_아니면_COMMON_403() throws Exception {
        expectError(away(PROFESSOR, Role.PROFESSOR, problemId, "TAB_HIDDEN"), 403, "COMMON-403");
        expectError(away(ADMIN, Role.ADMIN, problemId, "TAB_HIDDEN"), 403, "COMMON-403");
        assertEquals(0, count("away_events"));
    }

    @Test
    void 토큰이_없으면_COMMON_401() throws Exception {
        expectError(mvc.perform(post("/api/v1/problems/{id}/away-events", problemId)
                .contentType(MediaType.APPLICATION_JSON).content("{\"type\":\"TAB_HIDDEN\"}")), 401, "COMMON-401");
    }

    @Test
    void 참여하지_않은_수업의_문제면_COURSE_004() throws Exception {
        expectError(away(OUTSIDER, Role.STUDENT, problemId, "TAB_HIDDEN"), 403, "COURSE-004");
        assertEquals(0, count("away_events"));
    }

    @Test
    void 문제가_없으면_PROBLEM_001() throws Exception {
        expectError(away(LEE, Role.STUDENT, 999_999L, "TAB_HIDDEN"), 404, "PROBLEM-001");
    }

    @Test
    void 문제_id가_숫자가_아니면_400이고_errors에_problemId가_있다() throws Exception {
        expectError(mvc.perform(auth(post("/api/v1/problems/abc/away-events"), LEE, Role.STUDENT)
                .contentType(MediaType.APPLICATION_JSON).content("{\"type\":\"TAB_HIDDEN\"}")), 400, "COMMON-400")
                .andExpect(jsonPath("$.errors[0].field").value("problemId"));
    }

    // ---------- 저장 조건 ----------

    @ParameterizedTest
    @CsvSource({
            "true,  false, false, 1",   // 전체화면 필수
            "false, false, true,  1",   // 과정 기록 수집
            "true,  true,  true,  1",
            "false, true,  false, 0",   // 붙여넣기 차단만으로는 남기지 않는다
            "false, false, false, 0"})
    void 전체화면_필수나_과정_기록_수집을_켠_과제에서만_저장한다(boolean fullscreen, boolean paste, boolean activity,
                                              int expected) throws Exception {
        long problem = saveProblem(saveAssignment(fullscreen, paste, activity, FUTURE));

        away(LEE, Role.STUDENT, problem, "TAB_HIDDEN")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("COMMON-200"))
                .andExpect(jsonPath("$.data").value(nullValue()));

        assertEquals(expected, count("away_events"));
    }

    @Test
    void 마감이_지난_과제는_200으로_응답하고_저장하지_않는다() throws Exception {
        long problem = saveProblem(saveAssignment(true, false, true, PAST));

        away(LEE, Role.STUDENT, problem, "TAB_HIDDEN")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("COMMON-200"));

        assertEquals(0, count("away_events"));
    }

    // ---------- 1초 안에 겹친 이탈 ----------

    @Test
    void 일초_안에_겹친_이탈은_먼저_온_것만_남긴다() throws Exception {
        record(LEE, "TAB_HIDDEN");
        record(LEE, "WINDOW_BLUR");
        record(LEE, "FULLSCREEN_EXIT");

        assertEquals(List.of("TAB_HIDDEN"), storedTypes(LEE));
    }

    @Test
    void 직전_이탈이_일초보다_전이면_따로_저장한다() throws Exception {
        record(LEE, "TAB_HIDDEN");
        pass(1_500);
        record(LEE, "WINDOW_BLUR");

        assertEquals(List.of("TAB_HIDDEN", "WINDOW_BLUR"), storedTypes(LEE));
    }

    @Test
    void 복귀는_직전_이탈과_일초_안이어도_저장한다() throws Exception {
        record(LEE, "TAB_HIDDEN");
        record(LEE, "RETURN");

        assertEquals(List.of("TAB_HIDDEN", "RETURN"), storedTypes(LEE));
    }

    @Test
    void 복귀_뒤에_온_이탈은_일초_안이어도_새_이탈로_저장한다() throws Exception {
        record(LEE, "TAB_HIDDEN");
        record(LEE, "RETURN");
        record(LEE, "WINDOW_BLUR");

        assertEquals(List.of("TAB_HIDDEN", "RETURN", "WINDOW_BLUR"), storedTypes(LEE));
    }

    @Test
    void 합치기는_같은_학생의_같은_문제_안에서만_한다() throws Exception {
        long otherProblem = saveProblem(assignmentId);

        record(LEE, "TAB_HIDDEN");
        record(KIM, "TAB_HIDDEN");
        away(LEE, Role.STUDENT, otherProblem, "TAB_HIDDEN").andExpect(status().isOk());

        assertEquals(3, count("away_events"));
    }

    @Test
    void 첫_이탈이_동시에_여러_건_와도_한_건만_저장한다() throws Exception {
        int requests = 4;
        ExecutorService pool = Executors.newFixedThreadPool(requests);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> statuses = new ArrayList<>();
        for (int i = 0; i < requests; i++) {
            statuses.add(pool.submit(() -> {
                start.await();
                return away(LEE, Role.STUDENT, problemId, "TAB_HIDDEN").andReturn().getResponse().getStatus();
            }));
        }
        start.countDown();
        for (Future<Integer> status : statuses) {
            assertEquals(200, status.get(20, TimeUnit.SECONDS));
        }
        pool.shutdown();

        assertEquals(List.of("TAB_HIDDEN"), storedTypes(LEE));
        assertEquals(1, count("away_summaries"));
    }

    // ---------- 복귀 ----------

    @Test
    void 열린_이탈이_없으면_복귀를_저장하지_않는다() throws Exception {
        record(LEE, "RETURN");                 // 이탈 없이 온 복귀
        assertEquals(List.of(), storedTypes(LEE));

        record(LEE, "TAB_HIDDEN");
        record(LEE, "RETURN");
        record(LEE, "RETURN");                 // 이미 닫힌 뒤의 복귀

        assertEquals(List.of("TAB_HIDDEN", "RETURN"), storedTypes(LEE));
    }

    // ---------- 100회 상한 ----------

    @Test
    void 이탈이_99건이면_100번째_이탈을_저장한다() throws Exception {
        insertAways(LEE, 99);

        record(LEE, "WINDOW_BLUR");

        assertEquals(100, count("away_events"));
    }

    @Test
    void 이탈이_100건이면_다음_이탈은_저장하지_않는다() throws Exception {
        insertAways(LEE, 100);

        record(LEE, "WINDOW_BLUR");
        pass(5_000);
        record(LEE, "WINDOW_BLUR");

        assertEquals(100, count("away_events"));
    }

    @Test
    void 상한은_학생마다_따로_센다() throws Exception {
        insertAways(LEE, 100);

        record(KIM, "TAB_HIDDEN");

        assertEquals(List.of("TAB_HIDDEN"), storedTypes(KIM));
    }

    @Test
    void 상한에_걸려_버린_이탈도_마지막_이탈_시각에는_반영한다() throws Exception {
        insertAways(LEE, 100);

        record(LEE, "TAB_HIDDEN");

        Instant last = jdbc.queryForObject("select last_away_at from away_summaries where problem_id = ? and student_id = ?",
                OffsetDateTime.class, problemId, LEE).toInstant();
        assertTrue(Duration.between(last, Instant.now()).abs().getSeconds() < 5, "마지막 이탈 시각: " + last);
    }

    @Test
    void 백번째_이탈을_닫는_복귀는_저장하고_버린_이탈_뒤의_복귀는_저장하지_않는다() throws Exception {
        insertAways(LEE, 100);

        record(LEE, "RETURN");        // 100번째 이탈을 닫는다
        record(LEE, "TAB_HIDDEN");    // 상한에 걸려 버린다
        record(LEE, "RETURN");        // 짝이 될 이탈이 없다

        assertEquals(101, count("away_events"));
        assertEquals(100, jdbc.queryForObject("select count(*) from away_events where type <> 'RETURN'", Integer.class));
    }

    @Test
    void 백번째_이탈이_열린_채로_버린_이탈이_오면_그_뒤의_복귀는_백번째_이탈을_닫는다() throws Exception {
        insertAways(LEE, 100);        // 마지막(100번째) 이탈이 10초 전이라 다음 이탈은 합쳐지지 않는다

        record(LEE, "TAB_HIDDEN");    // 상한에 걸려 버린다
        record(LEE, "RETURN");        // 아직 열린 100번째 이탈을 닫는다

        assertEquals(101, count("away_events"));
        assertEquals("RETURN", storedTypes(LEE).get(100));
    }

    // ---------- 화면 이탈 기록 조회 (교수) ----------

    @Test
    void 조회_기록이_없으면_빈_배열이다() throws Exception {
        events(PROFESSOR, Role.PROFESSOR, problemId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.code").value("COMMON-200"))
                .andExpect(jsonPath("$.message").value("요청에 성공했습니다."))
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data", hasSize(0)));
    }

    @Test
    void 조회_기록이_있는_학생만_학번순으로_돌려준다() throws Exception {
        record(LEE, "TAB_HIDDEN");
        record(KIM, "WINDOW_BLUR");   // PARK은 기록이 없다

        events(PROFESSOR, Role.PROFESSOR, problemId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].studentId").value(contains((int) KIM, (int) LEE)))
                .andExpect(jsonPath("$.data[*].studentName").value(contains("김학생", "이학생")))
                .andExpect(jsonPath("$.data[*].studentNo").value(contains("20230001", "20230002")))
                .andExpect(jsonPath("$.data[0].events[*].type").value(contains("WINDOW_BLUR")))
                .andExpect(jsonPath("$.data[0].length()").value(9));
    }

    @Test
    void 조회_학번이_없는_학생은_맨_뒤에_온다() throws Exception {
        long noNumber = 5L;   // id는 가장 작지만 학번이 없다
        saveUser(noNumber, "STUDENT", "청강생", null);
        enrollmentRepository.save(Enrollment.create(course, noNumber));
        record(noNumber, "TAB_HIDDEN");
        record(LEE, "TAB_HIDDEN");

        events(PROFESSOR, Role.PROFESSOR, problemId)
                .andExpect(jsonPath("$.data[*].studentId").value(contains((int) LEE, (int) noNumber)))
                .andExpect(jsonPath("$.data[1].studentNo").value(nullValue()));
    }

    @Test
    void 조회_이탈과_복귀_한_쌍이면_그_길이가_awayMs다() throws Exception {
        record(LEE, "TAB_HIDDEN");
        pass(5_000);
        record(LEE, "RETURN");

        events(PROFESSOR, Role.PROFESSOR, problemId)
                .andExpect(jsonPath("$.data[0].awayCount").value(1))
                .andExpect(jsonPath("$.data[0].awayMs").value(allOf(greaterThanOrEqualTo(5_000), lessThan(6_000))))
                .andExpect(jsonPath("$.data[0].openAwayCount").value(0))
                .andExpect(jsonPath("$.data[0].capped").value(false))
                .andExpect(jsonPath("$.data[0].events[*].type").value(contains("TAB_HIDDEN", "RETURN")))
                .andExpect(jsonPath("$.data[0].events[0].length()").value(2));
    }

    @Test
    void 조회_여러_번의_이탈_길이를_더한다() throws Exception {
        record(LEE, "TAB_HIDDEN");
        pass(2_000);
        record(LEE, "RETURN");
        pass(1_000);
        record(LEE, "WINDOW_BLUR");
        pass(3_000);
        record(LEE, "RETURN");

        events(PROFESSOR, Role.PROFESSOR, problemId)
                .andExpect(jsonPath("$.data[0].awayCount").value(2))
                .andExpect(jsonPath("$.data[0].awayMs").value(allOf(greaterThanOrEqualTo(5_000), lessThan(6_000))))
                .andExpect(jsonPath("$.data[0].openAwayCount").value(0));
    }

    @Test
    void 조회_복귀가_없는_이탈은_openAwayCount로_세고_awayMs에_넣지_않는다() throws Exception {
        record(LEE, "TAB_HIDDEN");
        pass(5_000);
        record(LEE, "RETURN");
        pass(3_000);
        record(LEE, "WINDOW_BLUR");   // 돌아오지 않았다
        pass(60_000);

        events(PROFESSOR, Role.PROFESSOR, problemId)
                .andExpect(jsonPath("$.data[0].awayCount").value(2))
                .andExpect(jsonPath("$.data[0].awayMs").value(allOf(greaterThanOrEqualTo(5_000), lessThan(6_000))))
                .andExpect(jsonPath("$.data[0].openAwayCount").value(1));
    }

    @Test
    void 조회_복귀_없이_다음_이탈이_오면_앞의_이탈은_열린_이탈이다() throws Exception {
        record(LEE, "FULLSCREEN_EXIT");
        pass(4_000);
        record(LEE, "TAB_HIDDEN");
        pass(2_000);
        record(LEE, "RETURN");

        events(PROFESSOR, Role.PROFESSOR, problemId)
                .andExpect(jsonPath("$.data[0].events[*].type").value(contains("FULLSCREEN_EXIT", "TAB_HIDDEN", "RETURN")))
                .andExpect(jsonPath("$.data[0].awayCount").value(2))
                .andExpect(jsonPath("$.data[0].openAwayCount").value(1))
                .andExpect(jsonPath("$.data[0].awayMs").value(allOf(greaterThanOrEqualTo(2_000), lessThan(3_000))));
    }

    @Test
    void 조회_시각은_한국_시간으로_초까지_내린다() throws Exception {
        record(LEE, "TAB_HIDDEN");
        String stored = seoul(jdbc.queryForObject("select occurred_at from away_events", OffsetDateTime.class).toInstant());

        events(PROFESSOR, Role.PROFESSOR, problemId)
                .andExpect(jsonPath("$.data[0].events[0].occurredAt").value(stored))
                .andExpect(jsonPath("$.data[0].lastAwayAt").value(stored));
    }

    @Test
    void 조회_lastAwayAt은_마지막_이탈의_시각이고_복귀의_시각이_아니다() throws Exception {
        record(LEE, "TAB_HIDDEN");
        pass(60_000);
        record(LEE, "RETURN");

        String body = events(PROFESSOR, Role.PROFESSOR, problemId).andReturn().getResponse().getContentAsString();
        String lastAwayAt = JsonPath.read(body, "$.data[0].lastAwayAt");

        assertEquals(JsonPath.<String>read(body, "$.data[0].events[0].occurredAt"), lastAwayAt);
        assertNotEquals(JsonPath.<String>read(body, "$.data[0].events[1].occurredAt"), lastAwayAt);
    }

    @Test
    void 조회_이탈이_100건이면_capped이고_lastAwayAt은_버린_이탈의_시각이다() throws Exception {
        insertAways(LEE, 100);
        record(LEE, "TAB_HIDDEN");   // 상한에 걸려 버린다. 마지막으로 저장된 이탈보다 10초쯤 뒤다
        String last = seoul(jdbc.queryForObject("select last_away_at from away_summaries", OffsetDateTime.class).toInstant());

        events(PROFESSOR, Role.PROFESSOR, problemId)
                .andExpect(jsonPath("$.data[0].awayCount").value(100))
                .andExpect(jsonPath("$.data[0].capped").value(true))
                .andExpect(jsonPath("$.data[0].openAwayCount").value(100))
                .andExpect(jsonPath("$.data[0].awayMs").value(0))
                .andExpect(jsonPath("$.data[0].events", hasSize(100)))
                .andExpect(jsonPath("$.data[0].lastAwayAt").value(last))
                .andExpect(jsonPath("$.data[0].events[99].occurredAt").value(not(last)));
    }

    @Test
    void 조회_이탈이_99건이면_capped가_아니다() throws Exception {
        insertAways(LEE, 98);
        record(LEE, "TAB_HIDDEN");

        events(PROFESSOR, Role.PROFESSOR, problemId)
                .andExpect(jsonPath("$.data[0].awayCount").value(99))
                .andExpect(jsonPath("$.data[0].capped").value(false));
    }

    @Test
    void 조회_studentId를_주면_그_학생의_기록만_돌려준다() throws Exception {
        record(LEE, "TAB_HIDDEN");
        record(KIM, "TAB_HIDDEN");

        eventsOf(PROFESSOR, Role.PROFESSOR, problemId, String.valueOf(LEE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(1)))
                .andExpect(jsonPath("$.data[0].studentId").value((int) LEE))
                .andExpect(jsonPath("$.data[0].lastAwayAt").isString());
    }

    @Test
    void 조회_studentId의_학생에게_기록이_없으면_빈_배열이다() throws Exception {
        record(LEE, "TAB_HIDDEN");

        eventsOf(PROFESSOR, Role.PROFESSOR, problemId, String.valueOf(PARK))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(0)));
    }

    @Test
    void 조회_studentId가_숫자가_아니면_400이고_errors에_studentId가_있다() throws Exception {
        expectError(eventsOf(PROFESSOR, Role.PROFESSOR, problemId, "abc"), 400, "COMMON-400")
                .andExpect(jsonPath("$.errors[0].field").value("studentId"));
    }

    @Test
    void 조회_다른_문제의_기록은_섞이지_않는다() throws Exception {
        long otherProblem = saveProblem(assignmentId);
        away(LEE, Role.STUDENT, otherProblem, "TAB_HIDDEN").andExpect(status().isOk());
        record(KIM, "TAB_HIDDEN");

        events(PROFESSOR, Role.PROFESSOR, problemId)
                .andExpect(jsonPath("$.data[*].studentId").value(contains((int) KIM)));
        events(PROFESSOR, Role.PROFESSOR, otherProblem)
                .andExpect(jsonPath("$.data[*].studentId").value(contains((int) LEE)));
    }

    @Test
    void 조회_교수가_아니면_COMMON_403() throws Exception {
        expectError(events(LEE, Role.STUDENT, problemId), 403, "COMMON-403");
        expectError(events(ADMIN, Role.ADMIN, problemId), 403, "COMMON-403");
    }

    @Test
    void 조회_토큰이_없으면_COMMON_401() throws Exception {
        expectError(mvc.perform(get("/api/v1/professor/problems/{id}/away-events", problemId)), 401, "COMMON-401");
    }

    @Test
    void 조회_다른_교수의_수업_문제면_COURSE_004() throws Exception {
        record(LEE, "TAB_HIDDEN");

        expectError(events(OTHER_PROFESSOR, Role.PROFESSOR, problemId), 403, "COURSE-004");
    }

    @Test
    void 조회_문제가_없으면_PROBLEM_001() throws Exception {
        expectError(events(PROFESSOR, Role.PROFESSOR, 999_999L), 404, "PROBLEM-001");
    }

    @Test
    void Swagger에_두_API가_문제_태그와_요약_에러_응답과_함께_나온다() throws Exception {
        String record = "$.paths['/api/v1/problems/{problemId}/away-events'].post";
        String list = "$.paths['/api/v1/professor/problems/{problemId}/away-events'].get";

        mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath(record + ".tags[0]").value("문제"))
                .andExpect(jsonPath(record + ".summary").value("화면 이탈 기록"))
                .andExpect(jsonPath(record + ".responses['400']").exists())
                .andExpect(jsonPath(record + ".responses['403']").exists())
                .andExpect(jsonPath(record + ".responses['404']").exists())
                .andExpect(jsonPath(list + ".tags[0]").value("문제"))
                .andExpect(jsonPath(list + ".summary").value("화면 이탈 기록 조회"))
                .andExpect(jsonPath(list + ".parameters[?(@.name == 'studentId')].required").value(contains(false)))
                .andExpect(jsonPath(list + ".responses['403']").exists())
                .andExpect(jsonPath(list + ".responses['404']").exists());
    }

    @Test
    void Swagger의_type에는_값_네_개가_목록으로_나온다() throws Exception {
        mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.components.schemas.AwayEventRequest.properties.type.enum")
                        .value(contains("FULLSCREEN_EXIT", "TAB_HIDDEN", "WINDOW_BLUR", "RETURN")))
                .andExpect(jsonPath("$.components.schemas.AwayEvent.properties.type.enum")
                        .value(contains("FULLSCREEN_EXIT", "TAB_HIDDEN", "WINDOW_BLUR", "RETURN")));
    }

    // ---------- 헬퍼 ----------

    private ResultActions away(long userId, Role role, long problemId, String type) throws Exception {
        return awayRaw(userId, role, problemId, "{\"type\":\"" + type + "\"}");
    }

    private ResultActions awayRaw(long userId, Role role, long problemId, String json) throws Exception {
        return mvc.perform(auth(post("/api/v1/problems/{id}/away-events", problemId), userId, role)
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private ResultActions events(long userId, Role role, long problemId) throws Exception {
        return mvc.perform(auth(get("/api/v1/professor/problems/{id}/away-events", problemId), userId, role));
    }

    private ResultActions eventsOf(long userId, Role role, long problemId, String studentId) throws Exception {
        return mvc.perform(auth(get("/api/v1/professor/problems/{id}/away-events", problemId), userId, role)
                .param("studentId", studentId));
    }

    /** 응답에 나가는 시각 형식: 한국 시간, 초까지. */
    private static String seoul(Instant instant) {
        return LocalDateTime.ofInstant(instant, SEOUL).format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"));
    }

    /** 기본 문제에 학생의 기록 한 건을 보낸다. 저장 여부와 무관하게 200이어야 한다. */
    private void record(long studentId, String type) throws Exception {
        away(studentId, Role.STUDENT, problemId, type).andExpect(status().isOk());
    }

    /** 시간이 흐른 것처럼, 지금까지 저장된 기록의 시각을 그만큼 과거로 옮긴다. */
    private void pass(int millis) {
        jdbc.update("update away_events set occurred_at = dateadd(MILLISECOND, " + -millis + ", occurred_at)");
        jdbc.update("update away_summaries set last_away_at = dateadd(MILLISECOND, " + -millis + ", last_away_at)");
    }

    /** 기본 문제에 2초 간격의 이탈 n건을 직접 넣는다. 마지막 기록이 10초 전이고 복귀는 없다. */
    private void insertAways(long studentId, int n) {
        Instant first = Instant.now().minusSeconds(10 + 2L * (n - 1));
        for (int i = 0; i < n; i++) {
            jdbc.update("insert into away_events (problem_id, student_id, type, occurred_at) values (?, ?, 'TAB_HIDDEN', ?)",
                    problemId, studentId, OffsetDateTime.ofInstant(first.plusSeconds(2L * i), ZoneOffset.UTC));
        }
    }

    /** 기본 문제에 저장된 학생의 기록 종류. 저장된 순서대로. */
    private List<String> storedTypes(long studentId) {
        return jdbc.queryForList("select type from away_events where problem_id = ? and student_id = ? order by id",
                String.class, problemId, studentId);
    }

    private int count(String table) {
        return jdbc.queryForObject("select count(*) from " + table, Integer.class);
    }

    private long saveAssignment(boolean fullscreen, boolean paste, boolean activity, String dueAt) {
        return assignmentRepository.save(Assignment.create(course.getId(), "기말 실습",
                LocalDateTime.parse(dueAt).atZone(SEOUL).toInstant(), fullscreen, paste, activity)).getId();
    }

    /** 담당 교수로 케이스 1개짜리 문제를 등록한다. */
    private long saveProblem(long assignmentId) throws Exception {
        String json = "{\"title\":\"괄호 문자열 검사\",\"description\":\"설명\",\"inputFormat\":\"입력\","
                + "\"outputFormat\":\"출력\",\"timeLimitMs\":1000,\"memoryLimitMb\":128,\"resubmitAllowed\":true,"
                + "\"testcases\":[{\"input\":\"()\",\"expectedOutput\":\"YES\",\"isPublic\":true}]}";
        String response = mvc.perform(auth(post("/api/v1/professor/assignments/{id}/problems", assignmentId),
                        PROFESSOR, Role.PROFESSOR).contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(response, "$.data.id")).longValue();
    }

    private void saveUser(long id, String role, String name, String studentNo) {
        jdbc.update("insert into users (id, role, name, student_no, email, password_hash) values (?, ?, ?, ?, ?, 'x')",
                id, role, name, studentNo, "user" + id + "@test.local");
    }

    private MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder request, long userId, Role role) {
        return request.header("Authorization", "Bearer " + jwtProvider.createAccessToken(userId, role));
    }

    /** 실패 응답 공통 형식: success=false, data=null, timestamp·path 포함. */
    private ResultActions expectError(ResultActions result, int httpStatus, String code) throws Exception {
        return result.andExpect(status().is(httpStatus))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.data").value(nullValue()))
                .andExpect(jsonPath("$.timestamp").isString())
                .andExpect(jsonPath("$.path").isString())
                .andExpect(jsonPath("$.errors").hasJsonPath());
    }
}
