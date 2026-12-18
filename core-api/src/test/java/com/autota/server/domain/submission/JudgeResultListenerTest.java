package com.autota.server.domain.submission;

import com.autota.server.domain.assignment.entity.Assignment;
import com.autota.server.domain.assignment.repository.AssignmentRepository;
import com.autota.server.domain.auth.jwt.JwtProvider;
import com.autota.server.domain.course.entity.Course;
import com.autota.server.domain.course.repository.CourseRepository;
import com.autota.server.domain.problem.service.ProblemQueryService;
import com.autota.server.domain.submission.entity.Submission;
import com.autota.server.domain.submission.entity.SubmissionStatus;
import com.autota.server.domain.submission.entity.Verdict;
import com.autota.server.domain.submission.messaging.JudgeResultListener;
import com.autota.server.domain.submission.repository.SubmissionRepository;
import com.autota.server.domain.user.entity.Role;
import com.jayway.jsonpath.JsonPath;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.listener.AbstractMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 채점 결과 수신(SUB-02) 테스트. contracts/README.md의 멱등 규칙과 소비자 공통 규칙을 그대로 확인한다.
 * 브로커 없이 리스너 메서드를 직접 부른다. DB는 H2, 채널만 mock이다.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:judge-result;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class JudgeResultListenerTest {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final long PROFESSOR = 1L, STUDENT = 10L;
    private static final long TAG = 7L;
    private static final String JUDGED_AT = "2026-11-20T06:08:04Z";

    @Autowired WebApplicationContext context;
    @Autowired JwtProvider jwtProvider;
    @Autowired JdbcTemplate jdbc;
    @Autowired CourseRepository courseRepository;
    @Autowired AssignmentRepository assignmentRepository;
    @Autowired SubmissionRepository submissionRepository;
    @Autowired RabbitListenerEndpointRegistry listenerRegistry;
    @Autowired JudgeResultListener listener;
    @MockitoSpyBean ProblemQueryService problemQueryService;

    Channel channel;
    /** 케이스 3개(공개, 비공개, 공개). */
    long problemId;
    /** PENDING 제출. */
    long submissionId;

    @BeforeEach
    void setUp() throws Exception {
        channel = mock(Channel.class);
        for (String table : List.of("scores", "submission_case_results", "judge_failures", "submissions", "testcases",
                "testcase_groups", "problems", "assignments", "enrollments", "courses")) {
            jdbc.update("delete from " + table);
        }
        Course course = courseRepository.save(Course.create(PROFESSOR, "자료구조", "2026-2", "DS-TEST-02"));
        Long assignmentId = assignmentRepository.save(Assignment.create(course.getId(), "2주차 과제",
                LocalDateTime.parse("2099-11-21T23:59:00").atZone(SEOUL).toInstant())).getId();
        problemId = saveProblem(assignmentId);
        submissionId = submissionRepository.save(Submission.create(problemId, STUDENT, "print('YES')")).getId();
    }

    // ---------- 소비 설정 ----------

    @Test
    void result_queue와_judge_dlq를_수동_ack로_소비한다() {
        Map<String, AcknowledgeMode> ackModeByQueue = listenerRegistry.getListenerContainers().stream()
                .map(AbstractMessageListenerContainer.class::cast)
                .collect(java.util.stream.Collectors.toMap(
                        c -> String.join(",", c.getQueueNames()), AbstractMessageListenerContainer::getAcknowledgeMode));

        assertThat(ackModeByQueue).containsOnly(
                Map.entry("result.queue", AcknowledgeMode.MANUAL),
                Map.entry("judge.dlq", AcknowledgeMode.MANUAL),
                Map.entry("run.result.queue", AcknowledgeMode.MANUAL));
    }

    // ---------- JudgeStarted ----------

    @Test
    void JudgeStarted는_PENDING_제출을_RUNNING으로_바꾸고_ack한다() throws Exception {
        listener.onResult(message("JudgeStarted", started(submissionId)), channel);

        assertThat(statusOf(submissionId)).isEqualTo("RUNNING");
        verify(channel).basicAck(TAG, false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"RUNNING", "DONE", "FAILED"})
    void JudgeStarted는_PENDING이_아닌_제출을_건드리지_않는다(String status) throws Exception {
        setStatus(submissionId, status);

        listener.onResult(message("JudgeStarted", started(submissionId)), channel);

        assertThat(statusOf(submissionId)).isEqualTo(status);
        verify(channel).basicAck(TAG, false);
    }

    @Test
    void 없는_제출의_메시지는_ack하고_버린다() throws Exception {
        listener.onResult(message("JudgeStarted", started(999_999L)), channel);
        listener.onResult(message("JudgeResult", done(999_999L)), channel);
        listener.onResult(message("JudgeResult", failed(999_999L)), channel);

        verify(channel, times(3)).basicAck(TAG, false);
        verify(channel, never()).basicReject(anyLong(), anyBoolean());
    }

    // ---------- JudgeResult DONE ----------

    @Test
    void JudgeResult_DONE은_판정과_요약값을_제출에_저장한다() throws Exception {
        listener.onResult(message("JudgeResult", done(submissionId)), channel);

        Submission s = submissionRepository.findById(submissionId).orElseThrow();
        assertThat(s.getStatus()).isEqualTo(SubmissionStatus.DONE);
        assertThat(s.getVerdict()).isEqualTo(Verdict.WA);
        assertThat(s.getCpuTimeMs()).isEqualTo(21);          // 케이스 중 최댓값
        assertThat(s.getMemoryKb()).isEqualTo(14540);        // 케이스 중 최댓값
        assertThat(s.getPassedCount()).isEqualTo(2);
        assertThat(s.getHiddenPassedCount()).isEqualTo(1);   // 2번(비공개)이 AC
        assertThat(s.getJudgedAt()).isEqualTo(Instant.parse(JUDGED_AT));   // 메시지의 UTC 시각 그대로
        verify(channel).basicAck(TAG, false);
    }

    @Test
    void JudgeResult_DONE은_케이스_결과를_문제의_케이스_번호에_맞춰_저장한다() throws Exception {
        listener.onResult(message("JudgeResult", done(submissionId)), channel);

        assertThat(caseResults(submissionId)).containsExactly(
                Map.of("NO", 1, "VERDICT", "AC", "CPU", 20, "MEM", 14540, "OUT", "YES\n"),
                Map.of("NO", 2, "VERDICT", "AC", "CPU", 18, "MEM", 14512, "OUT", "NO\n"),
                Map.of("NO", 3, "VERDICT", "WA", "CPU", 21, "MEM", 14520, "OUT", "YES\n"));
    }

    @Test
    void JudgeResult의_변조_의심을_저장하고_없으면_null로_둔다() throws Exception {
        long other = submissionRepository.save(Submission.create(problemId, STUDENT, "x")).getId();

        listener.onResult(message("JudgeResult", done(submissionId)
                .replace("\"cases\":", "\"tamperSuspected\":true,\"cases\":")), channel);
        listener.onResult(message("JudgeResult", done(other)), channel);

        assertThat(submissionRepository.findById(submissionId).orElseThrow().getTamperSuspected()).isTrue();
        assertThat(submissionRepository.findById(other).orElseThrow().getTamperSuspected()).isNull();
    }

    @Test
    void JudgeResult_DONE은_RUNNING인_제출에도_반영된다() throws Exception {
        setStatus(submissionId, "RUNNING");

        listener.onResult(message("JudgeResult", done(submissionId)), channel);

        assertThat(statusOf(submissionId)).isEqualTo("DONE");
    }

    @Test
    void JudgeResult_DONE이_두_번_와도_한_번만_반영하고_둘_다_ack한다() throws Exception {
        listener.onResult(message("JudgeResult", done(submissionId)), channel);
        listener.onResult(message("JudgeResult", done(submissionId).replace("\"WA\"", "\"RE\"")), channel);

        assertThat(submissionRepository.findById(submissionId).orElseThrow().getVerdict()).isEqualTo(Verdict.WA);
        assertThat(caseResults(submissionId)).hasSize(3);
        verify(channel, times(2)).basicAck(TAG, false);
    }

    @Test
    void JudgeResult_DONE의_SKIPPED_케이스는_측정값_없이_저장한다() throws Exception {
        String json = "{\"submissionId\":" + submissionId + ",\"status\":\"DONE\",\"attempt\":1,"
                + "\"workerId\":\"w\",\"judgedAt\":\"" + JUDGED_AT + "\",\"verdict\":\"RE\",\"cases\":["
                + "{\"no\":1,\"verdict\":\"RE\",\"cpuTimeMs\":30,\"memoryKb\":15000,\"actualOutput\":\"\"},"
                + "{\"no\":2,\"verdict\":\"SKIPPED\"},{\"no\":3,\"verdict\":\"SKIPPED\"}]}";

        listener.onResult(message("JudgeResult", json), channel);

        Submission s = submissionRepository.findById(submissionId).orElseThrow();
        assertThat(s.getVerdict()).isEqualTo(Verdict.RE);
        assertThat(s.getPassedCount()).isZero();
        assertThat(s.getHiddenPassedCount()).isZero();
        assertThat(s.getCpuTimeMs()).isEqualTo(30);
        assertThat(jdbc.queryForObject("select count(*) from submission_case_results where submission_id = ?"
                + " and verdict = 'SKIPPED' and cpu_time_ms is null and memory_kb is null and actual_output is null",
                Integer.class, submissionId)).isEqualTo(2);
    }

    @Test
    void 계약에_없는_필드가_있어도_반영한다() throws Exception {
        String json = done(submissionId).replaceFirst("\\{", "{\"newField\":{\"a\":1},");

        listener.onResult(message("JudgeResult", json), channel);

        assertThat(statusOf(submissionId)).isEqualTo("DONE");
        verify(channel).basicAck(TAG, false);
    }

    // ---------- 자동 점수 ----------

    @Test
    void JudgeResult_DONE은_통과_비율로_자동_점수를_저장한다() throws Exception {
        listener.onResult(message("JudgeResult", done(submissionId)), channel);   // 3개 중 2개 통과

        assertThat(autoScores(submissionId)).containsExactly(new BigDecimal("66.67"));
    }

    @Test
    void 모든_케이스를_통과하면_자동_점수는_100점이다() throws Exception {
        listener.onResult(message("JudgeResult", done(submissionId).replace("\"WA\"", "\"AC\"")), channel);

        assertThat(autoScores(submissionId)).containsExactly(new BigDecimal("100.00"));
    }

    @Test
    void 통과한_케이스가_없으면_자동_점수는_0점이다() throws Exception {
        listener.onResult(message("JudgeResult", done(submissionId).replace("\"AC\"", "\"RE\"")), channel);

        assertThat(autoScores(submissionId)).containsExactly(new BigDecimal("0.00"));
    }

    @Test
    void 같은_결과가_두_번_와도_점수는_한_행이다() throws Exception {
        listener.onResult(message("JudgeResult", done(submissionId)), channel);
        listener.onResult(message("JudgeResult", done(submissionId)), channel);

        assertThat(autoScores(submissionId)).hasSize(1);
    }

    @Test
    void JudgeResult_FAILED는_점수를_만들지_않는다() throws Exception {
        listener.onResult(message("JudgeResult", failed(submissionId)), channel);

        assertThat(count("scores")).isZero();
    }

    @Test
    void FAILED_뒤에_온_DONE에도_점수가_생긴다() throws Exception {
        listener.onResult(message("JudgeResult", failed(submissionId)), channel);

        listener.onResult(message("JudgeResult", done(submissionId)), channel);

        assertThat(autoScores(submissionId)).containsExactly(new BigDecimal("66.67"));
    }

    // ---------- JudgeResult FAILED ----------

    @Test
    void JudgeResult_FAILED는_제출을_FAILED로_바꾸고_실패_이력을_남긴다() throws Exception {
        listener.onResult(message("JudgeResult", failed(submissionId)), channel);

        Submission s = submissionRepository.findById(submissionId).orElseThrow();
        assertThat(s.getStatus()).isEqualTo(SubmissionStatus.FAILED);
        assertThat(s.getVerdict()).isNull();
        assertThat(s.getJudgedAt()).isNotNull();
        assertThat(jdbc.queryForMap("select retry_count, reason from judge_failures where submission_id = ?",
                submissionId)).containsEntry("RETRY_COUNT", 3)   // attempt 4 = 재시도 3회
                .containsEntry("REASON", "SCHEDULE_TIMEOUT: Job autota-judge-339 not scheduled within 60s");
        verify(channel).basicAck(TAG, false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DONE", "FAILED"})
    void JudgeResult_FAILED는_이미_끝난_제출을_건드리지_않는다(String status) throws Exception {
        setStatus(submissionId, status);

        listener.onResult(message("JudgeResult", failed(submissionId)), channel);

        assertThat(statusOf(submissionId)).isEqualTo(status);
        assertThat(count("judge_failures")).isZero();
        verify(channel).basicAck(TAG, false);
    }

    @Test
    void FAILED_뒤에_온_DONE은_덮어쓰고_실패_이력을_지운다() throws Exception {
        listener.onResult(message("JudgeResult", failed(submissionId)), channel);

        listener.onResult(message("JudgeResult", done(submissionId)), channel);

        assertThat(statusOf(submissionId)).isEqualTo("DONE");
        assertThat(caseResults(submissionId)).hasSize(3);
        assertThat(count("judge_failures")).isZero();
    }

    // ---------- judge.dlq ----------

    @Test
    void judge_dlq_메시지는_제출을_FAILED로_바꾸고_dead_letter_사유를_남긴다() throws Exception {
        setStatus(submissionId, "RUNNING");

        listener.onDeadLetter(deadLetter(submissionId), channel);

        assertThat(statusOf(submissionId)).isEqualTo("FAILED");
        assertThat(jdbc.queryForMap("select retry_count, reason from judge_failures where submission_id = ?",
                submissionId)).containsEntry("RETRY_COUNT", 3)   // 실패한 전달 4회 = 재시도 3회
                .containsEntry("REASON", "delivery_limit");
        verify(channel).basicAck(TAG, false);
    }

    @Test
    void judge_dlq에서_되돌려진_메시지도_재시도_횟수는_3을_넘지_않는다() throws Exception {
        Message message = deadLetter(submissionId);
        // core-api가 반영하지 못해 judge.dlq로 두 번 되돌린 뒤의 전달. 되돌릴 때마다 같은 헤더가 오른다.
        message.getMessageProperties().setHeader("x-delivery-count", 6L);

        listener.onDeadLetter(message, channel);

        assertThat(jdbc.queryForMap("select retry_count from judge_failures where submission_id = ?", submissionId))
                .containsEntry("RETRY_COUNT", 3);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DONE", "FAILED"})
    void judge_dlq_메시지는_이미_끝난_제출을_건드리지_않는다(String status) throws Exception {
        setStatus(submissionId, status);

        listener.onDeadLetter(deadLetter(submissionId), channel);

        assertThat(statusOf(submissionId)).isEqualTo(status);
        assertThat(count("judge_failures")).isZero();
        verify(channel).basicAck(TAG, false);
    }

    @Test
    void judge_dlq_메시지에_제출_번호가_없으면_requeue_없이_거절한다() throws Exception {
        MessageProperties props = new MessageProperties();
        props.setDeliveryTag(TAG);

        listener.onDeadLetter(new Message("{\"code\":\"print(1)\"}".getBytes(StandardCharsets.UTF_8), props), channel);

        verify(channel).basicReject(TAG, false);
        verify(channel, never()).basicAck(anyLong(), anyBoolean());
    }

    // ---------- 거절 ----------

    @ParameterizedTest
    @MethodSource("invalidMessages")
    void 형식이_틀린_메시지는_requeue_없이_거절하고_제출을_건드리지_않는다(String type, String json) throws Exception {
        listener.onResult(message(type, json.replace("$ID", String.valueOf(submissionId))), channel);

        verify(channel).basicReject(TAG, false);
        verify(channel, never()).basicAck(anyLong(), anyBoolean());
        assertThat(statusOf(submissionId)).isEqualTo("PENDING");
    }

    static Stream<Arguments> invalidMessages() {
        String head = "{\"submissionId\":$ID,\"attempt\":1,\"workerId\":\"w\",\"judgedAt\":\"" + JUDGED_AT + "\",";
        return Stream.of(
                Arguments.of("JudgeStarted", "{"),                                  // 깨진 JSON
                Arguments.of("JudgeStarted", "null"),
                Arguments.of("JudgeStarted", "{\"attempt\":1}"),                    // submissionId 없음
                Arguments.of("JudgeResult", head + "\"status\":\"DONE\",\"verdict\":\"AC\"}"),      // cases 없음
                Arguments.of("JudgeResult", head + "\"status\":\"DONE\",\"verdict\":\"AC\",\"cases\":[]}"),
                Arguments.of("JudgeResult", head + "\"status\":\"DONE\","
                        + "\"cases\":[{\"no\":1,\"verdict\":\"AC\"}]}"),                            // verdict 없음
                Arguments.of("JudgeResult", head + "\"status\":\"DONE\",\"verdict\":\"AC\","
                        + "\"cases\":[{\"verdict\":\"AC\"}]}"),                                    // 케이스 번호 없음
                Arguments.of("JudgeResult", head + "\"status\":\"FAILED\"}"),                       // error 없음
                Arguments.of("JudgeResult", head + "\"status\":\"WEIRD\"}"),                        // 모르는 상태
                Arguments.of("JudgeResult", head + "\"verdict\":\"AC\"}"),                          // status 없음
                Arguments.of("LintResult", "{\"submissionId\":$ID}"),                               // 아직 받지 않는 종류
                Arguments.of(null, "{\"submissionId\":$ID}"));                                      // type 속성 없음
    }

    @Test
    void 반영하다_실패하면_requeue로_돌려보내고_아무것도_남기지_않는다() throws Exception {
        doThrow(new IllegalStateException("DB 장애")).when(problemQueryService).getJudgeInfo(problemId);

        listener.onResult(message("JudgeResult", done(submissionId)), channel);

        verify(channel).basicReject(TAG, true);
        verify(channel, never()).basicAck(anyLong(), anyBoolean());
        assertThat(statusOf(submissionId)).isEqualTo("PENDING");
        assertThat(caseResults(submissionId)).isEmpty();
    }

    // ---------- 헬퍼 ----------

    private static Message message(String type, String json) {
        MessageProperties props = new MessageProperties();
        props.setType(type);
        props.setDeliveryTag(TAG);
        return new Message(json.getBytes(StandardCharsets.UTF_8), props);
    }

    /** judge.queue에서 한도를 넘겨 dead letter된 채점 요청. 본문은 JudgeRequest 그대로다. */
    private static Message deadLetter(long submissionId) {
        Message message = message("JudgeRequest", "{\"submissionId\":" + submissionId + ",\"problemId\":1,"
                + "\"language\":\"python3.12\",\"code\":\"print('YES')\",\"cpuTimeLimitMs\":1000,"
                + "\"memoryLimitMb\":128,\"testcases\":[{\"no\":1,\"input\":\"()\",\"expectedOutput\":\"YES\"}],"
                + "\"requestedAt\":\"2026-11-20T06:08:00Z\"}");
        message.getMessageProperties().setHeader("x-first-death-reason", "delivery_limit");
        message.getMessageProperties().setHeader("x-delivery-count", 4L);
        return message;
    }

    private static String started(long submissionId) {
        return "{\"submissionId\":" + submissionId + ",\"attempt\":1,\"workerId\":\"judge-worker-7c9d4-x2k1p\","
                + "\"startedAt\":\"2026-11-20T06:08:01Z\"}";
    }

    /** contracts/examples/judge-result-done.json과 같은 모양. 1·2번 AC, 3번 WA. */
    private static String done(long submissionId) {
        return "{\"submissionId\":" + submissionId + ",\"status\":\"DONE\",\"attempt\":1,"
                + "\"workerId\":\"judge-worker-7c9d4-x2k1p\",\"judgedAt\":\"" + JUDGED_AT + "\",\"verdict\":\"WA\","
                + "\"cases\":["
                + "{\"no\":1,\"verdict\":\"AC\",\"cpuTimeMs\":20,\"memoryKb\":14540,\"actualOutput\":\"YES\\n\"},"
                + "{\"no\":2,\"verdict\":\"AC\",\"cpuTimeMs\":18,\"memoryKb\":14512,\"actualOutput\":\"NO\\n\"},"
                + "{\"no\":3,\"verdict\":\"WA\",\"cpuTimeMs\":21,\"memoryKb\":14520,\"actualOutput\":\"YES\\n\"}]}";
    }

    /** contracts/examples/judge-result-failed.json과 같은 모양. */
    private static String failed(long submissionId) {
        return "{\"submissionId\":" + submissionId + ",\"status\":\"FAILED\",\"attempt\":4,"
                + "\"workerId\":\"judge-worker-7c9d4-x2k1p\",\"judgedAt\":\"2026-11-20T05:50:12Z\","
                + "\"error\":{\"code\":\"SCHEDULE_TIMEOUT\","
                + "\"message\":\"Job autota-judge-339 not scheduled within 60s\"}}";
    }

    private String statusOf(long submissionId) {
        return jdbc.queryForObject("select status from submissions where id = ?", String.class, submissionId);
    }

    private void setStatus(long submissionId, String status) {
        jdbc.update("update submissions set status = ? where id = ?", status, submissionId);
    }

    private List<BigDecimal> autoScores(long submissionId) {
        return jdbc.queryForList("select auto_score from scores where submission_id = ?", BigDecimal.class,
                submissionId);
    }

    private int count(String table) {
        return jdbc.queryForObject("select count(*) from " + table, Integer.class);
    }

    /** 케이스 번호순. */
    private List<Map<String, Object>> caseResults(long submissionId) {
        return jdbc.queryForList("select t.order_no as no, r.verdict, r.cpu_time_ms as cpu, r.memory_kb as mem,"
                + " r.actual_output as \"OUT\" from submission_case_results r join testcases t on t.id = r.testcase_id"
                + " where r.submission_id = ? order by t.order_no", submissionId);
    }

    /** 담당 교수로 케이스 3개(공개, 비공개, 공개)짜리 문제를 등록한다. */
    private long saveProblem(Long assignmentId) throws Exception {
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        String json = "{\"title\":\"괄호 문자열 검사\",\"description\":\"설명\",\"inputFormat\":\"입력\","
                + "\"outputFormat\":\"출력\",\"timeLimitMs\":1000,\"memoryLimitMb\":128,"
                + "\"resubmitAllowed\":true,\"testcases\":["
                + "{\"input\":\"()\",\"expectedOutput\":\"YES\",\"isPublic\":true},"
                + "{\"input\":\")(\",\"expectedOutput\":\"NO\",\"isPublic\":false},"
                + "{\"input\":\"(())\",\"expectedOutput\":\"YES\",\"isPublic\":true}]}";
        String response = mvc.perform(post("/api/v1/professor/assignments/{id}/problems", assignmentId)
                        .header("Authorization", "Bearer " + jwtProvider.createAccessToken(PROFESSOR, Role.PROFESSOR))
                        .contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(response, "$.data.id")).longValue();
    }
}
