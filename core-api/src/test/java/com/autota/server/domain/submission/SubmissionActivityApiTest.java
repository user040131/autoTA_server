package com.autota.server.domain.submission;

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
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.ResultMatcher;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 과정 기록 수집(PROC-04)과 제출 과정 지표 조회·의심 라벨(PROC-05·06) API 테스트.
 * 보안 필터부터 DB까지 실제 빈으로 돈다(DB만 H2, RabbitMQ는 mock). 임계값은 application.yml의 임시값이다
 * (한 번에 들어온 글자 50%, 거의의 기준 5%, 분당 600자).
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:submission-activity;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class SubmissionActivityApiTest {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final long PROFESSOR = 1L, OTHER_PROFESSOR = 2L, ADMIN = 99L;
    /** 학번순은 KIM(…01), LEE(…02). id 순서와 다르게 잡았다. */
    private static final long LEE = 10L, KIM = 11L;
    /** 400자짜리 코드. 임시 임계값으로는 한 번에 200자 이상, 지운 글자 20자 이하, 40초 미만이 라벨의 경계다. */
    private static final String CODE = "n = n + 1\n".repeat(40);
    private static final int LENGTH = 400;

    @Autowired WebApplicationContext context;
    @Autowired JwtProvider jwtProvider;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper objectMapper;
    @Autowired CourseRepository courseRepository;
    @Autowired EnrollmentRepository enrollmentRepository;
    @Autowired AssignmentRepository assignmentRepository;
    @MockitoBean RabbitTemplate rabbitTemplate;

    MockMvc mvc;
    /** 과정 기록 수집을 켠 과제의 문제. */
    long loggedProblem;
    /** 수집을 켜지 않은 과제의 문제. */
    long plainProblem;

    @BeforeEach
    void setUp() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        doAnswer(inv -> {
            inv.getArgument(3, CorrelationData.class).getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbitTemplate).send(any(), any(), any(Message.class), any(CorrelationData.class));
        for (String table : List.of("score_adjustments", "scores", "submission_case_results", "judge_failures",
                "submissions", "testcases", "testcase_groups", "problems", "assignments", "enrollments", "courses",
                "users")) {
            jdbc.update("delete from " + table);
        }
        saveUser(PROFESSOR, "PROFESSOR", "나교수", null);
        saveUser(LEE, "STUDENT", "이학생", "20230002");
        saveUser(KIM, "STUDENT", "김학생", "20230001");

        Course course = courseRepository.save(Course.create(PROFESSOR, "자료구조", "2026-2", "DS-TEST-05"));
        enrollmentRepository.save(Enrollment.create(course, LEE));
        enrollmentRepository.save(Enrollment.create(course, KIM));
        Instant dueAt = LocalDateTime.parse("2099-11-21T23:59:00").atZone(SEOUL).toInstant();
        loggedProblem = saveProblem(assignmentRepository.save(
                Assignment.create(course.getId(), "과정 기록 과제", dueAt, false, false, true)).getId());
        plainProblem = saveProblem(assignmentRepository.save(
                Assignment.create(course.getId(), "보통 과제", dueAt)).getId());
    }

    // ---------- 코드 제출의 activity ----------

    @Test
    void 과정_기록을_켠_과제에_activity를_보내면_저장되고_제출_응답은_그대로다() throws Exception {
        String response = submit(LEE, loggedProblem, CODE, normal())
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.code").value("COMMON-202"))
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andExpect(jsonPath("$.data.length()").value(4))
                .andReturn().getResponse().getContentAsString();
        long id = ((Number) JsonPath.read(response, "$.data.id")).longValue();

        assertEquals(1, storedActivities());
        activity(id)
                .andExpect(jsonPath("$.data.activity.openedAt").value("2026-12-11T14:00:12"))
                .andExpect(jsonPath("$.data.activity.activeMs").value(600_000))
                .andExpect(jsonPath("$.data.activity.insertedChars").value(600))
                .andExpect(jsonPath("$.data.activity.deletedChars").value(200))
                .andExpect(jsonPath("$.data.activity.maxInsertChars").value(12))
                .andExpect(jsonPath("$.data.activity.pasteAttempts").value(0))
                .andExpect(jsonPath("$.data.activity.pastedChars").value(0))
                .andExpect(jsonPath("$.data.activity.finalCodeLength").value(LENGTH))
                .andExpect(jsonPath("$.data.activity.length()").value(8));
    }

    @Test
    void activity가_없어도_제출은_받는다() throws Exception {
        long id = submitOk(LEE, loggedProblem, CODE, null);

        assertEquals(0, storedActivities());
        activity(id).andExpect(jsonPath("$.data.activity").value(nullValue()));
    }

    @Test
    void activity가_null이어도_제출은_받는다() throws Exception {
        mvc.perform(auth(post("/api/v1/problems/{id}/submissions", loggedProblem), LEE, Role.STUDENT)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"print(1)\",\"activity\":null}"))
                .andExpect(status().isAccepted());

        assertEquals(0, storedActivities());
    }

    /** 과정 기록 때문에 제출을 놓치게 하지 않는다. 읽을 수 없으면 통째로 버리고, 조회 때 NO_LOG가 붙는다. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("unreadableActivities")
    void 읽을_수_없는_activity는_통째로_버리고_제출은_받는다(String name, Object activity) throws Exception {
        long id = submitOk(LEE, loggedProblem, CODE, activity);

        assertEquals(0, storedActivities());
        activity(id)
                .andExpect(jsonPath("$.data.activity").value(nullValue()))
                .andExpect(jsonPath("$.data.suspicionLabels[*].code").value(contains("NO_LOG")));
    }

    static Stream<Arguments> unreadableActivities() {
        return Stream.of(
                Arguments.of("객체가 아니라 문자열", "abc"),
                Arguments.of("객체가 아니라 배열", List.of(1)),
                Arguments.of("객체가 아니라 숫자", 5),
                Arguments.of("객체가 아니라 참·거짓", true),
                Arguments.of("빈 객체", Map.of()),
                Arguments.of("값 하나가 없음", without("pastedChars")),
                Arguments.of("값 하나가 null", with("deletedChars", null)),
                Arguments.of("음수", with("insertedChars", -1)),
                Arguments.of("숫자 자리에 글자", with("activeMs", "abc")),
                Arguments.of("숫자를 따옴표로 감쌈", with("activeMs", "600000")),
                Arguments.of("숫자 자리에 객체", with("maxInsertChars", Map.of())),
                Arguments.of("int 범위를 넘는 수", with("insertedChars", 3_000_000_000L)),
                Arguments.of("long 범위를 넘는 수", with("activeMs", new BigInteger("99999999999999999999"))),
                Arguments.of("double로 읽으면 무한대가 되는 수", with("activeMs", new BigDecimal("1e999"))),
                Arguments.of("시각이 없음", without("openedAt")),
                Arguments.of("시각 자리에 숫자", with("openedAt", 1765429212)),
                Arguments.of("읽을 수 없는 시각", with("openedAt", "어제 오후")),
                Arguments.of("연도가 네 자리를 넘는 시각", with("openedAt", "+12345-01-01T00:00:00Z")),
                Arguments.of("1970년보다 앞선 시각", with("openedAt", "1969-12-31T23:59:59Z")));
    }

    @Test
    void 과정_기록을_켜지_않은_과제에_온_activity는_저장하지_않는다() throws Exception {
        submitOk(LEE, plainProblem, CODE, normal());

        assertEquals(0, storedActivities());
    }

    /** 브라우저의 toISOString()은 UTC에 Z와 밀리초를 붙인다. 오프셋이 없으면 공통 규칙대로 한국 시간이다. */
    @ParameterizedTest
    @ValueSource(strings = {"2026-12-11T14:00:12", "2026-12-11T14:00:12.345", "2026-12-11T05:00:12.345Z",
            "2026-12-11T14:00:12+09:00"})
    void openedAt은_오프셋이_없으면_한국_시간으로_읽고_있으면_한국_시간으로_바꾼다(String openedAt) throws Exception {
        long id = submitOk(LEE, loggedProblem, CODE, with("openedAt", openedAt));

        activity(id).andExpect(jsonPath("$.data.activity.openedAt").value("2026-12-11T14:00:12"));
    }

    @Test
    void 소수로_온_숫자는_소수점_아래를_버리고_받는다() throws Exception {
        long id = submitOk(LEE, loggedProblem, CODE, with("activeMs", 600000.9));

        activity(id).andExpect(jsonPath("$.data.activity.activeMs").value(600_000));
    }

    @Test
    void activity의_모르는_값은_무시한다() throws Exception {
        long id = submitOk(LEE, loggedProblem, CODE, with("keys", List.of("a", "b")));

        activity(id)
                .andExpect(jsonPath("$.data.activity.activeMs").value(600_000))
                .andExpect(jsonPath("$.data.activity.length()").value(8));
    }

    @Test
    void 채점_요청_메시지에는_activity를_싣지_않는다() throws Exception {
        submitOk(LEE, loggedProblem, CODE, normal());

        ArgumentCaptor<Message> message = ArgumentCaptor.forClass(Message.class);
        verify(rabbitTemplate).send(eq(""), eq("judge.queue"), message.capture(), any(CorrelationData.class));
        String body = new String(message.getValue().getBody(), StandardCharsets.UTF_8);
        assertFalse(body.contains("activity") || body.contains("activeMs"), body);
    }

    // ---------- 제출 과정 지표 조회 ----------

    @Test
    void 지표_조회는_명세의_값_일곱_개를_돌려준다() throws Exception {
        long id = submitOk(LEE, loggedProblem, CODE, normal());

        activity(id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.code").value("COMMON-200"))
                .andExpect(jsonPath("$.data.submissionId").value(id))
                .andExpect(jsonPath("$.data.problemId").value(loggedProblem))
                .andExpect(jsonPath("$.data.studentId").value(LEE))
                .andExpect(jsonPath("$.data.activityLogged").value(true))
                .andExpect(jsonPath("$.data.activity").isMap())
                .andExpect(jsonPath("$.data.suspicionLabels").value(empty()))
                .andExpect(jsonPath("$.data.tamperSuspected").value(nullValue()))
                .andExpect(jsonPath("$.data.length()").value(7));
    }

    @Test
    void 지표_변조_의심은_과정_기록_설정과_상관없이_나온다() throws Exception {
        for (long problem : new long[]{loggedProblem, plainProblem}) {
            long id = submitOk(LEE, problem, CODE, null);
            jdbc.update("update submissions set tamper_suspected = true where id = ?", id);

            activity(id).andExpect(jsonPath("$.data.tamperSuspected").value(true));
        }
    }

    @Test
    void 지표_과정_기록을_켜지_않은_과제면_activity는_null이고_라벨은_빈_배열이다() throws Exception {
        long id = submitOk(LEE, plainProblem, CODE, null);

        activity(id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.activityLogged").value(false))
                .andExpect(jsonPath("$.data.activity").value(nullValue()))
                .andExpect(jsonPath("$.data.suspicionLabels").value(empty()))
                .andExpect(jsonPath("$.data.tamperSuspected").value(nullValue()))
                .andExpect(jsonPath("$.data.length()").value(7));
    }

    @Test
    void 지표_과정_기록을_켠_과제인데_activity가_없으면_NO_LOG다() throws Exception {
        long id = submitOk(LEE, loggedProblem, CODE, null);

        activity(id)
                .andExpect(jsonPath("$.data.activityLogged").value(true))
                .andExpect(jsonPath("$.data.activity").value(nullValue()))
                .andExpect(jsonPath("$.data.suspicionLabels[*].code").value(contains("NO_LOG")))
                .andExpect(jsonPath("$.data.suspicionLabels[0].detail").value("과정 기록이 없음"))
                .andExpect(jsonPath("$.data.suspicionLabels[0].length()").value(2));
    }

    @Test
    void 지표_보고한_코드_길이가_실제와_다르면_NO_LOG이고_activity는_그대로_보여_준다() throws Exception {
        long id = submitOk(LEE, loggedProblem, CODE, with("finalCodeLength", 399));

        activity(id)
                .andExpect(jsonPath("$.data.activity.finalCodeLength").value(399))
                .andExpect(jsonPath("$.data.suspicionLabels[*].code").value(contains("NO_LOG")))
                .andExpect(jsonPath("$.data.suspicionLabels[0].detail").value("보고된 코드 길이 399자가 실제 400자와 다름"));
    }

    /** 줄바꿈이 CRLF인 440자 코드. 브라우저가 그대로 세면 440, 줄바꿈을 한 글자로 세면 400이다. */
    @ParameterizedTest
    @CsvSource({"440,false", "400,false", "420,true"})
    void 지표_CRLF_코드는_줄바꿈을_어느_쪽으로_센_길이든_맞는_것으로_본다(int reported, boolean noLog) throws Exception {
        long id = submitOk(LEE, loggedProblem, "n = n + 1\r\n".repeat(40), with("finalCodeLength", reported));

        activity(id).andExpect(noLog ? labelCodes("NO_LOG") : labelCodes());
    }

    @ParameterizedTest
    @CsvSource({"200,true", "199,false"})
    void 지표_한_번에_들어온_글자가_코드_길이의_절반_이상이면_BULK_INSERT다(int maxInsert, boolean labeled) throws Exception {
        long id = submitOk(LEE, loggedProblem, CODE, with("maxInsertChars", maxInsert));

        ResultActions result = activity(id).andExpect(labeled ? labelCodes("BULK_INSERT") : labelCodes());
        if (labeled) {
            result.andExpect(jsonPath("$.data.suspicionLabels[0].detail").value("400자 중 200자가 한 번에 입력됨"));
        }
    }

    @Test
    void 지표_붙여넣은_글자가_코드_길이의_절반_이상이면_BULK_INSERT다() throws Exception {
        Map<String, Object> pasted = with("pastedChars", 380);
        pasted.put("pasteAttempts", 2);
        long id = submitOk(LEE, loggedProblem, CODE, pasted);

        activity(id)
                .andExpect(jsonPath("$.data.suspicionLabels[*].code").value(contains("BULK_INSERT")))
                .andExpect(jsonPath("$.data.suspicionLabels[0].detail").value("400자 중 380자가 붙여넣기로 입력됨"));
    }

    @Test
    void 지표_한_번에_들어온_글자와_붙여넣은_글자가_모두_많으면_라벨_하나에_함께_적는다() throws Exception {
        Map<String, Object> pasted = with("pastedChars", 380);
        pasted.put("maxInsertChars", 380);
        long id = submitOk(LEE, loggedProblem, CODE, pasted);

        activity(id)
                .andExpect(jsonPath("$.data.suspicionLabels[*].code").value(contains("BULK_INSERT")))
                .andExpect(jsonPath("$.data.suspicionLabels[0].detail")
                        .value("400자 중 380자가 한 번에 입력됨, 380자가 붙여넣기로 입력됨"));
    }

    /** 넣은 글자, 지운 글자, 라벨 여부. 400자의 20%인 80자가 "거의"의 경계다. */
    @ParameterizedTest
    @CsvSource({"405,5,true", "480,80,true", "320,0,true", "481,80,false", "319,0,false", "405,81,false"})
    void 지표_지운_글자가_거의_없고_넣은_글자가_코드_길이와_거의_같으면_LOW_EDIT다(
            int inserted, int deleted, boolean labeled) throws Exception {
        Map<String, Object> activity = with("insertedChars", inserted);
        activity.put("deletedChars", deleted);
        long id = submitOk(LEE, loggedProblem, CODE, activity);

        ResultActions result = activity(id).andExpect(labeled ? labelCodes("LOW_EDIT") : labelCodes());
        if (labeled) {
            result.andExpect(jsonPath("$.data.suspicionLabels[0].detail")
                    .value(inserted + "자를 넣는 동안 지운 글자가 " + deleted + "자"));
        }
    }

    /** 400자를 분당 600자로 넣으면 40초다. 그보다 짧으면 라벨이 붙는다. */
    @ParameterizedTest
    @CsvSource({"39999,true", "0,true", "40000,false"})
    void 지표_입력_시간이_코드_길이에_비해_너무_짧으면_TOO_FAST다(long activeMs, boolean labeled) throws Exception {
        long id = submitOk(LEE, loggedProblem, CODE, with("activeMs", activeMs));

        ResultActions result = activity(id).andExpect(labeled ? labelCodes("TOO_FAST") : labelCodes());
        if (labeled) {
            result.andExpect(jsonPath("$.data.suspicionLabels[0].detail")
                    .value("400자를 " + activeMs / 1000 + "초 동안 입력함"));
        }
    }

    @Test
    void 지표_라벨이_여럿이면_명세의_표_순서대로_나온다() throws Exception {
        Map<String, Object> activity = normal();
        activity.put("finalCodeLength", 399);
        activity.put("maxInsertChars", 390);
        activity.put("insertedChars", 400);
        activity.put("deletedChars", 0);
        activity.put("activeMs", 5000);
        long id = submitOk(LEE, loggedProblem, CODE, activity);

        activity(id).andExpect(jsonPath("$.data.suspicionLabels[*].code")
                .value(contains("NO_LOG", "BULK_INSERT", "LOW_EDIT", "TOO_FAST")));
    }

    @Test
    void 지표_다른_교수의_수업에_낸_제출이면_COURSE_004() throws Exception {
        long id = submitOk(LEE, loggedProblem, CODE, normal());

        expectError(activity(OTHER_PROFESSOR, Role.PROFESSOR, id), 403, "COURSE-004");
    }

    @Test
    void 지표_제출이_없으면_SUBMISSION_001() throws Exception {
        expectError(activity(PROFESSOR, Role.PROFESSOR, 999_999L), 404, "SUBMISSION-001");
    }

    @Test
    void 지표_교수가_아니면_COMMON_403() throws Exception {
        long id = submitOk(LEE, loggedProblem, CODE, normal());

        expectError(activity(LEE, Role.STUDENT, id), 403, "COMMON-403");
        expectError(activity(ADMIN, Role.ADMIN, id), 403, "COMMON-403");
    }

    @Test
    void 지표_토큰이_없으면_COMMON_401() throws Exception {
        expectError(mvc.perform(get("/api/v1/professor/submissions/{id}/activity", 1)), 401, "COMMON-401");
    }

    @Test
    void 지표_제출_id가_숫자가_아니면_400이고_errors에_submissionId가_있다() throws Exception {
        expectError(mvc.perform(auth(get("/api/v1/professor/submissions/abc/activity"), PROFESSOR, Role.PROFESSOR)),
                400, "COMMON-400")
                .andExpect(jsonPath("$.errors[0].field").value("submissionId"));
    }

    // ---------- 제출 검토 목록의 의심 라벨 ----------

    @Test
    void 목록_과정_기록을_켠_과제는_학생마다_라벨이_나온다() throws Exception {
        submitOk(KIM, loggedProblem, CODE, null);
        submitOk(LEE, loggedProblem, CODE, with("maxInsertChars", 390));

        list(loggedProblem)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].studentId").value(contains((int) KIM, (int) LEE)))
                .andExpect(jsonPath("$.data[0].submission.suspicionLabels[*].code").value(contains("NO_LOG")))
                .andExpect(jsonPath("$.data[0].submission.suspicionLabels[0].detail").value("과정 기록이 없음"))
                .andExpect(jsonPath("$.data[1].submission.suspicionLabels[*].code").value(contains("BULK_INSERT")))
                .andExpect(jsonPath("$.data[1].submission.suspicionLabels[0].detail")
                        .value("400자 중 390자가 한 번에 입력됨"))
                .andExpect(jsonPath("$.data[0].submission.tamperSuspected").value(nullValue()))
                .andExpect(jsonPath("$.data[1].submission.tamperSuspected").value(nullValue()));
    }

    @Test
    void 목록_라벨은_학생의_마지막_제출로_붙인다() throws Exception {
        submitOk(KIM, loggedProblem, CODE, normal());
        submitOk(KIM, loggedProblem, CODE, with("maxInsertChars", 390));
        submitOk(LEE, loggedProblem, CODE, with("maxInsertChars", 390));
        submitOk(LEE, loggedProblem, CODE, normal());

        list(loggedProblem)
                .andExpect(jsonPath("$.data[0].submission.suspicionLabels[*].code").value(contains("BULK_INSERT"))) // KIM
                .andExpect(jsonPath("$.data[1].submission.suspicionLabels").value(empty()));                        // LEE
    }

    @Test
    void 목록_과정_기록을_켜지_않은_과제는_라벨이_빈_배열이다() throws Exception {
        submitOk(LEE, plainProblem, CODE, null);

        list(plainProblem).andExpect(jsonPath("$.data[1].submission.suspicionLabels").value(empty()));
    }

    // ---------- 학생에게는 내려가지 않는다 ----------

    @Test
    void 학생의_제출_상세와_이력에는_activity와_라벨이_없다() throws Exception {
        long id = submitOk(LEE, loggedProblem, CODE, with("maxInsertChars", 390));

        mvc.perform(auth(get("/api/v1/submissions/me/{id}", id), LEE, Role.STUDENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.activity").doesNotExist())
                .andExpect(jsonPath("$.data.suspicionLabels").doesNotExist())
                .andExpect(jsonPath("$.data.tamperSuspected").doesNotExist());
        mvc.perform(auth(get("/api/v1/problems/{id}/submissions/me", loggedProblem), LEE, Role.STUDENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(id))
                .andExpect(jsonPath("$.data[0].activity").doesNotExist())
                .andExpect(jsonPath("$.data[0].suspicionLabels").doesNotExist());
    }

    // ---------- Swagger ----------

    @Test
    void Swagger에_지표_조회와_activity의_값_설명이_나온다() throws Exception {
        String path = "$.paths['/api/v1/professor/submissions/{submissionId}/activity'].get";

        mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath(path + ".tags[0]").value("제출"))
                .andExpect(jsonPath(path + ".summary").value("제출 과정 지표 조회"))
                .andExpect(jsonPath(path + ".responses['403']").exists())
                .andExpect(jsonPath(path + ".responses['404']").exists())
                .andExpect(jsonPath("$.components.schemas.SubmitRequest.properties.activity['$ref']")
                        .value("#/components/schemas/SubmissionActivity"))
                .andExpect(jsonPath("$.components.schemas.SubmitRequest.required").value(contains("code")))
                .andExpect(jsonPath("$.components.schemas.SubmissionActivity.properties.length()").value(8))
                .andExpect(jsonPath("$.components.schemas.SuspicionLabel.properties.code.enum")
                        .value(contains("NO_LOG", "BULK_INSERT", "LOW_EDIT", "TOO_FAST")));
    }

    // ---------- 헬퍼 ----------

    /** 라벨의 code가 순서까지 정확히 이것들인지. 하나도 주지 않으면 라벨이 없어야 한다. */
    private static ResultMatcher labelCodes(String... codes) {
        var path = jsonPath("$.data.suspicionLabels[*].code");
        return codes.length == 0 ? path.value(empty()) : path.value(contains(codes));
    }

    /** 평범하게 타이핑한 과정 기록. 10분 동안 600자를 넣고 200자를 지웠고, 한 번에 들어온 것은 12자가 최대다. 라벨이 붙지 않는다. */
    private static Map<String, Object> normal() {
        Map<String, Object> activity = new LinkedHashMap<>();
        activity.put("openedAt", "2026-12-11T14:00:12");
        activity.put("activeMs", 600_000);
        activity.put("insertedChars", 600);
        activity.put("deletedChars", 200);
        activity.put("maxInsertChars", 12);
        activity.put("pasteAttempts", 0);
        activity.put("pastedChars", 0);
        activity.put("finalCodeLength", LENGTH);
        return activity;
    }

    private static Map<String, Object> with(String key, Object value) {
        Map<String, Object> activity = normal();
        activity.put(key, value);
        return activity;
    }

    private static Map<String, Object> without(String key) {
        Map<String, Object> activity = normal();
        activity.remove(key);
        return activity;
    }

    /** activity가 null이면 그 필드를 보내지 않는다. */
    private ResultActions submit(long studentId, long problemId, String code, Object activity) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        if (activity != null) {
            body.put("activity", activity);
        }
        return mvc.perform(auth(post("/api/v1/problems/{id}/submissions", problemId), studentId, Role.STUDENT)
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)));
    }

    /** 제출하고(202) 제출 id를 돌려준다. */
    private long submitOk(long studentId, long problemId, String code, Object activity) throws Exception {
        String response = submit(studentId, problemId, code, activity)
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(response, "$.data.id")).longValue();
    }

    /** 담당 교수로 제출 과정 지표를 조회한다. */
    private ResultActions activity(long submissionId) throws Exception {
        return activity(PROFESSOR, Role.PROFESSOR, submissionId);
    }

    private ResultActions activity(long userId, Role role, long submissionId) throws Exception {
        return mvc.perform(auth(get("/api/v1/professor/submissions/{id}/activity", submissionId), userId, role));
    }

    private ResultActions list(long problemId) throws Exception {
        return mvc.perform(auth(get("/api/v1/professor/problems/{id}/submissions", problemId),
                PROFESSOR, Role.PROFESSOR));
    }

    /** 과정 기록이 저장된 제출 수. */
    private int storedActivities() {
        return jdbc.queryForObject("select count(*) from submissions where activity_active_ms is not null",
                Integer.class);
    }

    private void saveUser(long id, String role, String name, String studentNo) {
        jdbc.update("insert into users (id, role, name, student_no, email, password_hash) values (?, ?, ?, ?, ?, 'x')",
                id, role, name, studentNo, "user" + id + "@test.local");
    }

    /** 담당 교수로 케이스 2개짜리, 재제출을 허용하는 문제를 등록한다. */
    private long saveProblem(long assignmentId) throws Exception {
        String json = "{\"title\":\"합 구하기\",\"description\":\"설명\",\"inputFormat\":\"입력\","
                + "\"outputFormat\":\"출력\",\"timeLimitMs\":1000,\"memoryLimitMb\":128,"
                + "\"resubmitAllowed\":true,\"testcases\":["
                + "{\"input\":\"1\",\"expectedOutput\":\"1\",\"isPublic\":true},"
                + "{\"input\":\"2\",\"expectedOutput\":\"3\",\"isPublic\":false}]}";
        String response = mvc.perform(auth(post("/api/v1/professor/assignments/{id}/problems", assignmentId),
                        PROFESSOR, Role.PROFESSOR).contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(response, "$.data.id")).longValue();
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
                .andExpect(jsonPath("$.path").isString());
    }
}
