package com.autota.server.domain.submission;

import com.autota.server.domain.assignment.entity.Assignment;
import com.autota.server.domain.assignment.repository.AssignmentRepository;
import com.autota.server.domain.auth.jwt.JwtProvider;
import com.autota.server.domain.course.entity.Course;
import com.autota.server.domain.course.entity.Enrollment;
import com.autota.server.domain.course.repository.CourseRepository;
import com.autota.server.domain.course.repository.EnrollmentRepository;
import com.autota.server.domain.submission.entity.Submission;
import com.autota.server.domain.submission.messaging.JudgeResultListener;
import com.autota.server.domain.submission.repository.SubmissionRepository;
import com.autota.server.domain.user.entity.Role;
import com.jayway.jsonpath.JsonPath;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 교수의 제출 검토(RES-03) API 테스트. 보안 필터부터 DB까지 실제 빈으로 돈다(DB만 H2).
 * 채점 결과는 SQL로 만들지 않고 결과 리스너에 메시지를 넣어 만든다.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:professor-submission;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class ProfessorSubmissionApiTest {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final long PROFESSOR = 1L, OTHER_PROFESSOR = 2L, ADMIN = 99L;
    /** 학번순은 KIM(…01), LEE(…02), PARK(…03). id 순서와 다르게 잡았다. */
    private static final long LEE = 10L, KIM = 11L, PARK = 12L, OUTSIDER = 13L;
    private static final String ISO_SECONDS = "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}";
    private static final String CODE = "print('YES')";

    @Autowired WebApplicationContext context;
    @Autowired JwtProvider jwtProvider;
    @Autowired JdbcTemplate jdbc;
    @Autowired CourseRepository courseRepository;
    @Autowired EnrollmentRepository enrollmentRepository;
    @Autowired AssignmentRepository assignmentRepository;
    @Autowired SubmissionRepository submissionRepository;
    @Autowired JudgeResultListener listener;

    MockMvc mvc;
    Long assignmentId;
    /** 케이스 3개(공개, 비공개, 공개). */
    long problemId;

    @BeforeEach
    void setUp() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        for (String table : List.of("score_adjustments", "scores", "submission_case_results", "judge_failures", "submissions", "testcases",
                "testcase_groups", "problems", "assignments", "enrollments", "courses", "users")) {
            jdbc.update("delete from " + table);
        }
        saveUser(PROFESSOR, "PROFESSOR", "나교수", null);
        saveUser(LEE, "STUDENT", "이학생", "20230002");
        saveUser(KIM, "STUDENT", "김학생", "20230001");
        saveUser(PARK, "STUDENT", "박학생", "20230003");
        saveUser(OUTSIDER, "STUDENT", "외부인", "20230004");

        Course course = courseRepository.save(Course.create(PROFESSOR, "자료구조", "2026-2", "DS-TEST-03"));
        for (long student : new long[]{LEE, KIM, PARK}) {
            enrollmentRepository.save(Enrollment.create(course, student));
        }
        assignmentId = assignmentRepository.save(Assignment.create(course.getId(), "2주차 과제",
                LocalDateTime.parse("2099-11-21T23:59:00").atZone(SEOUL).toInstant())).getId();
        problemId = saveProblem();
    }

    // ---------- 제출 검토 목록 ----------

    @Test
    void 목록은_수강생마다_한_행을_학번순으로_돌려준다() throws Exception {
        list(PROFESSOR, Role.PROFESSOR, problemId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.code").value("COMMON-200"))
                .andExpect(jsonPath("$.data[*].studentId").value(contains((int) KIM, (int) LEE, (int) PARK)))
                .andExpect(jsonPath("$.data[*].studentName").value(contains("김학생", "이학생", "박학생")))
                .andExpect(jsonPath("$.data[*].studentNo").value(contains("20230001", "20230002", "20230003")));
    }

    @Test
    void 목록_제출하지_않은_학생은_submission이_null이다() throws Exception {
        save(LEE, problemId);

        list(PROFESSOR, Role.PROFESSOR, problemId)
                .andExpect(jsonPath("$.data[0].submission").value(nullValue()))       // KIM
                .andExpect(jsonPath("$.data[1].submission.submissionId").isNumber())  // LEE
                .andExpect(jsonPath("$.data[2].submission").value(nullValue()));      // PARK
    }

    @Test
    void 목록은_학생의_마지막_제출과_자동_점수를_돌려준다() throws Exception {
        judgeDone(save(LEE, problemId), "AC", "AC", "AC");
        long last = save(LEE, problemId);
        judgeDone(last, "AC", "AC", "WA");

        list(PROFESSOR, Role.PROFESSOR, problemId)
                .andExpect(jsonPath("$.data[1].submission.submissionId").value(last))
                .andExpect(jsonPath("$.data[1].submission.status").value("DONE"))
                .andExpect(jsonPath("$.data[1].submission.verdict").value("WA"))
                .andExpect(jsonPath("$.data[1].submission.passedCount").value(2))
                .andExpect(jsonPath("$.data[1].submission.totalCount").value(3))
                .andExpect(jsonPath("$.data[1].submission.submittedAt").value(matchesPattern(ISO_SECONDS)))
                .andExpect(jsonPath("$.data[1].submission.autoScore").value(66.67));
    }

    @Test
    void 목록_채점_전_제출은_판정과_통과_수와_점수가_null이다() throws Exception {
        save(LEE, problemId);

        list(PROFESSOR, Role.PROFESSOR, problemId)
                .andExpect(jsonPath("$.data[1].submission.status").value("PENDING"))
                .andExpect(jsonPath("$.data[1].submission.verdict").value(nullValue()))
                .andExpect(jsonPath("$.data[1].submission.passedCount").value(nullValue()))
                .andExpect(jsonPath("$.data[1].submission.totalCount").value(3))
                .andExpect(jsonPath("$.data[1].submission.autoScore").value(nullValue()));
    }

    @Test
    void 목록에는_다른_문제의_제출이_섞이지_않는다() throws Exception {
        save(LEE, saveProblem());

        list(PROFESSOR, Role.PROFESSOR, problemId)
                .andExpect(jsonPath("$.data", hasSize(3)))
                .andExpect(jsonPath("$.data[1].submission").value(nullValue()));
    }

    @Test
    void 목록에_마지막_제출의_변조_의심이_나온다() throws Exception {
        long id = save(LEE, problemId);
        jdbc.update("update submissions set tamper_suspected = true where id = ?", id);

        list(PROFESSOR, Role.PROFESSOR, problemId)
                .andExpect(jsonPath("$.data[1].submission.tamperSuspected").value(true));
    }

    @Test
    void 목록의_의심_라벨은_빈_배열이고_변조_의심은_null이다() throws Exception {
        save(LEE, problemId);

        list(PROFESSOR, Role.PROFESSOR, problemId)
                .andExpect(jsonPath("$.data[1].submission.suspicionLabels").value(empty()))
                .andExpect(jsonPath("$.data[1].submission.tamperSuspected").value(nullValue()))
                .andExpect(jsonPath("$.data[1].submission.tamperSuspected").hasJsonPath());
    }

    @Test
    void 목록_다른_교수의_수업이면_COURSE_004() throws Exception {
        expectError(list(OTHER_PROFESSOR, Role.PROFESSOR, problemId), 403, "COURSE-004");
    }

    @Test
    void 목록_없는_문제는_PROBLEM_001() throws Exception {
        expectError(list(PROFESSOR, Role.PROFESSOR, 999_999L), 404, "PROBLEM-001");
    }

    @Test
    void 목록_교수가_아니면_COMMON_403() throws Exception {
        expectError(list(LEE, Role.STUDENT, problemId), 403, "COMMON-403");
        expectError(list(ADMIN, Role.ADMIN, problemId), 403, "COMMON-403");
    }

    // ---------- 제출 상세(교수) ----------

    @Test
    void 상세는_학생_정보와_코드와_채점_요약과_자동_점수를_돌려준다() throws Exception {
        long id = save(LEE, problemId);
        judgeDone(id, "AC", "AC", "WA");

        detail(PROFESSOR, Role.PROFESSOR, id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("COMMON-200"))
                .andExpect(jsonPath("$.data.id").value(id))
                .andExpect(jsonPath("$.data.problemId").value(problemId))
                .andExpect(jsonPath("$.data.studentId").value(LEE))
                .andExpect(jsonPath("$.data.studentName").value("이학생"))
                .andExpect(jsonPath("$.data.studentNo").value("20230002"))
                .andExpect(jsonPath("$.data.status").value("DONE"))
                .andExpect(jsonPath("$.data.verdict").value("WA"))
                .andExpect(jsonPath("$.data.code").value(CODE))
                .andExpect(jsonPath("$.data.submittedAt").value(matchesPattern(ISO_SECONDS)))
                .andExpect(jsonPath("$.data.judgedAt").value("2026-11-20T15:08:04"))   // 메시지의 UTC 시각을 한국 시간으로
                .andExpect(jsonPath("$.data.executionTimeMs").value(23))
                .andExpect(jsonPath("$.data.memoryKb").value(14503))
                .andExpect(jsonPath("$.data.autoScore").value(66.67));
    }

    @Test
    void 상세는_마감_전에도_비공개_케이스까지_모든_케이스_결과를_돌려준다() throws Exception {
        long id = save(LEE, problemId);
        judgeDone(id, "AC", "AC", "WA");

        detail(PROFESSOR, Role.PROFESSOR, id)
                .andExpect(jsonPath("$.data.testcases[*].no").value(contains(1, 2, 3)))
                .andExpect(jsonPath("$.data.testcases[*].isPublic").value(contains(true, false, true)))
                .andExpect(jsonPath("$.data.testcases[*].verdict").value(contains("AC", "AC", "WA")))
                .andExpect(jsonPath("$.data.testcases[1].timeMs").value(22))
                .andExpect(jsonPath("$.data.testcases[1].input").value(")("))
                .andExpect(jsonPath("$.data.testcases[1].expectedOutput").value("NO"))
                .andExpect(jsonPath("$.data.testcases[1].actualOutput").value("out2"));
    }

    @Test
    void 상세_채점_전이면_결과_필드는_null이고_testcases는_빈_배열이다() throws Exception {
        long id = save(LEE, problemId);

        detail(PROFESSOR, Role.PROFESSOR, id)
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andExpect(jsonPath("$.data.verdict").value(nullValue()))
                .andExpect(jsonPath("$.data.judgedAt").value(nullValue()))
                .andExpect(jsonPath("$.data.executionTimeMs").value(nullValue()))
                .andExpect(jsonPath("$.data.memoryKb").value(nullValue()))
                .andExpect(jsonPath("$.data.autoScore").value(nullValue()))
                .andExpect(jsonPath("$.data.testcases").value(empty()));
    }

    @Test
    void 상세_다른_교수의_수업에_낸_제출은_COURSE_004() throws Exception {
        expectError(detail(OTHER_PROFESSOR, Role.PROFESSOR, save(LEE, problemId)), 403, "COURSE-004");
    }

    @Test
    void 상세_없는_제출은_SUBMISSION_001() throws Exception {
        expectError(detail(PROFESSOR, Role.PROFESSOR, 999_999L), 404, "SUBMISSION-001");
    }

    @Test
    void 상세_교수가_아니면_COMMON_403() throws Exception {
        long id = save(LEE, problemId);

        expectError(detail(LEE, Role.STUDENT, id), 403, "COMMON-403");
        expectError(detail(ADMIN, Role.ADMIN, id), 403, "COMMON-403");
    }

    // ---------- 점수 조정 ----------

    @Test
    void 조정하면_최종_점수가_생기고_자동_점수는_그대로다() throws Exception {
        long id = judgedAndClosed(LEE);

        adjust(PROFESSOR, Role.PROFESSOR, id, body("80.5", "부분 점수 인정"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.code").value("COMMON-200"))
                .andExpect(jsonPath("$.data.submissionId").value(id))
                .andExpect(jsonPath("$.data.autoScore").value(66.67))
                .andExpect(jsonPath("$.data.finalScore").value(80.5));
    }

    @Test
    void 조정_전에는_목록과_상세의_finalScore가_null이다() throws Exception {
        long id = judgedAndClosed(LEE);

        list(PROFESSOR, Role.PROFESSOR, problemId)
                .andExpect(jsonPath("$.data[1].submission.autoScore").value(66.67))
                .andExpect(jsonPath("$.data[1].submission.finalScore").value(nullValue()))
                .andExpect(jsonPath("$.data[1].submission.finalScore").hasJsonPath());
        detail(PROFESSOR, Role.PROFESSOR, id)
                .andExpect(jsonPath("$.data.finalScore").value(nullValue()))
                .andExpect(jsonPath("$.data.finalScore").hasJsonPath())
                .andExpect(jsonPath("$.data.adjustments").value(empty()));
    }

    @Test
    void 조정한_점수는_목록과_상세에_finalScore로_나온다() throws Exception {
        long id = judgedAndClosed(LEE);
        adjust(PROFESSOR, Role.PROFESSOR, id, body("80.5", "부분 점수 인정")).andExpect(status().isOk());

        list(PROFESSOR, Role.PROFESSOR, problemId)
                .andExpect(jsonPath("$.data[1].submission.autoScore").value(66.67))
                .andExpect(jsonPath("$.data[1].submission.finalScore").value(80.5));
        detail(PROFESSOR, Role.PROFESSOR, id)
                .andExpect(jsonPath("$.data.autoScore").value(66.67))
                .andExpect(jsonPath("$.data.finalScore").value(80.5));
    }

    @Test
    void 조정_이력은_상세에_최신순으로_쌓인다() throws Exception {
        long id = judgedAndClosed(LEE);
        adjust(PROFESSOR, Role.PROFESSOR, id, body("80.5", "부분 점수 인정")).andExpect(status().isOk());
        adjust(PROFESSOR, Role.PROFESSOR, id, body("90", "재검토")).andExpect(status().isOk());

        detail(PROFESSOR, Role.PROFESSOR, id)
                .andExpect(jsonPath("$.data.finalScore").value(90.0))
                .andExpect(jsonPath("$.data.adjustments", hasSize(2)))
                .andExpect(jsonPath("$.data.adjustments[0].beforeScore").value(80.5))
                .andExpect(jsonPath("$.data.adjustments[0].afterScore").value(90.0))
                .andExpect(jsonPath("$.data.adjustments[0].reason").value("재검토"))
                .andExpect(jsonPath("$.data.adjustments[0].adjustedAt").value(matchesPattern(ISO_SECONDS)))
                .andExpect(jsonPath("$.data.adjustments[1].beforeScore").value(66.67))   // 첫 조정 전은 자동 점수
                .andExpect(jsonPath("$.data.adjustments[1].afterScore").value(80.5))
                .andExpect(jsonPath("$.data.adjustments[1].reason").value("부분 점수 인정"));
    }

    @Test
    void 조정_이력에는_조정한_교수가_남는다() throws Exception {
        long id = judgedAndClosed(LEE);

        adjust(PROFESSOR, Role.PROFESSOR, id, body("80.5", "부분 점수 인정")).andExpect(status().isOk());

        assertEquals(PROFESSOR, jdbc.queryForObject("select adjusted_by from score_adjustments", Long.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "100", "99.99"})
    void 조정_점수는_0점부터_100점까지_소수_둘째_자리까지_받는다(String score) throws Exception {
        long id = judgedAndClosed(LEE);

        adjust(PROFESSOR, Role.PROFESSOR, id, body(score, "사유"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.finalScore").value(Double.parseDouble(score)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{\"reason\":\"사유\"}                        | score",    // 점수 없음
            "{\"score\":null,\"reason\":\"사유\"}         | score",
            "{\"score\":-0.01,\"reason\":\"사유\"}        | score",
            "{\"score\":100.01,\"reason\":\"사유\"}       | score",
            "{\"score\":80.555,\"reason\":\"사유\"}       | score",    // 소수 셋째 자리
            "{\"score\":80}                               | reason",   // 사유 없음
            "{\"score\":80,\"reason\":\"   \"}            | reason"    // 공백뿐인 사유
    })
    void 조정_요청이_틀리면_COMMON_400이고_errors에_필드가_있다(String json, String field) throws Exception {
        long id = judgedAndClosed(LEE);

        expectError(adjust(PROFESSOR, Role.PROFESSOR, id, json), 400, "COMMON-400")
                .andExpect(jsonPath("$.errors[*].field").value(hasItem(field)));
        assertEquals(0, count("score_adjustments"));
    }

    @Test
    void 조정_사유는_500자까지_받는다() throws Exception {
        long id = judgedAndClosed(LEE);

        expectError(adjust(PROFESSOR, Role.PROFESSOR, id, body("80", "가".repeat(501))), 400, "COMMON-400")
                .andExpect(jsonPath("$.errors[*].field").value(hasItem("reason")));
        adjust(PROFESSOR, Role.PROFESSOR, id, body("80", "가".repeat(500))).andExpect(status().isOk());
    }

    @Test
    void 조정은_마감_전에는_COMMON_400이고_마감_뒤에는_받는다() throws Exception {
        long id = save(LEE, problemId);
        judgeDone(id, "AC", "AC", "WA");

        expectError(adjust(PROFESSOR, Role.PROFESSOR, id, body("80", "사유")), 400, "COMMON-400");
        assertEquals(0, count("score_adjustments"));

        closeAssignment();
        adjust(PROFESSOR, Role.PROFESSOR, id, body("80", "사유")).andExpect(status().isOk());
    }

    @Test
    void 조정은_채점이_끝나기_전에는_COMMON_400이고_끝난_뒤에는_받는다() throws Exception {
        long id = save(LEE, problemId);
        closeAssignment();

        expectError(adjust(PROFESSOR, Role.PROFESSOR, id, body("80", "사유")), 400, "COMMON-400");

        judgeDone(id, "AC", "AC", "WA");
        adjust(PROFESSOR, Role.PROFESSOR, id, body("80", "사유")).andExpect(status().isOk());
    }

    @Test
    void 조정은_FAILED_제출에는_COMMON_400이고_결과가_뒤늦게_오면_받는다() throws Exception {
        long id = save(LEE, problemId);
        closeAssignment();
        judgeFailed(id);

        expectError(adjust(PROFESSOR, Role.PROFESSOR, id, body("80", "사유")), 400, "COMMON-400");

        judgeDone(id, "AC", "AC", "WA");
        adjust(PROFESSOR, Role.PROFESSOR, id, body("80", "사유")).andExpect(status().isOk());
    }

    @Test
    void 조정은_점수_행이_없는_DONE_제출에는_COMMON_400() throws Exception {
        // 채점 결과를 거치지 않고 DB에서 직접 DONE으로 바꾼 행에는 점수 행이 없다.
        long id = save(LEE, problemId);
        jdbc.update("update submissions set status = 'DONE' where id = ?", id);
        closeAssignment();

        expectError(adjust(PROFESSOR, Role.PROFESSOR, id, body("80", "사유")), 400, "COMMON-400");
    }

    @Test
    void 조정_다른_교수의_수업에_낸_제출은_COURSE_004() throws Exception {
        long id = judgedAndClosed(LEE);

        expectError(adjust(OTHER_PROFESSOR, Role.PROFESSOR, id, body("80", "사유")), 403, "COURSE-004");
        assertEquals(0, count("score_adjustments"));
    }

    @Test
    void 조정_없는_제출은_SUBMISSION_001() throws Exception {
        expectError(adjust(PROFESSOR, Role.PROFESSOR, 999_999L, body("80", "사유")), 404, "SUBMISSION-001");
    }

    @Test
    void 조정_교수가_아니면_COMMON_403() throws Exception {
        long id = judgedAndClosed(LEE);

        expectError(adjust(LEE, Role.STUDENT, id, body("100", "사유")), 403, "COMMON-403");
        expectError(adjust(ADMIN, Role.ADMIN, id, body("100", "사유")), 403, "COMMON-403");
        assertEquals(0, count("score_adjustments"));
    }

    // ---------- 공통 ----------

    @Test
    void 토큰이_없으면_COMMON_401() throws Exception {
        expectError(mvc.perform(get("/api/v1/professor/problems/{id}/submissions", problemId)), 401, "COMMON-401");
        expectError(mvc.perform(get("/api/v1/professor/submissions/{id}", 1)), 401, "COMMON-401");
        expectError(mvc.perform(patch("/api/v1/professor/submissions/{id}/score", 1)
                .contentType(MediaType.APPLICATION_JSON).content(body("80", "사유"))), 401, "COMMON-401");
    }

    @Test
    void Swagger에_제출_검토와_점수_조정이_설명과_에러_코드와_함께_나온다() throws Exception {
        String list = "$.paths['/api/v1/professor/problems/{problemId}/submissions'].get";
        String detail = "$.paths['/api/v1/professor/submissions/{submissionId}'].get";
        String adjust = "$.paths['/api/v1/professor/submissions/{submissionId}/score'].patch";

        mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath(list + ".tags[0]").value("제출"))
                .andExpect(jsonPath(list + ".summary").value("제출 검토 목록"))
                .andExpect(jsonPath(list + ".responses['404']").exists())
                .andExpect(jsonPath(list + ".responses['403']").exists())
                .andExpect(jsonPath(detail + ".tags[0]").value("제출"))
                .andExpect(jsonPath(detail + ".summary").value("제출 상세(교수)"))
                .andExpect(jsonPath(detail + ".responses['404']").exists())
                .andExpect(jsonPath(adjust + ".tags[0]").value("제출"))
                .andExpect(jsonPath(adjust + ".summary").value("점수 조정"))
                .andExpect(jsonPath(adjust + ".responses['400']").exists())
                .andExpect(jsonPath(adjust + ".responses['404']").exists());
    }

    // ---------- 헬퍼 ----------

    private ResultActions list(long userId, Role role, long problemId) throws Exception {
        return mvc.perform(auth(get("/api/v1/professor/problems/{id}/submissions", problemId), userId, role));
    }

    private ResultActions detail(long userId, Role role, long submissionId) throws Exception {
        return mvc.perform(auth(get("/api/v1/professor/submissions/{id}", submissionId), userId, role));
    }

    private ResultActions adjust(long userId, Role role, long submissionId, String json) throws Exception {
        return mvc.perform(auth(patch("/api/v1/professor/submissions/{id}/score", submissionId), userId, role)
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private static String body(String score, String reason) {
        return "{\"score\":" + score + ",\"reason\":\"" + reason + "\"}";
    }

    /** 3개 중 2개를 통과한(66.67점) 제출을 만들고 과제를 마감한다. 조정할 수 있는 상태다. */
    private long judgedAndClosed(long studentId) throws Exception {
        long id = save(studentId, problemId);
        judgeDone(id, "AC", "AC", "WA");
        closeAssignment();
        return id;
    }

    /** 과제 마감을 과거로 옮긴다. */
    private void closeAssignment() {
        jdbc.update("update assignments set due_at = ? where id = ?",
                OffsetDateTime.ofInstant(Instant.now().minusSeconds(3600), ZoneOffset.UTC), assignmentId);
    }

    private int count(String table) {
        return jdbc.queryForObject("select count(*) from " + table, Integer.class);
    }

    /** 워커가 마지막 시도까지 실패한 것처럼 FAILED 결과를 넣는다. */
    private void judgeFailed(long submissionId) throws Exception {
        result("{\"submissionId\":" + submissionId + ",\"status\":\"FAILED\",\"attempt\":4,\"workerId\":\"w\","
                + "\"judgedAt\":\"2026-11-20T06:08:04Z\",\"error\":{\"code\":\"INTERNAL\",\"message\":\"boom\"}}");
    }

    private void result(String json) throws Exception {
        MessageProperties props = new MessageProperties();
        props.setType("JudgeResult");
        listener.onResult(new Message(json.getBytes(StandardCharsets.UTF_8), props), mock(Channel.class));
    }

    private void saveUser(long id, String role, String name, String studentNo) {
        jdbc.update("insert into users (id, role, name, student_no, email, password_hash) values (?, ?, ?, ?, ?, 'x')",
                id, role, name, studentNo, "user" + id + "@test.local");
    }

    /** 담당 교수로 케이스 3개(공개, 비공개, 공개)짜리 문제를 등록한다. */
    private long saveProblem() throws Exception {
        String json = "{\"title\":\"괄호 문자열 검사\",\"description\":\"설명\",\"inputFormat\":\"입력\","
                + "\"outputFormat\":\"출력\",\"timeLimitMs\":1000,\"memoryLimitMb\":128,"
                + "\"resubmitAllowed\":true,\"testcases\":["
                + "{\"input\":\"()\",\"expectedOutput\":\"YES\",\"isPublic\":true},"
                + "{\"input\":\")(\",\"expectedOutput\":\"NO\",\"isPublic\":false},"
                + "{\"input\":\"(())\",\"expectedOutput\":\"YES\",\"isPublic\":true}]}";
        String response = mvc.perform(auth(post("/api/v1/professor/assignments/{id}/problems", assignmentId),
                        PROFESSOR, Role.PROFESSOR).contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(response, "$.data.id")).longValue();
    }

    /** PENDING 제출을 저장한다. */
    private long save(long studentId, long problemId) {
        return submissionRepository.save(Submission.create(problemId, studentId, CODE)).getId();
    }

    /**
     * 워커가 보낸 것처럼 채점 결과를 넣는다. 케이스 순서대로 판정을 주고,
     * 시간은 21·22·23ms, 메모리는 14501·14502·14503KB, 출력은 out1·out2·out3이다.
     */
    private void judgeDone(long submissionId, String... verdicts) throws Exception {
        StringBuilder cases = new StringBuilder();
        String verdict = "AC";
        for (int i = 0; i < verdicts.length; i++) {
            int no = i + 1;
            cases.append(i == 0 ? "" : ",").append("{\"no\":").append(no).append(",\"verdict\":\"").append(verdicts[i])
                    .append("\",\"cpuTimeMs\":").append(20 + no).append(",\"memoryKb\":").append(14500 + no)
                    .append(",\"actualOutput\":\"out").append(no).append("\"}");
            if (verdict.equals("AC")) {
                verdict = verdicts[i];   // 처음 실패한 케이스의 판정
            }
        }
        result("{\"submissionId\":" + submissionId + ",\"status\":\"DONE\",\"attempt\":1,\"workerId\":\"w\","
                + "\"judgedAt\":\"2026-11-20T06:08:04Z\",\"verdict\":\"" + verdict + "\",\"cases\":[" + cases + "]}");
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
