package com.autota.server.domain;

import com.autota.server.domain.assignment.entity.Assignment;
import com.autota.server.domain.assignment.repository.AssignmentRepository;
import com.autota.server.domain.auth.jwt.JwtProvider;
import com.autota.server.domain.course.entity.Course;
import com.autota.server.domain.course.entity.Enrollment;
import com.autota.server.domain.course.repository.CourseRepository;
import com.autota.server.domain.course.repository.EnrollmentRepository;
import com.autota.server.domain.submission.messaging.JudgeResultListener;
import com.autota.server.domain.user.entity.Role;
import com.jayway.jsonpath.JsonPath;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** pytest 문제(PROB-09, SUB-05)의 등록부터 제출 결과 조회까지. DB는 H2, RabbitMQ는 mock, Python은 실제로 띄운다. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:pytest-problem;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class PytestProblemApiTest {
    private static final long PROFESSOR = 1L, STUDENT = 10L, OUTSIDER = 12L;
    private static final String PUBLIC = "from solution import add\n\ndef test_b():\n    assert add(1, 2) == 3\n\n"
            + "def test_a():\n    assert add(0, 0) == 0\n";
    private static final String HIDDEN = "from solution import add\n\ndef test_a():\n    assert add(7, 70) == 77\n\n"
            + "def test_secret():\n    assert add(5, 6) == 11\n";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired WebApplicationContext context;
    @Autowired JwtProvider jwtProvider;
    @Autowired JdbcTemplate jdbc;
    @Autowired CourseRepository courseRepository;
    @Autowired EnrollmentRepository enrollmentRepository;
    @Autowired AssignmentRepository assignmentRepository;
    @Autowired JudgeResultListener judgeResultListener;
    @MockitoBean RabbitTemplate rabbitTemplate;

    MockMvc mvc;
    Long courseId;
    Long assignmentId;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        doAnswer(inv -> {
            inv.getArgument(3, CorrelationData.class).getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbitTemplate).send(any(), any(), any(Message.class), any(CorrelationData.class));
        for (String table : List.of("run_case_results", "runs", "scores", "submission_case_results", "judge_failures",
                "submissions", "testcases", "testcase_groups", "problems", "assignments", "enrollments", "courses")) {
            jdbc.update("delete from " + table);
        }
        Course course = courseRepository.save(Course.create(PROFESSOR, "자료구조", "2026-2", "DS-TEST-01"));
        courseId = course.getId();
        enrollmentRepository.save(Enrollment.create(course, STUDENT));
        assignmentId = assignmentRepository.save(Assignment.create(courseId, "2주차 과제",
                Instant.parse("2099-11-21T14:59:00Z"))).getId();
    }

    // ---------- 등록 ----------

    @Test
    void 등록하면_공개_파일부터_정의_순서대로_케이스가_된다() throws Exception {
        String response = create(pytest(PUBLIC, HIDDEN))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.judgeMode").value("PYTEST"))
                .andExpect(jsonPath("$.data.testcaseCount").value(4))
                .andReturn().getResponse().getContentAsString();

        send(get("/api/v1/professor/problems/{id}", id(response)), PROFESSOR, Role.PROFESSOR)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.judgeMode").value("PYTEST"))
                .andExpect(jsonPath("$.data.publicTestCode").value(PUBLIC))
                .andExpect(jsonPath("$.data.hiddenTestCode").value(HIDDEN))
                .andExpect(jsonPath("$.data.testcases[*].no").value(contains(1, 2, 3, 4)))
                .andExpect(jsonPath("$.data.testcases[*].name")
                        .value(contains("test_b", "test_a", "test_a", "test_secret")))
                .andExpect(jsonPath("$.data.testcases[*].isPublic").value(contains(true, true, false, false)))
                .andExpect(jsonPath("$.data.testcases[*].input").value(everyItem(nullValue())))
                .andExpect(jsonPath("$.data.testcases[*].expectedOutput").value(everyItem(nullValue())));
    }

    @Test
    void 학생_상세에는_비공개_테스트_코드와_함수가_없다() throws Exception {
        long problemId = saveProblem();

        String body = send(get("/api/v1/problems/{id}", problemId), STUDENT, Role.STUDENT)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.judgeMode").value("PYTEST"))
                .andExpect(jsonPath("$.data.publicTestCode").value(PUBLIC))
                .andExpect(jsonPath("$.data.testcases[*].name").value(contains("test_b", "test_a")))
                .andExpect(jsonPath("$.data.testcases[0].input").value(nullValue()))
                .andExpect(jsonPath("$.data.totalTestcaseCount").value(4))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).doesNotContain("hiddenTestCode").doesNotContain("test_secret").doesNotContain("70");
    }

    @Test
    void 한쪽_파일만_있어도_되고_빈_파일은_없는_것으로_본다() throws Exception {
        create(pytest(PUBLIC, null)).andExpect(status().isCreated()).andExpect(jsonPath("$.data.testcaseCount").value(2));
        create(pytest("  \n", HIDDEN)).andExpect(status().isCreated()).andExpect(jsonPath("$.data.testcaseCount").value(2));
        Map<String, Object> noFunctionInOne = pytest("x = 1\n", HIDDEN);
        noFunctionInOne.put("testcases", List.of());
        create(noFunctionInOne).andExpect(status().isCreated()).andExpect(jsonPath("$.data.testcaseCount").value(2));
    }

    @Test
    void 목록에_채점_방식과_함수_수가_나온다() throws Exception {
        saveProblem();

        send(get("/api/v1/courses/{id}/assignments", courseId), STUDENT, Role.STUDENT)
                .andExpect(jsonPath("$.data[0].problems[0].judgeMode").value("PYTEST"))
                .andExpect(jsonPath("$.data[0].problems[0].testcaseCount").value(4));
    }

    static Stream<Arguments> invalid() {
        List<Map<String, Object>> cases = List.of(Map.of("input", "", "expectedOutput", "", "isPublic", true));
        String big = PUBLIC + "#" + "a".repeat(65536 - PUBLIC.length());   // 65537바이트
        return Stream.of(
                Arguments.of("테스트 코드 없음", change(null, null), "publicTestCode"),
                Arguments.of("빈 테스트 코드뿐", change("", " \n"), "publicTestCode"),
                Arguments.of("PYTEST에 테스트케이스", change(PUBLIC, null, "testcases", cases), "testcases"),
                Arguments.of("STDIO에 테스트케이스 없음", change(null, null, "judgeMode", "STDIO"), "testcases"),
                Arguments.of("STDIO에 공개 테스트 코드",
                        change(PUBLIC, null, "judgeMode", "STDIO", "testcases", cases), "publicTestCode"),
                Arguments.of("방식을 생략하고 비공개 테스트 코드",
                        change(null, HIDDEN, "judgeMode", null, "testcases", cases), "hiddenTestCode"),
                Arguments.of("함수 없음", change("x = 1", "y = 1"), "publicTestCode"),
                Arguments.of("비공개 파일뿐인데 함수 없음", change(null, "y = 1"), "hiddenTestCode"),
                Arguments.of("비공개 파일 문법 오류", change(PUBLIC, "def test_a(:"), "hiddenTestCode"),
                Arguments.of("이름 겹침", change(PUBLIC + PUBLIC, null), "publicTestCode"),
                Arguments.of("64KB 초과", change(null, big), "hiddenTestCode"),
                Arguments.of("시간 제한 하한", change(PUBLIC, null, "timeLimitMs", 1999), "timeLimitMs"),
                Arguments.of("메모리 제한 하한", change(PUBLIC, null, "memoryLimitMb", 127), "memoryLimitMb"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalid")
    void 등록할_수_없는_요청은_그_필드의_400이고_저장하지_않는다(String name, Map<String, Object> request, String field)
            throws Exception {
        create(request)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("COMMON-400"))
                .andExpect(jsonPath("$.errors.length()").value(1))
                .andExpect(jsonPath("$.errors[0].field").value(field))
                .andExpect(jsonPath("$.errors[0].reason").isNotEmpty());
        for (String table : List.of("problems", "testcase_groups", "testcases")) {
            assertThat(jdbc.queryForObject("select count(*) from " + table, Long.class)).isZero();
        }
    }

    @Test
    void 테스트_코드_64KB는_받고_모르는_방식은_errors가_null이다() throws Exception {
        create(pytest(PUBLIC + "#" + "a".repeat(65535 - PUBLIC.length()), null)).andExpect(status().isCreated());
        create(change(PUBLIC, null, "judgeMode", "X"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors").value(nullValue()));
    }

    // ---------- 제출 ----------

    @Test
    void 제출하면_계약_예시와_같은_모양의_요청을_보낸다() throws Exception {
        long problemId = saveProblem();

        submit(problemId);

        JsonNode sent = sentRequest();
        JsonNode example = JSON.readTree(Path.of("..", "contracts", "examples", "judge-request-pytest.json"));
        assertThat(fields(sent)).containsExactlyInAnyOrderElementsOf(fields(example));
        assertThat(fields(sent.get("testcases").get(0)))
                .containsExactlyInAnyOrderElementsOf(fields(example.get("testcases").get(0)));
        assertThat(sent.get("judgeMode").asString()).isEqualTo("PYTEST");
        assertThat(sent.get("publicTestCode").asString()).isEqualTo(PUBLIC);
        assertThat(sent.get("hiddenTestCode").asString()).isEqualTo(HIDDEN);
        assertThat(sent.get("testcases").get(3)).isEqualTo(JSON.readTree(
                "{\"no\":4,\"input\":\"\",\"expectedOutput\":\"\",\"name\":\"test_secret\",\"isPublic\":false}"));
    }

    @Test
    void 입출력_비교_문제의_요청은_STDIO이고_테스트_코드가_없다() throws Exception {
        submit(saveStdioProblem());

        JsonNode sent = sentRequest();
        assertThat(sent.get("judgeMode").asString()).isEqualTo("STDIO");
        assertThat(sent.get("publicTestCode").isNull()).isTrue();
        assertThat(sent.get("testcases").get(0)).isEqualTo(JSON.readTree(
                "{\"no\":1,\"input\":\"1\",\"expectedOutput\":\"2\",\"name\":null,\"isPublic\":true}"));
    }

    @Test
    void 결과는_마감_전에는_공개_함수만_마감_뒤에는_모두_나온다() throws Exception {
        long submissionId = submit(saveProblem());
        judged(submissionId);

        String before = mine(submissionId)
                .andExpect(jsonPath("$.data.judgeMode").value("PYTEST"))
                .andExpect(jsonPath("$.data.testcases[*].name").value(contains("test_b", "test_a")))
                .andExpect(jsonPath("$.data.testcases[0].actualOutput").value(""))
                .andExpect(jsonPath("$.data.testcases[1].actualOutput").value("AssertionError: assert 1 == 0"))
                .andExpect(jsonPath("$.data.testcases[1].input").value(nullValue()))
                .andExpect(jsonPath("$.data.hiddenTotal").value(2))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(before).doesNotContain("test_secret").doesNotContain("HIDDEN-MESSAGE")
                .doesNotContain("TestCode").doesNotContain("tamper");

        jdbc.update("update assignments set due_at = ?", OffsetDateTime.now(ZoneOffset.UTC).minusHours(1));
        String after = mine(submissionId)
                .andExpect(jsonPath("$.data.testcases[3].name").value("test_secret"))
                .andExpect(jsonPath("$.data.testcases[3].actualOutput").value("HIDDEN-MESSAGE"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(after).doesNotContain("TestCode").doesNotContain("tamper");
    }

    @Test
    void 교수에게는_함수_이름과_변조_의심이_나온다() throws Exception {
        long problemId = saveProblem();
        long submissionId = submit(problemId);
        judged(submissionId);

        send(get("/api/v1/professor/submissions/{id}", submissionId), PROFESSOR, Role.PROFESSOR)
                .andExpect(jsonPath("$.data.testcases[3].name").value("test_secret"))
                .andExpect(jsonPath("$.data.autoScore").value(25.0));
        send(get("/api/v1/professor/submissions/{id}/activity", submissionId), PROFESSOR, Role.PROFESSOR)
                .andExpect(jsonPath("$.data.tamperSuspected").value(true));
    }

    // ---------- 코드 실행 ----------

    @Test
    void 코드_실행은_RUN_003이고_아무것도_남기지_않는다() throws Exception {
        long problemId = saveProblem();

        run(STUDENT, problemId).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RUN-003"))
                .andExpect(jsonPath("$.message").value("코드 실행을 지원하지 않는 문제입니다"));
        run(OUTSIDER, problemId).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("COURSE-004"));
        verify(rabbitTemplate, never()).send(any(), any(), any(Message.class), any(CorrelationData.class));
        // 거절된 요청은 5초 제한에 세지 않는다.
        run(STUDENT, saveStdioProblem()).andExpect(status().isAccepted());
    }

    // ---------- helpers ----------

    private static Map<String, Object> pytest(String publicCode, String hiddenCode) {
        Map<String, Object> request = new HashMap<>(Map.of("title", "두 수의 합", "description", "설명",
                "inputFormat", "add(a, b)", "outputFormat", "a + b", "timeLimitMs", 2000, "memoryLimitMb", 128,
                "resubmitAllowed", true, "judgeMode", "PYTEST"));
        request.put("publicTestCode", publicCode);
        request.put("hiddenTestCode", hiddenCode);
        return request;
    }

    private static Map<String, Object> change(String publicCode, String hiddenCode, Object... fields) {
        Map<String, Object> request = pytest(publicCode, hiddenCode);
        for (int i = 0; i < fields.length; i += 2) {
            request.put((String) fields[i], fields[i + 1]);
        }
        return request;
    }

    private static List<String> fields(JsonNode node) {
        return List.copyOf(node.propertyNames());
    }

    private static long id(String response) {
        return ((Number) JsonPath.read(response, "$.data.id")).longValue();
    }

    private ResultActions send(MockHttpServletRequestBuilder request, long userId, Role role) throws Exception {
        return mvc.perform(request.header("Authorization", "Bearer " + jwtProvider.createAccessToken(userId, role)));
    }

    private ResultActions create(Map<String, Object> request) throws Exception {
        return send(post("/api/v1/professor/assignments/{id}/problems", assignmentId)
                .contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsBytes(request)), PROFESSOR, Role.PROFESSOR);
    }

    private long saveProblem() throws Exception {
        return id(create(pytest(PUBLIC, HIDDEN)).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
    }

    private long saveStdioProblem() throws Exception {
        Map<String, Object> request = change(null, null, "judgeMode", "STDIO",
                "testcases", List.of(Map.of("input", "1", "expectedOutput", "2", "isPublic", true)));
        return id(create(request).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
    }

    private long submit(long problemId) throws Exception {
        return id(send(post("/api/v1/problems/{id}/submissions", problemId).contentType(MediaType.APPLICATION_JSON)
                .content("{\"code\":\"def add(a, b): return 3\"}"), STUDENT, Role.STUDENT)
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString());
    }

    private ResultActions run(long userId, long problemId) throws Exception {
        return send(post("/api/v1/problems/{id}/runs", problemId).contentType(MediaType.APPLICATION_JSON)
                .content("{\"code\":\"x\"}"), userId, Role.STUDENT);
    }

    private ResultActions mine(long submissionId) throws Exception {
        return send(get("/api/v1/submissions/me/{id}", submissionId), STUDENT, Role.STUDENT).andExpect(status().isOk());
    }

    private JsonNode sentRequest() {
        ArgumentCaptor<Message> message = ArgumentCaptor.forClass(Message.class);
        verify(rabbitTemplate).send(eq(""), eq("judge.queue"), message.capture(), any(CorrelationData.class));
        return JSON.readTree(message.getValue().getBody());
    }

    /** 워커가 보낸 결과를 반영한다. 1번만 통과하고 나머지는 틀렸다. */
    private void judged(long submissionId) throws Exception {
        MessageProperties properties = new MessageProperties();
        properties.setType("JudgeResult");
        String cases = String.join(",", Arrays.asList(
                "{\"no\":1,\"verdict\":\"AC\",\"cpuTimeMs\":500,\"memoryKb\":36000,\"actualOutput\":\"\"}",
                "{\"no\":2,\"verdict\":\"WA\",\"cpuTimeMs\":500,\"memoryKb\":36000,"
                        + "\"actualOutput\":\"AssertionError: assert 1 == 0\"}",
                "{\"no\":3,\"verdict\":\"WA\",\"cpuTimeMs\":500,\"memoryKb\":36000,\"actualOutput\":\"HIDDEN-MESSAGE\"}",
                "{\"no\":4,\"verdict\":\"WA\",\"cpuTimeMs\":500,\"memoryKb\":36000,\"actualOutput\":\"HIDDEN-MESSAGE\"}"));
        judgeResultListener.onResult(new Message(("{\"submissionId\":" + submissionId + ",\"status\":\"DONE\","
                + "\"attempt\":1,\"workerId\":\"w\",\"judgedAt\":\"2026-12-16T06:08:04Z\",\"verdict\":\"WA\",\"cases\":["
                + cases + "],\"tamperSuspected\":true}").getBytes(StandardCharsets.UTF_8), properties), mock(Channel.class));
    }
}
