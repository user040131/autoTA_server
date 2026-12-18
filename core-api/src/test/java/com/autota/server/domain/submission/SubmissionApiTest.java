package com.autota.server.domain.submission;

import com.autota.server.domain.assignment.entity.Assignment;
import com.autota.server.domain.assignment.repository.AssignmentRepository;
import com.autota.server.domain.auth.jwt.JwtProvider;
import com.autota.server.domain.course.entity.Course;
import com.autota.server.domain.course.entity.Enrollment;
import com.autota.server.domain.course.repository.CourseRepository;
import com.autota.server.domain.course.repository.EnrollmentRepository;
import com.autota.server.domain.submission.entity.Submission;
import com.autota.server.domain.submission.repository.SubmissionRepository;
import com.autota.server.domain.user.entity.Role;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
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

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * API 명세서(도메인별) 5. submission 대조 테스트. 보안 필터부터 DB까지 실제 빈으로 돈다(DB만 H2, RabbitMQ는 mock).
 * 채점 결과 반영 코드가 아직 없어 DONE·FAILED 상태는 SQL로 직접 만든다.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:submission;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class SubmissionApiTest {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final long PROFESSOR = 1L, STUDENT = 10L, OTHER_STUDENT = 11L, OUTSIDER = 12L, ADMIN = 99L;
    private static final String ISO_SECONDS = "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}";
    private static final String CODE = "print('YES')";

    @Autowired WebApplicationContext context;
    @Autowired JwtProvider jwtProvider;
    @Autowired JdbcTemplate jdbc;
    @Autowired CourseRepository courseRepository;
    @Autowired EnrollmentRepository enrollmentRepository;
    @Autowired AssignmentRepository assignmentRepository;
    @Autowired SubmissionRepository submissionRepository;
    @MockitoBean RabbitTemplate rabbitTemplate;
    @Value("${jwt.secret}") String jwtSecret;

    MockMvc mvc;
    Long courseId;
    Long assignmentId;
    /** 케이스 3개(공개, 비공개, 공개), 재제출 허용. */
    long problemId;

    @BeforeEach
    void setUp() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        confirmWith(true);
        for (String table : List.of("submission_case_results", "judge_failures", "submissions", "testcases",
                "testcase_groups", "problems", "assignments", "enrollments", "courses")) {
            jdbc.update("delete from " + table);
        }
        Course course = courseRepository.save(Course.create(PROFESSOR, "자료구조", "2026-2", "DS-TEST-01"));
        courseId = course.getId();
        enrollmentRepository.save(Enrollment.create(course, STUDENT));
        enrollmentRepository.save(Enrollment.create(course, OTHER_STUDENT));
        assignmentId = assignmentRepository.save(Assignment.create(course.getId(), "2주차 과제",
                LocalDateTime.parse("2099-11-21T23:59:00").atZone(SEOUL).toInstant())).getId();
        problemId = saveProblem(true);
    }

    // ---------- 5-1. 코드 제출 ----------

    @Test
    void 제출_성공은_202와_명세_응답을_돌려주고_PENDING으로_저장된다() throws Exception {
        String response = submit(STUDENT, Role.STUDENT, problemId, body(CODE))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.code").value("COMMON-202"))
                .andExpect(jsonPath("$.message").value("요청에 성공했습니다."))
                .andExpect(jsonPath("$.data.id").isNumber())
                .andExpect(jsonPath("$.data.problemId").value(problemId))
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andExpect(jsonPath("$.data.submittedAt").value(matchesPattern(ISO_SECONDS)))
                .andExpect(jsonPath("$.data.length()").value(4))
                .andReturn().getResponse().getContentAsString();

        Submission saved = submissionRepository.findById(((Number) JsonPath.read(response, "$.data.id")).longValue())
                .orElseThrow();
        assertEquals(STUDENT, saved.getStudentId());
        assertEquals(CODE, saved.getCode());
        assertEquals("PENDING", saved.getStatus().name());
    }

    @Test
    void 제출하면_채점_요청이_judge_queue로_나간다() throws Exception {
        submit(STUDENT, Role.STUDENT, problemId, body(CODE)).andExpect(status().isAccepted());

        ArgumentCaptor<Message> message = ArgumentCaptor.forClass(Message.class);
        verify(rabbitTemplate).send(eq(""), eq("judge.queue"), message.capture(), any(CorrelationData.class));
        assertEquals("JudgeRequest", message.getValue().getMessageProperties().getType());
    }

    @Test
    void 제출_발행이_예외로_실패하면_500이고_FAILED로_남아_재제출_금지_문제도_다시_받는다() throws Exception {
        long noResubmit = saveProblem(false);
        doThrow(new AmqpException("broker down")).when(rabbitTemplate)
                .send(any(), any(), any(Message.class), any(CorrelationData.class));
        submit(STUDENT, Role.STUDENT, noResubmit, body(CODE)).andExpect(status().isInternalServerError());
        assertEquals("FAILED", submissionRepository.findAll().get(0).getStatus().name());

        confirmWith(true);
        submit(STUDENT, Role.STUDENT, noResubmit, body(CODE)).andExpect(status().isAccepted());
    }

    @Test
    void 제출_브로커가_거절하면_500이고_FAILED로_남는다() throws Exception {
        confirmWith(false);
        submit(STUDENT, Role.STUDENT, problemId, body(CODE)).andExpect(status().isInternalServerError());
        assertEquals("FAILED", submissionRepository.findAll().get(0).getStatus().name());
    }

    @Test
    void 제출_재제출_금지라도_직전_제출이_30분_넘게_PENDING이면_FAILED로_돌리고_받는다() throws Exception {
        long noResubmit = saveProblem(false);
        long first = submitAndGetId(STUDENT, noResubmit);
        expectError(submit(STUDENT, Role.STUDENT, noResubmit, body(CODE)), 409, "SUBMISSION-003");

        jdbc.update("update submissions set submitted_at = ? where id = ?",
                OffsetDateTime.now().minusMinutes(31), first);
        submit(STUDENT, Role.STUDENT, noResubmit, body(CODE)).andExpect(status().isAccepted());
        assertEquals("FAILED", submissionRepository.findById(first).orElseThrow().getStatus().name());
    }

    @Test
    void 제출_재제출_금지라도_직전_제출이_30분_넘게_RUNNING이면_FAILED로_돌리고_받는다() throws Exception {
        long noResubmit = saveProblem(false);
        long first = submitAndGetId(STUDENT, noResubmit);
        // 워커가 채점 시작을 알려 RUNNING이 된 뒤 결과가 반영되지 못한 제출
        jdbc.update("update submissions set status = 'RUNNING', submitted_at = ? where id = ?",
                OffsetDateTime.now().minusMinutes(31), first);
        submit(STUDENT, Role.STUDENT, noResubmit, body(CODE)).andExpect(status().isAccepted());
        assertEquals("FAILED", submissionRepository.findById(first).orElseThrow().getStatus().name());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"code\":null}", "{\"code\":\"\"}", "{\"code\":\" \\n\\t \"}"})
    void 제출_코드_누락이나_공백만_있는_코드는_COMMON_400이고_errors에_code가_있다(String json) throws Exception {
        expectError(submit(STUDENT, Role.STUDENT, problemId, json), 400, "COMMON-400")
                .andExpect(jsonPath("$.message").value("입력값이 올바르지 않습니다"))
                .andExpect(jsonPath("$.errors[*].field").value(hasItem("code")));
        assertEquals(0, submissionRepository.count());
    }

    @Test
    void 제출_깨진_JSON은_COMMON_400() throws Exception {
        expectError(submit(STUDENT, Role.STUDENT, problemId, "{\"code\":"), 400, "COMMON-400");
    }

    @Test
    void 제출_코드가_64KB를_넘으면_SUBMISSION_004이고_딱_64KB는_받는다() throws Exception {
        expectError(submit(STUDENT, Role.STUDENT, problemId, body("a".repeat(65537))), 400, "SUBMISSION-004")
                .andExpect(jsonPath("$.message").value("코드가 너무 큽니다"))
                .andExpect(jsonPath("$.errors").value(nullValue()));
        assertEquals(0, submissionRepository.count());

        submit(STUDENT, Role.STUDENT, problemId, body("a".repeat(65536))).andExpect(status().isAccepted());
    }

    @Test
    void 제출_크기는_글자_수가_아니라_UTF8_바이트로_센다() throws Exception {
        String korean = "가".repeat(21846); // 21846자 = 65538바이트
        assertEquals(65538, korean.getBytes(StandardCharsets.UTF_8).length);
        expectError(submit(STUDENT, Role.STUDENT, problemId, body(korean)), 400, "SUBMISSION-004");
    }

    @Test
    void 제출_학생이_아니면_COMMON_403() throws Exception {
        expectError(submit(PROFESSOR, Role.PROFESSOR, problemId, body(CODE)), 403, "COMMON-403")
                .andExpect(jsonPath("$.message").value("권한이 없습니다"));
        expectError(submit(ADMIN, Role.ADMIN, problemId, body(CODE)), 403, "COMMON-403");
        assertEquals(0, submissionRepository.count());
    }

    @Test
    void 제출_참여하지_않은_수업의_문제는_COURSE_004() throws Exception {
        expectError(submit(OUTSIDER, Role.STUDENT, problemId, body(CODE)), 403, "COURSE-004")
                .andExpect(jsonPath("$.message").value("해당 수업에 대한 권한이 없습니다"));
        assertEquals(0, submissionRepository.count());
    }

    @Test
    void 제출_없는_문제는_PROBLEM_001() throws Exception {
        expectError(submit(STUDENT, Role.STUDENT, 999_999L, body(CODE)), 404, "PROBLEM-001")
                .andExpect(jsonPath("$.message").value("문제를 찾을 수 없습니다"));
        assertEquals(0, submissionRepository.count());
    }

    @Test
    void 제출_마감_이후는_SUBMISSION_002() throws Exception {
        closeAssignment();
        expectError(submit(STUDENT, Role.STUDENT, problemId, body(CODE)), 409, "SUBMISSION-002")
                .andExpect(jsonPath("$.message").value("마감이 지났습니다"));
        assertEquals(0, submissionRepository.count());
    }

    @Test
    void 제출_재제출_금지_문제의_두_번째_제출은_SUBMISSION_003() throws Exception {
        long noResubmit = saveProblem(false);
        submit(STUDENT, Role.STUDENT, noResubmit, body(CODE)).andExpect(status().isAccepted());

        expectError(submit(STUDENT, Role.STUDENT, noResubmit, body(CODE)), 409, "SUBMISSION-003")
                .andExpect(jsonPath("$.message").value("재제출할 수 없는 문제입니다"));
        assertEquals(1, submissionRepository.count());
    }

    @Test
    void 제출_재제출_금지라도_직전_제출이_FAILED면_받는다() throws Exception {
        long noResubmit = saveProblem(false);
        long first = submitAndGetId(STUDENT, noResubmit);
        jdbc.update("update submissions set status = 'FAILED', judged_at = ? where id = ?", now(), first);

        submit(STUDENT, Role.STUDENT, noResubmit, body(CODE)).andExpect(status().isAccepted());
    }

    @Test
    void 제출_재제출_금지는_학생별로_따지고_재제출_허용_문제는_여러_번_받는다() throws Exception {
        long noResubmit = saveProblem(false);
        submit(STUDENT, Role.STUDENT, noResubmit, body(CODE)).andExpect(status().isAccepted());
        submit(OTHER_STUDENT, Role.STUDENT, noResubmit, body(CODE)).andExpect(status().isAccepted());

        submit(STUDENT, Role.STUDENT, problemId, body(CODE)).andExpect(status().isAccepted());
        submit(STUDENT, Role.STUDENT, problemId, body(CODE)).andExpect(status().isAccepted());
    }

    // ---------- 5-2. 내 제출 이력 조회 ----------

    @Test
    void 이력_제출이_없으면_빈_배열이다() throws Exception {
        history(STUDENT, Role.STUDENT, problemId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.code").value("COMMON-200"))
                .andExpect(jsonPath("$.data", hasSize(0)));
    }

    @Test
    void 이력_최신순이고_마지막_제출만_isLatest이며_명세_필드를_돌려준다() throws Exception {
        long first = save(STUDENT, problemId);
        long second = save(STUDENT, problemId);
        markDone(first, "WA", 2, 0);

        history(STUDENT, Role.STUDENT, problemId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(2)))
                .andExpect(jsonPath("$.data[0].id").value(second))
                .andExpect(jsonPath("$.data[0].status").value("PENDING"))
                .andExpect(jsonPath("$.data[0].verdict").value(nullValue()))
                .andExpect(jsonPath("$.data[0].passedCount").value(nullValue()))
                .andExpect(jsonPath("$.data[0].totalCount").value(3)) // 공개 2 + 비공개 1
                .andExpect(jsonPath("$.data[0].submittedAt").value(matchesPattern(ISO_SECONDS)))
                .andExpect(jsonPath("$.data[0].isLatest").value(true))
                .andExpect(jsonPath("$.data[0].length()").value(8))
                .andExpect(jsonPath("$.data[1].id").value(first))
                .andExpect(jsonPath("$.data[1].status").value("DONE"))
                .andExpect(jsonPath("$.data[1].verdict").value("WA"))
                .andExpect(jsonPath("$.data[1].passedCount").value(2))
                .andExpect(jsonPath("$.data[1].totalCount").value(3))
                .andExpect(jsonPath("$.data[1].isLatest").value(false));
    }

    @Test
    void 이력_내_제출만_그리고_그_문제의_제출만_온다() throws Exception {
        long mine = save(STUDENT, problemId);
        save(OTHER_STUDENT, problemId);
        save(STUDENT, saveProblem(true));

        history(STUDENT, Role.STUDENT, problemId)
                .andExpect(jsonPath("$.data", hasSize(1)))
                .andExpect(jsonPath("$.data[0].id").value(mine));
    }

    @Test
    void 이력_학생이_아니면_COMMON_403() throws Exception {
        expectError(history(PROFESSOR, Role.PROFESSOR, problemId), 403, "COMMON-403");
        expectError(history(ADMIN, Role.ADMIN, problemId), 403, "COMMON-403");
    }

    @Test
    void 이력_참여하지_않은_수업의_문제는_COURSE_004() throws Exception {
        expectError(history(OUTSIDER, Role.STUDENT, problemId), 403, "COURSE-004");
    }

    @Test
    void 이력_없는_문제는_PROBLEM_001() throws Exception {
        expectError(history(STUDENT, Role.STUDENT, 999_999L), 404, "PROBLEM-001");
    }

    // ---------- 5-3. 내 제출 상세 조회 ----------

    @Test
    void 상세_채점_전에는_결과_필드가_null이고_testcases는_빈_배열이다() throws Exception {
        long id = save(STUDENT, problemId);

        detail(STUDENT, Role.STUDENT, id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.code").value("COMMON-200"))
                .andExpect(jsonPath("$.data.id").value(id))
                .andExpect(jsonPath("$.data.problemId").value(problemId))
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andExpect(jsonPath("$.data.verdict").value(nullValue()))
                .andExpect(jsonPath("$.data.code").value(CODE))
                .andExpect(jsonPath("$.data.submittedAt").value(matchesPattern(ISO_SECONDS)))
                .andExpect(jsonPath("$.data.judgedAt").value(nullValue()))
                .andExpect(jsonPath("$.data.executionTimeMs").value(nullValue()))
                .andExpect(jsonPath("$.data.memoryKb").value(nullValue()))
                .andExpect(jsonPath("$.data.testcases", hasSize(0)))
                .andExpect(jsonPath("$.data.hiddenPassed").hasJsonPath())
                .andExpect(jsonPath("$.data.hiddenTotal").hasJsonPath())
                .andExpect(jsonPath("$.data.flagged").value(false))
                .andExpect(jsonPath("$.data.judgeMode").value("STDIO"))
                .andExpect(jsonPath("$.data.length()").value(16));
    }

    @Test
    void 상세_마감_전_DONE은_공개_케이스만_원래_번호로_오고_비공개는_개수만_온다() throws Exception {
        long id = save(STUDENT, problemId);
        markDone(id, "WA", 2, 0);
        saveCaseResults(id, "AC", "WA", "AC");

        detail(STUDENT, Role.STUDENT, id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DONE"))
                .andExpect(jsonPath("$.data.verdict").value("WA"))
                .andExpect(jsonPath("$.data.judgedAt").value(matchesPattern(ISO_SECONDS)))
                .andExpect(jsonPath("$.data.executionTimeMs").value(84))
                .andExpect(jsonPath("$.data.memoryKb").value(14540))
                .andExpect(jsonPath("$.data.testcases", hasSize(2)))
                .andExpect(jsonPath("$.data.testcases[0].no").value(1))
                .andExpect(jsonPath("$.data.testcases[0].isPublic").value(true))
                .andExpect(jsonPath("$.data.testcases[0].verdict").value("AC"))
                .andExpect(jsonPath("$.data.testcases[0].timeMs").value(20))
                .andExpect(jsonPath("$.data.testcases[0].input").value("()"))
                .andExpect(jsonPath("$.data.testcases[0].expectedOutput").value("YES"))
                .andExpect(jsonPath("$.data.testcases[0].actualOutput").value("out1"))
                .andExpect(jsonPath("$.data.testcases[0].name").value(nullValue()))
                .andExpect(jsonPath("$.data.testcases[0].length()").value(8))
                .andExpect(jsonPath("$.data.testcases[1].no").value(3))
                .andExpect(jsonPath("$.data.testcases[1].isPublic").value(true))
                .andExpect(jsonPath("$.data.hiddenPassed").value(0))
                .andExpect(jsonPath("$.data.hiddenTotal").value(1))
                .andExpect(jsonPath("$.data.flagged").value(false));
    }

    @Test
    void 상세_마감_후_DONE은_비공개_케이스도_오고_hidden_값은_null이다() throws Exception {
        long id = save(STUDENT, problemId);
        markDone(id, "WA", 2, 0);
        saveCaseResults(id, "AC", "WA", "AC");
        closeAssignment();

        detail(STUDENT, Role.STUDENT, id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.testcases", hasSize(3)))
                .andExpect(jsonPath("$.data.testcases[1].no").value(2))
                .andExpect(jsonPath("$.data.testcases[1].isPublic").value(false))
                .andExpect(jsonPath("$.data.testcases[1].verdict").value("WA"))
                .andExpect(jsonPath("$.data.testcases[1].input").value(")("))
                .andExpect(jsonPath("$.data.testcases[1].expectedOutput").value("NO"))
                .andExpect(jsonPath("$.data.hiddenPassed").value(nullValue()))
                .andExpect(jsonPath("$.data.hiddenTotal").value(nullValue()));
    }

    @Test
    void 상세_FAILED는_verdict가_null이고_testcases는_빈_배열이다() throws Exception {
        long id = save(STUDENT, problemId);
        jdbc.update("update submissions set status = 'FAILED', judged_at = ? where id = ?", now(), id);

        detail(STUDENT, Role.STUDENT, id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.verdict").value(nullValue()))
                .andExpect(jsonPath("$.data.testcases", hasSize(0)));
    }

    @Test
    void 상세_학생이_아니면_COMMON_403() throws Exception {
        long id = save(STUDENT, problemId);
        expectError(detail(PROFESSOR, Role.PROFESSOR, id), 403, "COMMON-403");
        expectError(detail(ADMIN, Role.ADMIN, id), 403, "COMMON-403");
    }

    @Test
    void 상세_남의_제출은_SUBMISSION_005() throws Exception {
        long id = save(STUDENT, problemId);
        expectError(detail(OTHER_STUDENT, Role.STUDENT, id), 403, "SUBMISSION-005")
                .andExpect(jsonPath("$.message").value("해당 제출에 대한 권한이 없습니다"));
    }

    @Test
    void 상세_없는_제출은_SUBMISSION_001() throws Exception {
        expectError(detail(STUDENT, Role.STUDENT, 999_999L), 404, "SUBMISSION-001")
                .andExpect(jsonPath("$.message").value("제출을 찾을 수 없습니다"))
                .andExpect(jsonPath("$.path").value("/api/v1/submissions/me/999999"));
    }

    // ---------- 3-1. 과제·문제 목록의 제출 정보 ----------

    @Test
    void 목록_교수에게는_한_번_이상_제출한_학생_수가_오고_mySubmission은_null이다() throws Exception {
        long empty = saveProblem(true);
        save(STUDENT, problemId);
        save(STUDENT, problemId); // 같은 학생이 두 번 내도 1명
        save(OTHER_STUDENT, problemId);

        assignments(PROFESSOR, Role.PROFESSOR)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].problems[0].id").value(problemId))
                .andExpect(jsonPath("$.data[0].problems[0].submittedStudentCount").value(2))
                .andExpect(jsonPath("$.data[0].problems[0].mySubmission").value(nullValue()))
                .andExpect(jsonPath("$.data[0].problems[1].id").value(empty))
                .andExpect(jsonPath("$.data[0].problems[1].submittedStudentCount").value(0))
                .andExpect(jsonPath("$.data[0].problems[1].length()").value(7));
    }

    @Test
    void 목록_학생에게는_문제마다_내_마지막_제출이_오고_제출한_학생_수는_null이다() throws Exception {
        long empty = saveProblem(true);
        long first = save(STUDENT, problemId);
        markDone(first, "WA", 2, 0);
        long second = save(STUDENT, problemId);
        save(OTHER_STUDENT, problemId); // 남의 제출은 섞이지 않는다

        assignments(STUDENT, Role.STUDENT)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].problems[0].submittedStudentCount").value(nullValue()))
                .andExpect(jsonPath("$.data[0].problems[0].mySubmission.submissionId").value(second))
                .andExpect(jsonPath("$.data[0].problems[0].mySubmission.status").value("PENDING"))
                .andExpect(jsonPath("$.data[0].problems[0].mySubmission.verdict").value(nullValue()))
                .andExpect(jsonPath("$.data[0].problems[0].mySubmission.passedCount").value(nullValue()))
                .andExpect(jsonPath("$.data[0].problems[0].mySubmission.totalCount").value(3))
                .andExpect(jsonPath("$.data[0].problems[0].mySubmission.submittedAt").value(matchesPattern(ISO_SECONDS)))
                .andExpect(jsonPath("$.data[0].problems[0].mySubmission.length()").value(7))
                .andExpect(jsonPath("$.data[0].problems[1].id").value(empty))
                .andExpect(jsonPath("$.data[0].problems[1].mySubmission").value(nullValue()));

        markDone(second, "AC", 3, 1);
        assignments(STUDENT, Role.STUDENT)
                .andExpect(jsonPath("$.data[0].problems[0].mySubmission.status").value("DONE"))
                .andExpect(jsonPath("$.data[0].problems[0].mySubmission.verdict").value("AC"))
                .andExpect(jsonPath("$.data[0].problems[0].mySubmission.passedCount").value(3));
    }

    // ---------- 인증이 필요한 모든 API에 공통인 에러 ----------

    @Test
    void 세_API_모두_토큰이_없으면_COMMON_401() throws Exception {
        for (MockHttpServletRequestBuilder request : allEndpoints()) {
            expectError(mvc.perform(request), 401, "COMMON-401")
                    .andExpect(jsonPath("$.message").value("인증이 필요합니다"));
        }
    }

    @Test
    void 세_API_모두_유효하지_않은_토큰이면_AUTH_001() throws Exception {
        String forged = new JwtProvider("another-secret-another-secret-another-secret", 3600)
                .createAccessToken(STUDENT, Role.STUDENT);
        for (String token : new String[]{"not-a-token", forged}) {
            for (MockHttpServletRequestBuilder request : allEndpoints()) {
                expectError(mvc.perform(request.header("Authorization", "Bearer " + token)), 401, "AUTH-001")
                        .andExpect(jsonPath("$.message").value("유효하지 않은 토큰입니다"));
            }
        }
    }

    @Test
    void 세_API_모두_만료된_토큰이면_AUTH_002() throws Exception {
        String token = new JwtProvider(jwtSecret, -60).createAccessToken(STUDENT, Role.STUDENT);
        for (MockHttpServletRequestBuilder request : allEndpoints()) {
            expectError(mvc.perform(request.header("Authorization", "Bearer " + token)), 401, "AUTH-002")
                    .andExpect(jsonPath("$.message").value("만료된 토큰입니다"));
        }
    }

    // ---------- helpers ----------

    /** 제출, 이력, 상세 순서. 토큰은 붙이지 않는다. */
    private MockHttpServletRequestBuilder[] allEndpoints() {
        return new MockHttpServletRequestBuilder[]{
                post("/api/v1/problems/{id}/submissions", problemId)
                        .contentType(MediaType.APPLICATION_JSON).content(body(CODE)),
                get("/api/v1/problems/{id}/submissions/me", problemId),
                get("/api/v1/submissions/me/{id}", 1)
        };
    }

    private ResultActions submit(long userId, Role role, long problemId, String json) throws Exception {
        return mvc.perform(auth(post("/api/v1/problems/{id}/submissions", problemId), userId, role)
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    /** mock 브로커가 발행 확인을 ack 또는 nack으로 돌려주게 한다. */
    private void confirmWith(boolean ack) {
        doAnswer(inv -> {
            inv.getArgument(3, CorrelationData.class).getFuture().complete(new CorrelationData.Confirm(ack, null));
            return null;
        }).when(rabbitTemplate).send(any(), any(), any(Message.class), any(CorrelationData.class));
    }

    private long submitAndGetId(long userId, long problemId) throws Exception {
        String response = submit(userId, Role.STUDENT, problemId, body(CODE))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(response, "$.data.id")).longValue();
    }

    private ResultActions history(long userId, Role role, long problemId) throws Exception {
        return mvc.perform(auth(get("/api/v1/problems/{id}/submissions/me", problemId), userId, role));
    }

    private ResultActions assignments(long userId, Role role) throws Exception {
        return mvc.perform(auth(get("/api/v1/courses/{id}/assignments", courseId), userId, role));
    }

    private ResultActions detail(long userId, Role role, long submissionId) throws Exception {
        return mvc.perform(auth(get("/api/v1/submissions/me/{id}", submissionId), userId, role));
    }

    /** 담당 교수로 케이스 3개(공개, 비공개, 공개)짜리 문제를 등록한다. */
    private long saveProblem(boolean resubmitAllowed) throws Exception {
        String json = "{\"title\":\"괄호 문자열 검사\",\"description\":\"설명\",\"inputFormat\":\"입력\","
                + "\"outputFormat\":\"출력\",\"timeLimitMs\":1000,\"memoryLimitMb\":128,"
                + "\"resubmitAllowed\":" + resubmitAllowed + ",\"testcases\":["
                + "{\"input\":\"()\",\"expectedOutput\":\"YES\",\"isPublic\":true},"
                + "{\"input\":\")(\",\"expectedOutput\":\"NO\",\"isPublic\":false},"
                + "{\"input\":\"(())\",\"expectedOutput\":\"YES\",\"isPublic\":true}]}";
        String response = mvc.perform(auth(post("/api/v1/professor/assignments/{id}/problems", assignmentId),
                        PROFESSOR, Role.PROFESSOR).contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(response, "$.data.id")).longValue();
    }

    /** API를 거치지 않고 PENDING 제출을 저장한다(조회 테스트용). */
    private long save(long studentId, long problemId) {
        return submissionRepository.save(Submission.create(problemId, studentId, CODE)).getId();
    }

    private void markDone(long submissionId, String verdict, int passed, int hiddenPassed) {
        jdbc.update("update submissions set status = 'DONE', verdict = ?, passed_count = ?, hidden_passed_count = ?,"
                + " cpu_time_ms = 84, memory_kb = 14540, judged_at = ? where id = ?",
                verdict, passed, hiddenPassed, now(), submissionId);
    }

    /** 문제의 케이스 순서대로 판정을 넣는다. 실제 출력은 out1, out2, ... */
    private void saveCaseResults(long submissionId, String... verdicts) {
        List<Long> testcaseIds = jdbc.queryForList(
                "select id from testcases where problem_id = ? order by order_no", Long.class, problemId);
        for (int i = 0; i < verdicts.length; i++) {
            jdbc.update("insert into submission_case_results"
                    + " (submission_id, testcase_id, verdict, cpu_time_ms, memory_kb, actual_output)"
                    + " values (?, ?, ?, 20, 14540, ?)", submissionId, testcaseIds.get(i), verdicts[i], "out" + (i + 1));
        }
    }

    /** 과제 마감을 과거로 옮긴다. */
    private void closeAssignment() {
        jdbc.update("update assignments set due_at = ? where id = ?",
                OffsetDateTime.ofInstant(Instant.now().minusSeconds(3600), ZoneOffset.UTC), assignmentId);
    }

    private static OffsetDateTime now() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }

    private static String body(String code) {
        return "{\"code\":\"" + code + "\"}";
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
