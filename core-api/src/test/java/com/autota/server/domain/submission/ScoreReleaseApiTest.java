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
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.mock;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 점수 공개(RES-05)와 학생 응답의 점수 테스트. 보안 필터부터 DB까지 실제 빈으로 돈다(DB만 H2).
 * 채점 결과는 SQL로 만들지 않고 결과 리스너에 메시지를 넣어 만든다.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:score-release;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class ScoreReleaseApiTest {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final long PROFESSOR = 1L, OTHER_PROFESSOR = 2L, ADMIN = 99L, LEE = 10L;
    private static final String ISO_SECONDS = "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}";
    private static final String NOW = "{}";

    @Autowired WebApplicationContext context;
    @Autowired JwtProvider jwtProvider;
    @Autowired JdbcTemplate jdbc;
    @Autowired CourseRepository courseRepository;
    @Autowired EnrollmentRepository enrollmentRepository;
    @Autowired AssignmentRepository assignmentRepository;
    @Autowired SubmissionRepository submissionRepository;
    @Autowired JudgeResultListener listener;

    MockMvc mvc;
    Long courseId;
    /** 마감은 2099-11-21 23:59. 마감 뒤 동작은 closeAssignment()로 마감을 과거로 옮겨 본다. */
    Long assignmentId;
    /** 케이스 3개. */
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

        Course course = courseRepository.save(Course.create(PROFESSOR, "자료구조", "2026-2", "DS-TEST-06"));
        courseId = course.getId();
        enrollmentRepository.save(Enrollment.create(course, LEE));
        assignmentId = assignmentRepository.save(Assignment.create(courseId, "2주차 과제",
                LocalDateTime.parse("2099-11-21T23:59:00").atZone(SEOUL).toInstant())).getId();
        problemId = saveProblem();
    }

    // ---------- 점수 공개 ----------

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"releaseAt\":null}"})
    void 마감_뒤에_releaseAt_없이_부르면_바로_공개된다(String json) throws Exception {
        closeAssignment();

        release(PROFESSOR, Role.PROFESSOR, assignmentId, json)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("COMMON-200"))
                .andExpect(jsonPath("$.data.assignmentId").value(assignmentId))
                .andExpect(jsonPath("$.data.scoreReleaseAt").value(matchesPattern(ISO_SECONDS)));

        assignments(LEE, Role.STUDENT).andExpect(jsonPath("$.data[0].scoreReleased").value(true));
    }

    @Test
    void 본문이_없어도_바로_공개된다() throws Exception {
        closeAssignment();

        mvc.perform(auth(post("/api/v1/professor/assignments/{id}/release", assignmentId),
                        PROFESSOR, Role.PROFESSOR))
                .andExpect(status().isOk());

        assignments(LEE, Role.STUDENT).andExpect(jsonPath("$.data[0].scoreReleased").value(true));
    }

    @Test
    void 마감_뒤의_시각으로_예약하면_그_시각_전에는_공개되지_않는다() throws Exception {
        release(PROFESSOR, Role.PROFESSOR, assignmentId, "{\"releaseAt\":\"2099-12-01T09:00:00\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.scoreReleaseAt").value("2099-12-01T09:00:00"));

        assignments(LEE, Role.STUDENT)
                .andExpect(jsonPath("$.data[0].scoreReleaseAt").value("2099-12-01T09:00:00"))
                .andExpect(jsonPath("$.data[0].scoreReleased").value(false));
    }

    @Test
    void 예약한_시각이_지나면_공개된다() throws Exception {
        long id = judgedAndClosed();
        release(PROFESSOR, Role.PROFESSOR, assignmentId, "{\"releaseAt\":\"2099-12-01T09:00:00\"}");
        mySubmission(id).andExpect(jsonPath("$.data.score").value(nullValue()));

        jdbc.update("update assignments set score_release_at = ? where id = ?",
                OffsetDateTime.ofInstant(Instant.now().minusSeconds(60), ZoneOffset.UTC), assignmentId);

        mySubmission(id)
                .andExpect(jsonPath("$.data.scoreReleased").value(true))
                .andExpect(jsonPath("$.data.score").value(66.67));
    }

    @Test
    void 공개_전에는_예약_시각을_바꿀_수_있다() throws Exception {
        release(PROFESSOR, Role.PROFESSOR, assignmentId, "{\"releaseAt\":\"2099-12-01T09:00:00\"}");

        release(PROFESSOR, Role.PROFESSOR, assignmentId, "{\"releaseAt\":\"2099-12-02T09:00:00\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.scoreReleaseAt").value("2099-12-02T09:00:00"));
    }

    @Test
    void 이미_공개한_뒤에는_COMMON_400() throws Exception {
        closeAssignment();
        release(PROFESSOR, Role.PROFESSOR, assignmentId, NOW).andExpect(status().isOk());

        expectError(release(PROFESSOR, Role.PROFESSOR, assignmentId, NOW), 400, "COMMON-400");
        expectError(release(PROFESSOR, Role.PROFESSOR, assignmentId, "{\"releaseAt\":\"2099-12-01T09:00:00\"}"),
                400, "COMMON-400");
    }

    @Test
    void 마감_전에는_바로_공개할_수_없다() throws Exception {
        expectError(release(PROFESSOR, Role.PROFESSOR, assignmentId, NOW), 400, "COMMON-400");
    }

    @ParameterizedTest
    @ValueSource(strings = {"2099-11-21T23:59:00", "2099-11-01T09:00:00"})   // 마감과 같은 시각, 마감 전
    void 예약_시각이_마감_뒤가_아니면_COMMON_400(String releaseAt) throws Exception {
        expectError(release(PROFESSOR, Role.PROFESSOR, assignmentId, "{\"releaseAt\":\"" + releaseAt + "\"}"),
                400, "COMMON-400");
    }

    @Test
    void 마감_뒤라도_지난_시각으로_예약하면_COMMON_400이고_공개되지_않는다() throws Exception {
        closeAssignment();
        String past = LocalDateTime.now(SEOUL).minusMinutes(1).withNano(0).toString();

        expectError(release(PROFESSOR, Role.PROFESSOR, assignmentId, "{\"releaseAt\":\"" + past + "\"}"),
                400, "COMMON-400");
        assignments(LEE, Role.STUDENT).andExpect(jsonPath("$.data[0].scoreReleased").value(false));
    }

    @Test
    void 모르는_키가_있으면_COMMON_400이고_공개되지_않는다() throws Exception {
        closeAssignment();

        expectError(release(PROFESSOR, Role.PROFESSOR, assignmentId, "{\"releasAt\":\"2099-12-01T09:00:00\"}"),
                400, "COMMON-400");
        assignments(LEE, Role.STUDENT).andExpect(jsonPath("$.data[0].scoreReleased").value(false));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"releaseAt\":\"2099-12-01\"}","{\"releaseAt\":\"2099-02-30T09:00:00\"}",
            "{\"releaseAt\":\"2099-12-01T09:00:00Z\"}", "{\"releaseAt\":1}"})
    void 예약_시각_형식이_틀리면_COMMON_400(String json) throws Exception {
        expectError(release(PROFESSOR, Role.PROFESSOR, assignmentId, json), 400, "COMMON-400");
    }

    @Test
    void 공개_다른_교수의_수업이면_COURSE_004() throws Exception {
        expectError(release(OTHER_PROFESSOR, Role.PROFESSOR, assignmentId, NOW), 403, "COURSE-004");
    }

    @Test
    void 공개_없는_과제는_ASSIGNMENT_001() throws Exception {
        expectError(release(PROFESSOR, Role.PROFESSOR, 999_999L, NOW), 404, "ASSIGNMENT-001");
    }

    @Test
    void 공개_교수가_아니면_COMMON_403() throws Exception {
        expectError(release(LEE, Role.STUDENT, assignmentId, NOW), 403, "COMMON-403");
        expectError(release(ADMIN, Role.ADMIN, assignmentId, NOW), 403, "COMMON-403");
    }

    @Test
    void 공개_토큰이_없으면_COMMON_401() throws Exception {
        expectError(mvc.perform(post("/api/v1/professor/assignments/{id}/release", assignmentId)
                .contentType(MediaType.APPLICATION_JSON).content(NOW)), 401, "COMMON-401");
    }

    // ---------- 학생 응답의 점수 ----------

    @Test
    void 공개_전에는_학생_응답의_점수가_모두_null이다() throws Exception {
        long id = judgedAndClosed();

        assignments(LEE, Role.STUDENT)
                .andExpect(jsonPath("$.data[0].scoreReleaseAt").value(nullValue()))
                .andExpect(jsonPath("$.data[0].scoreReleaseAt").hasJsonPath())
                .andExpect(jsonPath("$.data[0].scoreReleased").value(false))
                .andExpect(jsonPath("$.data[0].problems[0].mySubmission.submissionId").value(id))
                .andExpect(jsonPath("$.data[0].problems[0].mySubmission.score").value(nullValue()))
                .andExpect(jsonPath("$.data[0].problems[0].mySubmission.score").hasJsonPath());
        mySubmissions()
                .andExpect(jsonPath("$.data[0].score").value(nullValue()))
                .andExpect(jsonPath("$.data[0].score").hasJsonPath());
        mySubmission(id)
                .andExpect(jsonPath("$.data.scoreReleased").value(false))
                .andExpect(jsonPath("$.data.score").value(nullValue()))
                .andExpect(jsonPath("$.data.score").hasJsonPath());
    }

    @Test
    void 공개_뒤에는_조정하지_않은_제출의_자동_점수가_나온다() throws Exception {
        long id = judgedAndClosed();
        release(PROFESSOR, Role.PROFESSOR, assignmentId, NOW);

        assignments(LEE, Role.STUDENT)
                .andExpect(jsonPath("$.data[0].scoreReleaseAt").value(matchesPattern(ISO_SECONDS)))
                .andExpect(jsonPath("$.data[0].scoreReleased").value(true))
                .andExpect(jsonPath("$.data[0].problems[0].mySubmission.score").value(66.67));
        mySubmissions().andExpect(jsonPath("$.data[0].score").value(66.67));
        mySubmission(id)
                .andExpect(jsonPath("$.data.scoreReleased").value(true))
                .andExpect(jsonPath("$.data.score").value(66.67));
    }

    @Test
    void 공개_뒤에는_조정한_점수가_나오고_공개_뒤의_조정도_바로_반영된다() throws Exception {
        long id = judgedAndClosed();
        adjust(id, "80.5");
        release(PROFESSOR, Role.PROFESSOR, assignmentId, NOW);

        assignments(LEE, Role.STUDENT).andExpect(jsonPath("$.data[0].problems[0].mySubmission.score").value(80.5));
        mySubmissions().andExpect(jsonPath("$.data[0].score").value(80.5));
        mySubmission(id).andExpect(jsonPath("$.data.score").value(80.5));

        adjust(id, "90");

        mySubmission(id).andExpect(jsonPath("$.data.score").value(90.0));
    }

    @Test
    void 이력은_제출마다_자기_점수를_돌려준다() throws Exception {
        long first = save(LEE, problemId);
        judgeDone(first, "AC", "AC", "AC");
        judgedAndClosed();
        release(PROFESSOR, Role.PROFESSOR, assignmentId, NOW);

        // 최신순: 마지막 제출(66.67), 첫 제출(100)
        mySubmissions().andExpect(jsonPath("$.data[*].score").value(contains(66.67, 100.0)));
        mySubmission(first).andExpect(jsonPath("$.data.score").value(100.0));
    }

    @Test
    void 공개_뒤에도_채점이_끝나지_않은_제출의_점수는_null이다() throws Exception {
        long id = save(LEE, problemId);   // PENDING
        closeAssignment();
        release(PROFESSOR, Role.PROFESSOR, assignmentId, NOW);

        assignments(LEE, Role.STUDENT)
                .andExpect(jsonPath("$.data[0].problems[0].mySubmission.score").value(nullValue()));
        mySubmissions().andExpect(jsonPath("$.data[0].score").value(nullValue()));
        mySubmission(id)
                .andExpect(jsonPath("$.data.scoreReleased").value(true))
                .andExpect(jsonPath("$.data.score").value(nullValue()));
    }

    @Test
    void 과제마다_공개_여부를_따로_본다() throws Exception {
        long id = judgedAndClosed();
        // 마감이 더 늦어 목록의 두 번째로 나오는, 공개하지 않은 과제
        Long other = assignmentRepository.save(Assignment.create(courseId, "3주차 과제",
                LocalDateTime.parse("2099-12-21T23:59:00").atZone(SEOUL).toInstant())).getId();
        long otherProblem = saveProblem(other);
        long otherSubmission = save(LEE, otherProblem);
        judgeDone(otherSubmission, "AC", "AC", "AC");
        release(PROFESSOR, Role.PROFESSOR, assignmentId, NOW);

        assignments(LEE, Role.STUDENT)
                .andExpect(jsonPath("$.data[0].problems[0].mySubmission.score").value(66.67))
                .andExpect(jsonPath("$.data[1].scoreReleased").value(false))
                .andExpect(jsonPath("$.data[1].problems[0].mySubmission.score").value(nullValue()));
        mySubmission(id).andExpect(jsonPath("$.data.score").value(66.67));
        mySubmission(otherSubmission).andExpect(jsonPath("$.data.score").value(nullValue()));
    }

    @Test
    void 교수의_과제_목록에도_공개_시각과_공개_여부가_나온다() throws Exception {
        assignments(PROFESSOR, Role.PROFESSOR)
                .andExpect(jsonPath("$.data[0].scoreReleaseAt").value(nullValue()))
                .andExpect(jsonPath("$.data[0].scoreReleased").value(false));

        release(PROFESSOR, Role.PROFESSOR, assignmentId, "{\"releaseAt\":\"2099-12-01T09:00:00\"}");

        assignments(PROFESSOR, Role.PROFESSOR)
                .andExpect(jsonPath("$.data[0].scoreReleaseAt").value("2099-12-01T09:00:00"))
                .andExpect(jsonPath("$.data[0].scoreReleased").value(false));
    }

    @Test
    void Swagger에_점수_공개가_설명과_에러_코드와_함께_나온다() throws Exception {
        String release = "$.paths['/api/v1/professor/assignments/{assignmentId}/release'].post";

        mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath(release + ".tags[0]").value("과제"))
                .andExpect(jsonPath(release + ".summary").value("점수 공개"))
                .andExpect(jsonPath(release + ".responses['400']").exists())
                .andExpect(jsonPath(release + ".responses['403']").exists())
                .andExpect(jsonPath(release + ".responses['404']").exists());
    }

    // ---------- 헬퍼 ----------

    private ResultActions release(long userId, Role role, long assignmentId, String json) throws Exception {
        return mvc.perform(auth(post("/api/v1/professor/assignments/{id}/release", assignmentId), userId, role)
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private ResultActions assignments(long userId, Role role) throws Exception {
        return mvc.perform(auth(get("/api/v1/courses/{id}/assignments", courseId), userId, role));
    }

    private ResultActions mySubmissions() throws Exception {
        return mvc.perform(auth(get("/api/v1/problems/{id}/submissions/me", problemId), LEE, Role.STUDENT));
    }

    private ResultActions mySubmission(long submissionId) throws Exception {
        return mvc.perform(auth(get("/api/v1/submissions/me/{id}", submissionId), LEE, Role.STUDENT));
    }

    private void adjust(long submissionId, String score) throws Exception {
        mvc.perform(auth(patch("/api/v1/professor/submissions/{id}/score", submissionId), PROFESSOR, Role.PROFESSOR)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"score\":" + score + ",\"reason\":\"부분 점수\"}"))
                .andExpect(status().isOk());
    }

    /** 3개 중 2개를 통과한(66.67점) 제출을 만들고 과제를 마감한다. */
    private long judgedAndClosed() throws Exception {
        long id = save(LEE, problemId);
        judgeDone(id, "AC", "AC", "WA");
        closeAssignment();
        return id;
    }

    /** 과제 마감을 과거로 옮긴다. */
    private void closeAssignment() {
        jdbc.update("update assignments set due_at = ? where id = ?",
                OffsetDateTime.ofInstant(Instant.now().minusSeconds(3600), ZoneOffset.UTC), assignmentId);
    }

    private void saveUser(long id, String role, String name, String studentNo) {
        jdbc.update("insert into users (id, role, name, student_no, email, password_hash) values (?, ?, ?, ?, ?, 'x')",
                id, role, name, studentNo, "user" + id + "@test.local");
    }

    private long saveProblem() throws Exception {
        return saveProblem(assignmentId);
    }

    /** 담당 교수로 케이스 3개(공개, 비공개, 공개)짜리 문제를 등록한다. */
    private long saveProblem(long assignmentId) throws Exception {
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
        return submissionRepository.save(Submission.create(problemId, studentId, "print('YES')")).getId();
    }

    /** 워커가 보낸 것처럼 채점 결과를 넣는다. 케이스 순서대로 판정을 준다. */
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
        MessageProperties props = new MessageProperties();
        props.setType("JudgeResult");
        String json = "{\"submissionId\":" + submissionId + ",\"status\":\"DONE\",\"attempt\":1,\"workerId\":\"w\","
                + "\"judgedAt\":\"2026-11-20T06:08:04Z\",\"verdict\":\"" + verdict + "\",\"cases\":[" + cases + "]}";
        listener.onResult(new Message(json.getBytes(StandardCharsets.UTF_8), props), mock(Channel.class));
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
