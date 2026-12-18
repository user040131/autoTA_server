package com.autota.server.domain.problem;

import com.autota.server.domain.assignment.entity.Assignment;
import com.autota.server.domain.assignment.repository.AssignmentRepository;
import com.autota.server.domain.auth.jwt.JwtProvider;
import com.autota.server.domain.course.entity.Course;
import com.autota.server.domain.course.entity.Enrollment;
import com.autota.server.domain.course.repository.CourseRepository;
import com.autota.server.domain.course.repository.EnrollmentRepository;
import com.autota.server.domain.problem.repository.ProblemRepository;
import com.autota.server.domain.problem.repository.TestcaseGroupRepository;
import com.autota.server.domain.problem.repository.TestcaseRepository;
import com.autota.server.domain.user.entity.Role;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * API 명세서(도메인별) 4. problem 대조 테스트. 보안 필터부터 DB까지 실제 빈으로 돈다(DB만 H2).
 * users 테이블에 FK가 없어 사용자 행 없이 토큰의 id만으로 검증한다.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:problem;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class ProblemApiTest {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final long PROFESSOR = 1L, OTHER_PROFESSOR = 2L, STUDENT = 10L, OTHER_STUDENT = 11L, ADMIN = 99L;
    private static final String DUE_AT = "2099-11-21T23:59:00";
    /** 공개, 비공개, 공개 순서. 학생에게는 1번과 3번만 보여야 한다. */
    private static final String THREE_CASES = "["
            + "{\"input\":\"()\",\"expectedOutput\":\"YES\",\"isPublic\":true},"
            + "{\"input\":\")(\",\"expectedOutput\":\"NO\",\"isPublic\":false},"
            + "{\"input\":\"(())\",\"expectedOutput\":\"YES\",\"isPublic\":true}]";

    @Autowired WebApplicationContext context;
    @Autowired JwtProvider jwtProvider;
    @Autowired CourseRepository courseRepository;
    @Autowired EnrollmentRepository enrollmentRepository;
    @Autowired AssignmentRepository assignmentRepository;
    @Autowired ProblemRepository problemRepository;
    @Autowired TestcaseGroupRepository testcaseGroupRepository;
    @Autowired TestcaseRepository testcaseRepository;
    @Value("${jwt.secret}") String jwtSecret;

    MockMvc mvc;
    Long courseId;
    Long assignmentId;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        testcaseRepository.deleteAll();
        testcaseGroupRepository.deleteAll();
        problemRepository.deleteAll();
        assignmentRepository.deleteAll();
        enrollmentRepository.deleteAll();
        courseRepository.deleteAll();
        Course course = courseRepository.save(Course.create(PROFESSOR, "자료구조", "2026-2", "DS-TEST-01"));
        enrollmentRepository.save(Enrollment.create(course, STUDENT));
        courseId = course.getId();
        assignmentId = assignmentRepository.save(Assignment.create(courseId, "2주차 과제",
                LocalDateTime.parse(DUE_AT).atZone(SEOUL).toInstant())).getId();
    }

    // ---------- 4-1. 문제 등록 ----------

    @Test
    void 등록_명세_예시_요청은_201과_명세_응답을_돌려준다() throws Exception {
        create(PROFESSOR, Role.PROFESSOR, assignmentId, json(valid()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.code").value("COMMON-201"))
                .andExpect(jsonPath("$.message").value("요청에 성공했습니다."))
                .andExpect(jsonPath("$.data.id").isNumber())
                .andExpect(jsonPath("$.data.assignmentId").value(assignmentId))
                .andExpect(jsonPath("$.data.title").value("괄호 문자열 검사"))
                .andExpect(jsonPath("$.data.testcaseCount").value(2))
                .andExpect(jsonPath("$.data.judgeMode").value("STDIO"))
                .andExpect(jsonPath("$.data.length()").value(5));
    }

    @ParameterizedTest
    @ValueSource(strings = {"title", "description", "inputFormat", "outputFormat", "timeLimitMs", "memoryLimitMb",
            "resubmitAllowed", "testcases"})
    void 등록_필드_누락은_400이고_errors에_그_필드가_있다(String field) throws Exception {
        expectError(create(PROFESSOR, Role.PROFESSOR, assignmentId, without(field)), 400, "COMMON-400")
                .andExpect(jsonPath("$.message").value("입력값이 올바르지 않습니다"))
                .andExpect(jsonPath("$.errors[*].field").value(hasItem(field)))
                .andExpect(jsonPath("$.errors[0].reason").isString())
                .andExpect(jsonPath("$.errors[0].rejectedValue").hasJsonPath());
    }

    @Test
    void 등록_제목_100자는_받고_101자와_빈_문자열은_400() throws Exception {
        create(PROFESSOR, Role.PROFESSOR, assignmentId, with("title", "\"" + "가".repeat(100) + "\""))
                .andExpect(status().isCreated());
        expectError(create(PROFESSOR, Role.PROFESSOR, assignmentId, with("title", "\"" + "가".repeat(101) + "\"")),
                400, "COMMON-400")
                .andExpect(jsonPath("$.errors[*].field").value(hasItem("title")));
        expectError(create(PROFESSOR, Role.PROFESSOR, assignmentId, with("title", "\"\"")), 400, "COMMON-400")
                .andExpect(jsonPath("$.errors[*].field").value(hasItem("title")));
    }

    @ParameterizedTest
    @CsvSource({"timeLimitMs,100", "timeLimitMs,10000", "memoryLimitMb,32", "memoryLimitMb,512"})
    void 등록_제한값_경계는_받는다(String field, String value) throws Exception {
        create(PROFESSOR, Role.PROFESSOR, assignmentId, with(field, value)).andExpect(status().isCreated());
    }

    @ParameterizedTest
    @CsvSource({"timeLimitMs,99", "timeLimitMs,10001", "memoryLimitMb,31", "memoryLimitMb,513"})
    void 등록_제한값_범위_밖은_400(String field, String value) throws Exception {
        expectError(create(PROFESSOR, Role.PROFESSOR, assignmentId, with(field, value)), 400, "COMMON-400")
                .andExpect(jsonPath("$.errors[*].field").value(hasItem(field)));
    }

    @Test
    void 등록_테스트케이스_0건은_400() throws Exception {
        expectError(create(PROFESSOR, Role.PROFESSOR, assignmentId, with("testcases", "[]")), 400, "COMMON-400")
                .andExpect(jsonPath("$.errors[*].field").value(hasItem("testcases")));
        // 배열 안의 null 항목도 400이어야 한다(검증이 없으면 서비스에서 NPE로 500이 난다).
        expectError(create(PROFESSOR, Role.PROFESSOR, assignmentId, with("testcases", "[null]")), 400, "COMMON-400")
                .andExpect(jsonPath("$.errors[*].field").value(hasItem("testcases[0]")));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "input|{\"expectedOutput\":\"YES\",\"isPublic\":true}",
            "expectedOutput|{\"input\":\"()\",\"isPublic\":true}",
            "isPublic|{\"input\":\"()\",\"expectedOutput\":\"YES\"}"
    })
    void 등록_테스트케이스_안의_필드_누락은_400(String field, String testcase) throws Exception {
        expectError(create(PROFESSOR, Role.PROFESSOR, assignmentId, with("testcases", "[" + testcase + "]")),
                400, "COMMON-400")
                .andExpect(jsonPath("$.errors[*].field").value(hasItem("testcases[0]." + field)));
    }

    @Test
    void 등록_입력이_빈_문자열인_테스트케이스는_받는다() throws Exception {
        create(PROFESSOR, Role.PROFESSOR, assignmentId,
                with("testcases", "[{\"input\":\"\",\"expectedOutput\":\"YES\",\"isPublic\":true}]"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.testcaseCount").value(1));
    }

    @Test
    void 등록_타입이_틀리거나_JSON이_깨지면_400() throws Exception {
        expectError(create(PROFESSOR, Role.PROFESSOR, assignmentId, with("timeLimitMs", "\"abc\"")), 400, "COMMON-400");
        expectError(create(PROFESSOR, Role.PROFESSOR, assignmentId, "{\"title\":"), 400, "COMMON-400");
    }

    @Test
    void 등록_교수가_아니면_COMMON_403() throws Exception {
        expectError(create(STUDENT, Role.STUDENT, assignmentId, json(valid())), 403, "COMMON-403")
                .andExpect(jsonPath("$.message").value("권한이 없습니다"));
        expectError(create(ADMIN, Role.ADMIN, assignmentId, json(valid())), 403, "COMMON-403");
    }

    @Test
    void 등록_다른_교수의_과제면_COURSE_004() throws Exception {
        expectError(create(OTHER_PROFESSOR, Role.PROFESSOR, assignmentId, json(valid())), 403, "COURSE-004")
                .andExpect(jsonPath("$.message").value("해당 수업에 대한 권한이 없습니다"));
    }

    @Test
    void 등록_과제가_없으면_ASSIGNMENT_001() throws Exception {
        expectError(create(PROFESSOR, Role.PROFESSOR, 999_999L, json(valid())), 404, "ASSIGNMENT-001")
                .andExpect(jsonPath("$.message").value("과제를 찾을 수 없습니다"))
                .andExpect(jsonPath("$.path").value("/api/v1/professor/assignments/999999/problems"))
                .andExpect(jsonPath("$.errors").value(nullValue()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"title", "description", "inputFormat", "outputFormat", "timeLimitMs", "memoryLimitMb",
            "resubmitAllowed", "testcases"})
    void 등록_필드가_null이면_400이고_errors에_그_필드가_있다(String field) throws Exception {
        expectError(create(PROFESSOR, Role.PROFESSOR, assignmentId, with(field, "null")), 400, "COMMON-400")
                .andExpect(jsonPath("$.errors[*].field").value(hasItem(field)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"title", "description", "inputFormat", "outputFormat"})
    void 등록_문자열_필드가_공백뿐이면_400(String field) throws Exception {
        expectError(create(PROFESSOR, Role.PROFESSOR, assignmentId, with(field, "\"   \"")), 400, "COMMON-400")
                .andExpect(jsonPath("$.errors[*].field").value(hasItem(field)));
    }

    @Test
    void 등록_여러_필드가_틀리면_errors에_모두_온다() throws Exception {
        Map<String, String> fields = valid();
        fields.put("timeLimitMs", "99");
        fields.put("memoryLimitMb", "513");
        fields.put("testcases", "[]");
        expectError(create(PROFESSOR, Role.PROFESSOR, assignmentId, json(fields)), 400, "COMMON-400")
                .andExpect(jsonPath("$.errors", hasSize(3)))
                .andExpect(jsonPath("$.errors[*].field").value(hasItem("timeLimitMs")))
                .andExpect(jsonPath("$.errors[*].field").value(hasItem("memoryLimitMb")))
                .andExpect(jsonPath("$.errors[*].field").value(hasItem("testcases")));
    }

    @Test
    void 등록_본문이_없거나_과제_id가_숫자가_아니면_400() throws Exception {
        expectError(mvc.perform(auth(post("/api/v1/professor/assignments/{id}/problems", assignmentId),
                PROFESSOR, Role.PROFESSOR).contentType(MediaType.APPLICATION_JSON)), 400, "COMMON-400");
        expectError(mvc.perform(auth(post("/api/v1/professor/assignments/abc/problems"), PROFESSOR, Role.PROFESSOR)
                .contentType(MediaType.APPLICATION_JSON).content(json(valid()))), 400, "COMMON-400");
    }

    @Test
    void 등록_실패한_요청은_아무것도_저장하지_않는다() throws Exception {
        create(PROFESSOR, Role.PROFESSOR, assignmentId, with("testcases", "[]"));
        create(OTHER_PROFESSOR, Role.PROFESSOR, assignmentId, json(valid()));
        create(PROFESSOR, Role.PROFESSOR, 999_999L, json(valid()));
        create(STUDENT, Role.STUDENT, assignmentId, json(valid()));

        assertEquals(0, problemRepository.count());
        assertEquals(0, testcaseGroupRepository.count());
        assertEquals(0, testcaseRepository.count());
    }

    @Test
    void 등록_과제도_없고_교수도_다르면_과제_확인이_먼저라_ASSIGNMENT_001() throws Exception {
        expectError(create(OTHER_PROFESSOR, Role.PROFESSOR, 999_999L, json(valid())), 404, "ASSIGNMENT-001");
    }

    @Test
    void 등록_같은_과제에_두_번_등록하면_서로_다른_문제가_생긴다() throws Exception {
        long first = saveProblem(json(valid()));
        long second = saveProblem(with("title", "\"두 번째 문제\""));

        assertNotEquals(first, second);
        professorGet(PROFESSOR, Role.PROFESSOR, second)
                .andExpect(jsonPath("$.data.title").value("두 번째 문제"))
                .andExpect(jsonPath("$.data.testcases", hasSize(2)))
                .andExpect(jsonPath("$.data.testcases[0].no").value(1));
    }

    // ---------- 4-2. 문제 상세 조회 (학생) ----------

    @Test
    void 학생상세_공개_케이스만_원래_번호로_오고_전체_개수는_비공개를_포함한다() throws Exception {
        long problemId = saveProblem(with("testcases", THREE_CASES));

        studentGet(STUDENT, Role.STUDENT, problemId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.code").value("COMMON-200"))
                .andExpect(jsonPath("$.message").value("요청에 성공했습니다."))
                .andExpect(jsonPath("$.data.id").value(problemId))
                .andExpect(jsonPath("$.data.assignmentId").value(assignmentId))
                .andExpect(jsonPath("$.data.courseId").hasJsonPath())
                .andExpect(jsonPath("$.data.title").value("괄호 문자열 검사"))
                .andExpect(jsonPath("$.data.description").value("괄호로 이루어진 문자열이 올바른지 판단하라."))
                .andExpect(jsonPath("$.data.inputFormat").value("첫 줄에 괄호 문자열 S"))
                .andExpect(jsonPath("$.data.outputFormat").value("올바르면 YES, 아니면 NO"))
                .andExpect(jsonPath("$.data.timeLimitMs").value(1000))
                .andExpect(jsonPath("$.data.memoryLimitMb").value(128))
                .andExpect(jsonPath("$.data.resubmitAllowed").value(true))
                .andExpect(jsonPath("$.data.dueAt").hasJsonPath())
                .andExpect(jsonPath("$.data.testcases", hasSize(2)))
                .andExpect(jsonPath("$.data.testcases[0].no").value(1))
                .andExpect(jsonPath("$.data.testcases[0].input").value("()"))
                .andExpect(jsonPath("$.data.testcases[0].expectedOutput").value("YES"))
                .andExpect(jsonPath("$.data.testcases[0].name").value(nullValue()))
                .andExpect(jsonPath("$.data.testcases[0].length()").value(4)) // isPublic은 학생에게 내리지 않는다
                .andExpect(jsonPath("$.data.testcases[1].no").value(3))
                .andExpect(jsonPath("$.data.totalTestcaseCount").value(3))
                .andExpect(jsonPath("$.data.fullscreenRequired").value(false)) // 과제에서 켜지 않았으면 false로 온다
                .andExpect(jsonPath("$.data.pasteBlocked").value(false))
                .andExpect(jsonPath("$.data.activityLogged").value(false))
                .andExpect(jsonPath("$.data.judgeMode").value("STDIO"))
                .andExpect(jsonPath("$.data.publicTestCode").value(nullValue()))
                .andExpect(jsonPath("$.data.length()").value(18));
    }

    @Test
    void 학생상세_courseId와_dueAt에_과제의_값이_온다() throws Exception {
        long problemId = saveProblem(json(valid()));

        studentGet(STUDENT, Role.STUDENT, problemId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.courseId").value(courseId))
                .andExpect(jsonPath("$.data.dueAt").value(DUE_AT));
    }

    @ParameterizedTest
    @CsvSource({"true,false,false", "false,true,false", "false,false,true"})
    void 학생상세_과제의_응시_제한_설정_3개가_온다(boolean fullscreen, boolean paste, boolean activity) throws Exception {
        long problemId = saveProblemWithSettings(fullscreen, paste, activity);

        studentGet(STUDENT, Role.STUDENT, problemId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.fullscreenRequired").value(fullscreen))
                .andExpect(jsonPath("$.data.pasteBlocked").value(paste))
                .andExpect(jsonPath("$.data.activityLogged").value(activity));
    }

    @Test
    void 학생상세_학생이_아니면_COMMON_403() throws Exception {
        long problemId = saveProblem(json(valid()));
        expectError(studentGet(PROFESSOR, Role.PROFESSOR, problemId), 403, "COMMON-403");
        expectError(studentGet(ADMIN, Role.ADMIN, problemId), 403, "COMMON-403");
    }

    @Test
    void 학생상세_참여하지_않은_수업의_문제면_COURSE_004() throws Exception {
        long problemId = saveProblem(json(valid()));
        expectError(studentGet(OTHER_STUDENT, Role.STUDENT, problemId), 403, "COURSE-004");
    }

    @Test
    void 학생상세_문제가_없으면_PROBLEM_001() throws Exception {
        expectError(studentGet(STUDENT, Role.STUDENT, 999_999L), 404, "PROBLEM-001")
                .andExpect(jsonPath("$.message").value("문제를 찾을 수 없습니다"))
                .andExpect(jsonPath("$.path").value("/api/v1/problems/999999"))
                .andExpect(jsonPath("$.errors").value(nullValue()));
    }

    @Test
    void 학생상세_공개_케이스가_없으면_testcases는_빈_배열이고_개수만_온다() throws Exception {
        long problemId = saveProblem(with("testcases",
                "[{\"input\":\"()\",\"expectedOutput\":\"YES\",\"isPublic\":false}]"));

        studentGet(STUDENT, Role.STUDENT, problemId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.testcases", hasSize(0)))
                .andExpect(jsonPath("$.data.totalTestcaseCount").value(1));
    }

    @Test
    void 학생상세_resubmitAllowed가_false인_문제는_false로_온다() throws Exception {
        long problemId = saveProblem(with("resubmitAllowed", "false"));

        studentGet(STUDENT, Role.STUDENT, problemId).andExpect(jsonPath("$.data.resubmitAllowed").value(false));
    }

    @Test
    void 학생상세_id가_숫자가_아니면_400() throws Exception {
        expectError(mvc.perform(auth(get("/api/v1/problems/abc"), STUDENT, Role.STUDENT)), 400, "COMMON-400");
    }

    // ---------- 4-3. 문제 상세 조회 (교수) ----------

    @Test
    void 교수상세_비공개까지_전체_케이스가_isPublic과_함께_온다() throws Exception {
        long problemId = saveProblem(with("testcases", THREE_CASES));

        professorGet(PROFESSOR, Role.PROFESSOR, problemId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.code").value("COMMON-200"))
                .andExpect(jsonPath("$.message").value("요청에 성공했습니다."))
                .andExpect(jsonPath("$.data.id").value(problemId))
                .andExpect(jsonPath("$.data.assignmentId").value(assignmentId))
                .andExpect(jsonPath("$.data.courseId").hasJsonPath())
                .andExpect(jsonPath("$.data.title").value("괄호 문자열 검사"))
                .andExpect(jsonPath("$.data.description").value("괄호로 이루어진 문자열이 올바른지 판단하라."))
                .andExpect(jsonPath("$.data.inputFormat").value("첫 줄에 괄호 문자열 S"))
                .andExpect(jsonPath("$.data.outputFormat").value("올바르면 YES, 아니면 NO"))
                .andExpect(jsonPath("$.data.timeLimitMs").value(1000))
                .andExpect(jsonPath("$.data.memoryLimitMb").value(128))
                .andExpect(jsonPath("$.data.resubmitAllowed").value(true))
                .andExpect(jsonPath("$.data.dueAt").hasJsonPath())
                .andExpect(jsonPath("$.data.testcases", hasSize(3)))
                .andExpect(jsonPath("$.data.testcases[0].no").value(1))
                .andExpect(jsonPath("$.data.testcases[0].isPublic").value(true))
                .andExpect(jsonPath("$.data.testcases[1].no").value(2))
                .andExpect(jsonPath("$.data.testcases[1].input").value(")("))
                .andExpect(jsonPath("$.data.testcases[1].expectedOutput").value("NO"))
                .andExpect(jsonPath("$.data.testcases[1].isPublic").value(false))
                .andExpect(jsonPath("$.data.testcases[1].length()").value(5))
                .andExpect(jsonPath("$.data.totalTestcaseCount").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.data.fullscreenRequired").value(false)) // 과제에서 켜지 않았으면 false로 온다
                .andExpect(jsonPath("$.data.pasteBlocked").value(false))
                .andExpect(jsonPath("$.data.activityLogged").value(false))
                .andExpect(jsonPath("$.data.judgeMode").value("STDIO"))
                .andExpect(jsonPath("$.data.publicTestCode").value(nullValue()))
                .andExpect(jsonPath("$.data.hiddenTestCode").value(nullValue()))
                .andExpect(jsonPath("$.data.length()").value(18));
    }

    @Test
    void 교수상세_courseId와_dueAt에_과제의_값이_온다() throws Exception {
        long problemId = saveProblem(json(valid()));

        professorGet(PROFESSOR, Role.PROFESSOR, problemId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.courseId").value(courseId))
                .andExpect(jsonPath("$.data.dueAt").value(DUE_AT));
    }

    @ParameterizedTest
    @CsvSource({"true,false,false", "false,true,false", "false,false,true"})
    void 교수상세_과제의_응시_제한_설정_3개가_온다(boolean fullscreen, boolean paste, boolean activity) throws Exception {
        long problemId = saveProblemWithSettings(fullscreen, paste, activity);

        professorGet(PROFESSOR, Role.PROFESSOR, problemId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.fullscreenRequired").value(fullscreen))
                .andExpect(jsonPath("$.data.pasteBlocked").value(paste))
                .andExpect(jsonPath("$.data.activityLogged").value(activity));
    }

    @Test
    void 교수상세_교수가_아니면_COMMON_403() throws Exception {
        long problemId = saveProblem(json(valid()));
        expectError(professorGet(STUDENT, Role.STUDENT, problemId), 403, "COMMON-403");
        expectError(professorGet(ADMIN, Role.ADMIN, problemId), 403, "COMMON-403");
    }

    @Test
    void 교수상세_다른_교수의_수업_문제면_COURSE_004() throws Exception {
        long problemId = saveProblem(json(valid()));
        expectError(professorGet(OTHER_PROFESSOR, Role.PROFESSOR, problemId), 403, "COURSE-004");
    }

    @Test
    void 교수상세_문제가_없으면_PROBLEM_001() throws Exception {
        expectError(professorGet(PROFESSOR, Role.PROFESSOR, 999_999L), 404, "PROBLEM-001")
                .andExpect(jsonPath("$.message").value("문제를 찾을 수 없습니다"));
    }

    @Test
    void 교수상세_id가_숫자가_아니면_400() throws Exception {
        expectError(mvc.perform(auth(get("/api/v1/professor/problems/abc"), PROFESSOR, Role.PROFESSOR)),
                400, "COMMON-400");
    }

    // ---------- 3-1. 과제·문제 목록의 problems[] ----------

    @Test
    void 목록_교수에게_과제별_문제가_등록_순서대로_케이스_수와_함께_온다() throws Exception {
        long first = saveProblem(with("testcases", THREE_CASES));
        long second = saveProblem(with("resubmitAllowed", "false").replace("괄호 문자열 검사", "두 번째 문제"));

        list(PROFESSOR, Role.PROFESSOR)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(1)))
                .andExpect(jsonPath("$.data[0].id").value(assignmentId))
                .andExpect(jsonPath("$.data[0].problems", hasSize(2)))
                .andExpect(jsonPath("$.data[0].problems[0].id").value(first))
                .andExpect(jsonPath("$.data[0].problems[0].title").value("괄호 문자열 검사"))
                .andExpect(jsonPath("$.data[0].problems[0].resubmitAllowed").value(true))
                .andExpect(jsonPath("$.data[0].problems[0].testcaseCount").value(3)) // 공개 2 + 비공개 1
                .andExpect(jsonPath("$.data[0].problems[0].submittedStudentCount").hasJsonPath())
                .andExpect(jsonPath("$.data[0].problems[0].mySubmission").value(nullValue()))
                .andExpect(jsonPath("$.data[0].problems[0].judgeMode").value("STDIO"))
                .andExpect(jsonPath("$.data[0].problems[0].length()").value(7))
                .andExpect(jsonPath("$.data[0].problems[1].id").value(second))
                .andExpect(jsonPath("$.data[0].problems[1].title").value("두 번째 문제"))
                .andExpect(jsonPath("$.data[0].problems[1].resubmitAllowed").value(false))
                .andExpect(jsonPath("$.data[0].problems[1].testcaseCount").value(2));
    }

    @Test
    void 목록_학생에게도_문제가_오고_교수_전용_값은_null이다() throws Exception {
        long problemId = saveProblem(json(valid()));

        list(STUDENT, Role.STUDENT)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].studentCount").value(nullValue()))
                .andExpect(jsonPath("$.data[0].problems", hasSize(1)))
                .andExpect(jsonPath("$.data[0].problems[0].id").value(problemId))
                .andExpect(jsonPath("$.data[0].problems[0].testcaseCount").value(2))
                .andExpect(jsonPath("$.data[0].problems[0].submittedStudentCount").value(nullValue()))
                .andExpect(jsonPath("$.data[0].problems[0].mySubmission").hasJsonPath());
    }

    @Test
    void 목록_문제는_자기_과제에만_붙고_문제가_없는_과제는_빈_배열이다() throws Exception {
        long problemId = saveProblem(json(valid()));
        // 마감이 더 이른 과제를 하나 더 만든다. 마감순이라 이 과제가 먼저 온다.
        Long emptyAssignmentId = assignmentRepository.save(Assignment.create(courseId, "1주차 과제",
                LocalDateTime.parse("2099-11-14T23:59:00").atZone(SEOUL).toInstant())).getId();

        list(PROFESSOR, Role.PROFESSOR)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(2)))
                .andExpect(jsonPath("$.data[0].id").value(emptyAssignmentId))
                .andExpect(jsonPath("$.data[0].problems", hasSize(0)))
                .andExpect(jsonPath("$.data[1].id").value(assignmentId))
                .andExpect(jsonPath("$.data[1].problems", hasSize(1)))
                .andExpect(jsonPath("$.data[1].problems[0].id").value(problemId));
    }

    @Test
    void 목록_다른_수업의_문제는_섞이지_않는다() throws Exception {
        saveProblem(json(valid()));
        Course other = courseRepository.save(Course.create(OTHER_PROFESSOR, "알고리즘", "2026-2", "AL-TEST-02"));
        Long otherAssignmentId = assignmentRepository.save(Assignment.create(other.getId(), "다른 수업 과제",
                LocalDateTime.parse(DUE_AT).atZone(SEOUL).toInstant())).getId();
        create(OTHER_PROFESSOR, Role.PROFESSOR, otherAssignmentId, with("title", "\"다른 수업 문제\""))
                .andExpect(status().isCreated());

        list(PROFESSOR, Role.PROFESSOR)
                .andExpect(jsonPath("$.data", hasSize(1)))
                .andExpect(jsonPath("$.data[0].problems", hasSize(1)))
                .andExpect(jsonPath("$.data[0].problems[0].title").value("괄호 문자열 검사"));
        mvc.perform(auth(get("/api/v1/courses/{id}/assignments", other.getId()), OTHER_PROFESSOR, Role.PROFESSOR))
                .andExpect(jsonPath("$.data[0].problems", hasSize(1)))
                .andExpect(jsonPath("$.data[0].problems[0].title").value("다른 수업 문제"));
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
        // 형식이 깨진 토큰, 다른 키로 서명한 토큰
        String forged = new JwtProvider("another-secret-another-secret-another-secret", 3600)
                .createAccessToken(PROFESSOR, Role.PROFESSOR);
        for (String token : new String[]{"not-a-token", forged}) {
            for (MockHttpServletRequestBuilder request : allEndpoints()) {
                expectError(mvc.perform(request.header("Authorization", "Bearer " + token)), 401, "AUTH-001")
                        .andExpect(jsonPath("$.message").value("유효하지 않은 토큰입니다"));
            }
        }
    }

    @Test
    void 세_API_모두_만료된_토큰이면_AUTH_002() throws Exception {
        JwtProvider expired = new JwtProvider(jwtSecret, -60);
        Role[] roles = {Role.PROFESSOR, Role.STUDENT, Role.PROFESSOR};
        long[] users = {PROFESSOR, STUDENT, PROFESSOR};
        MockHttpServletRequestBuilder[] requests = allEndpoints();
        for (int i = 0; i < requests.length; i++) {
            String token = expired.createAccessToken(users[i], roles[i]);
            expectError(mvc.perform(requests[i].header("Authorization", "Bearer " + token)), 401, "AUTH-002")
                    .andExpect(jsonPath("$.message").value("만료된 토큰입니다"));
        }
    }

    // ---------- helpers ----------

    /** 문제 등록, 학생 상세, 교수 상세 순서. 토큰은 붙이지 않는다. */
    private MockHttpServletRequestBuilder[] allEndpoints() {
        return new MockHttpServletRequestBuilder[]{
                post("/api/v1/professor/assignments/{id}/problems", assignmentId)
                        .contentType(MediaType.APPLICATION_JSON).content(json(valid())),
                get("/api/v1/problems/{id}", 1),
                get("/api/v1/professor/problems/{id}", 1)
        };
    }

    private ResultActions create(long userId, Role role, Long assignmentId, String json) throws Exception {
        return mvc.perform(auth(post("/api/v1/professor/assignments/{id}/problems", assignmentId), userId, role)
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private ResultActions studentGet(long userId, Role role, long problemId) throws Exception {
        return mvc.perform(auth(get("/api/v1/problems/{id}", problemId), userId, role));
    }

    private ResultActions professorGet(long userId, Role role, long problemId) throws Exception {
        return mvc.perform(auth(get("/api/v1/professor/problems/{id}", problemId), userId, role));
    }

    private ResultActions list(long userId, Role role) throws Exception {
        return mvc.perform(auth(get("/api/v1/courses/{id}/assignments", courseId), userId, role));
    }

    /** 응시 제한 설정을 준 과제를 새로 만들고, 그 과제에 문제를 등록해 id를 돌려준다. */
    private long saveProblemWithSettings(boolean fullscreen, boolean paste, boolean activity) throws Exception {
        assignmentId = assignmentRepository.save(Assignment.create(courseId, "응시 제한 과제",
                LocalDateTime.parse(DUE_AT).atZone(SEOUL).toInstant(), fullscreen, paste, activity)).getId();
        return saveProblem(json(valid()));
    }

    /** 담당 교수로 문제를 등록하고 id를 돌려준다. */
    private long saveProblem(String json) throws Exception {
        String response = create(PROFESSOR, Role.PROFESSOR, assignmentId, json)
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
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
                .andExpect(jsonPath("$.path").isString())
                .andExpect(jsonPath("$.errors").hasJsonPath());
    }

    /** 명세 4-1의 요청 예시. 값은 JSON 조각 그대로 둔다. */
    private static Map<String, String> valid() {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("title", "\"괄호 문자열 검사\"");
        fields.put("description", "\"괄호로 이루어진 문자열이 올바른지 판단하라.\"");
        fields.put("inputFormat", "\"첫 줄에 괄호 문자열 S\"");
        fields.put("outputFormat", "\"올바르면 YES, 아니면 NO\"");
        fields.put("timeLimitMs", "1000");
        fields.put("memoryLimitMb", "128");
        fields.put("resubmitAllowed", "true");
        fields.put("testcases", "[{\"input\":\"()\",\"expectedOutput\":\"YES\",\"isPublic\":true},"
                + "{\"input\":\")(\",\"expectedOutput\":\"NO\",\"isPublic\":false}]");
        return fields;
    }

    private static String with(String field, String rawJson) {
        Map<String, String> fields = valid();
        fields.put(field, rawJson);
        return json(fields);
    }

    private static String without(String field) {
        Map<String, String> fields = valid();
        fields.remove(field);
        return json(fields);
    }

    private static String json(Map<String, String> fields) {
        return fields.entrySet().stream()
                .map(e -> "\"" + e.getKey() + "\":" + e.getValue())
                .collect(Collectors.joining(",", "{", "}"));
    }
}
