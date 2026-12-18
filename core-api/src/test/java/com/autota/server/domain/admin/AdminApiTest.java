package com.autota.server.domain.admin;

import com.autota.server.domain.auth.jwt.JwtProvider;
import com.autota.server.domain.submission.entity.Submission;
import com.autota.server.domain.submission.repository.SubmissionRepository;
import com.autota.server.domain.user.entity.Role;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.QueueInformation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * API 명세서(도메인별) 6. admin 대조 테스트. 보안 필터부터 DB까지 실제 빈으로 돈다(DB만 H2, RabbitMQ는 mock).
 * "명세_" 로 시작하는 테스트는 judge_failures·submissions 데이터를 읽어야 통과한다.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:admin;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class AdminApiTest {
    private static final String FAILURES = "/api/v1/admin/judge-failures";
    private static final String STATUS = "/api/v1/admin/status";

    @Autowired WebApplicationContext context;
    @Autowired JwtProvider jwtProvider;
    @Autowired JdbcTemplate jdbc;
    @Autowired SubmissionRepository submissionRepository;
    @MockitoBean AmqpAdmin amqpAdmin;
    @Value("${jwt.secret}") String jwtSecret;

    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        for (String table : List.of("submission_case_results", "judge_failures", "submissions")) {
            jdbc.update("delete from " + table);
        }
    }

    // ---------- 6-1. 채점 실패 이력 ----------

    @Test
    void 실패_이력은_기본값_page1_size20으로_나온다() throws Exception {
        call(FAILURES, Role.ADMIN)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.code").value("COMMON-200"))
                .andExpect(jsonPath("$.data.items").isArray())
                .andExpect(jsonPath("$.data.items", hasSize(0)))
                .andExpect(jsonPath("$.data.page").value(1))
                .andExpect(jsonPath("$.data.size").value(20))
                .andExpect(jsonPath("$.data.totalCount").value(0));
    }

    @ParameterizedTest
    @CsvSource({
            "page=1&size=1, 1, 1",
            "page=1&size=100, 1, 100",
            "page=3&size=100, 3, 100",
            "page=2147483647, 2147483647, 20",
            "size=50, 1, 50",
            // 값이 빈 파라미터는 없는 것으로 보고 기본값을 쓴다
            "page=&size=, 1, 20",
            "unknown=1, 1, 20",
    })
    void 범위_안의_page와_size는_그대로_돌려준다(String query, int page, int size) throws Exception {
        call(FAILURES + "?" + query, Role.ADMIN)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.page").value(page))
                .andExpect(jsonPath("$.data.size").value(size));
    }

    @ParameterizedTest
    @CsvSource({
            "page=0, page, page는 1 이상이어야 합니다",
            "page=-1, page, page는 1 이상이어야 합니다",
            "page=-2147483648, page, page는 1 이상이어야 합니다",
            "size=0, size, size는 1 이상이어야 합니다",
            "size=-5, size, size는 1 이상이어야 합니다",
            "size=101, size, size는 100 이하여야 합니다",
            "size=2147483647, size, size는 100 이하여야 합니다",
            "page=abc, page, 값의 형식이 올바르지 않습니다",
            "size=abc, size, 값의 형식이 올바르지 않습니다",
            "page=1.5, page, 값의 형식이 올바르지 않습니다",
            "size=1e2, size, 값의 형식이 올바르지 않습니다",
            // int 범위를 넘는 값
            "page=2147483648, page, 값의 형식이 올바르지 않습니다",
            "size=99999999999, size, 값의 형식이 올바르지 않습니다",
    })
    void page와_size가_범위_밖이면_400과_errors(String query, String field, String reason) throws Exception {
        call(FAILURES + "?" + query, Role.ADMIN)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value("COMMON-400"))
                .andExpect(jsonPath("$.data").value((Object) null))
                .andExpect(jsonPath("$.path").value(FAILURES))
                .andExpect(jsonPath("$.errors", hasSize(1)))
                // "getJudgeFailures.page"가 아니라 파라미터 이름만 온다
                .andExpect(jsonPath("$.errors[0].field").value(field))
                .andExpect(jsonPath("$.errors[0].reason").value(reason));
    }

    @Test
    void page와_size가_둘_다_틀리면_errors가_둘_다_온다() throws Exception {
        call(FAILURES + "?page=0&size=101", Role.ADMIN)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors", hasSize(2)))
                .andExpect(jsonPath("$.errors[*].field", containsInAnyOrder("page", "size")))
                .andExpect(jsonPath("$.errors[*].rejectedValue", containsInAnyOrder(0, 101)));
    }

    @Test
    void 명세_실패_이력은_judge_failures를_최신순으로_페이지에_담는다() throws Exception {
        Instant base = Instant.parse("2026-11-07T05:50:12Z"); // 한국 시간 14:50:12
        long oldest = saveFailure(12L, base.minus(2, ChronoUnit.HOURS), "internal: worker crashed", 3);
        long newest = saveFailure(12L, base, "Job timeout: pod not scheduled within 60s", 3);
        long middle = saveFailure(13L, base.minus(1, ChronoUnit.HOURS), "delivery_limit", 2);
        // 판정 RE는 학생 코드 오류라 실패 이력이 아니다
        long re = submissionRepository.save(Submission.create(12L, 10L, "1/0")).getId();
        jdbc.update("update submissions set status = 'DONE', verdict = 'RE', judged_at = ? where id = ?",
                base.atOffset(ZoneOffset.UTC), re);

        call(FAILURES, Role.ADMIN)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalCount").value(3))
                .andExpect(jsonPath("$.data.items", hasSize(3)))
                .andExpect(jsonPath("$.data.items[0].submissionId").value(newest))
                .andExpect(jsonPath("$.data.items[0].problemId").value(12))
                .andExpect(jsonPath("$.data.items[0].failedAt").value("2026-11-07T14:50:12"))
                .andExpect(jsonPath("$.data.items[0].reason").value("Job timeout: pod not scheduled within 60s"))
                .andExpect(jsonPath("$.data.items[0].retryCount").value(3))
                .andExpect(jsonPath("$.data.items[1].submissionId").value(middle))
                .andExpect(jsonPath("$.data.items[1].problemId").value(13))
                .andExpect(jsonPath("$.data.items[1].retryCount").value(2))
                .andExpect(jsonPath("$.data.items[2].submissionId").value(oldest));

        call(FAILURES + "?page=2&size=2", Role.ADMIN)
                .andExpect(jsonPath("$.data.totalCount").value(3))
                .andExpect(jsonPath("$.data.items", hasSize(1)))
                .andExpect(jsonPath("$.data.items[0].submissionId").value(oldest));

        // 마지막 페이지를 넘어가면 빈 목록이고 전체 건수는 그대로다
        call(FAILURES + "?page=3&size=2", Role.ADMIN)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalCount").value(3))
                .andExpect(jsonPath("$.data.items", hasSize(0)));
    }

    // ---------- 6-2. 시스템 현황 ----------

    @Test
    void 현황은_큐_수치와_워커_수를_내리고_없는_큐는_0이다() throws Exception {
        given(amqpAdmin.getQueueInfo("judge.queue")).willReturn(new QueueInformation("judge.queue", 12, 2));
        given(amqpAdmin.getQueueInfo("result.queue")).willReturn(new QueueInformation("result.queue", 1, 1));

        call(STATUS, Role.ADMIN)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("COMMON-200"))
                .andExpect(jsonPath("$.data.queues", hasSize(3)))
                .andExpect(jsonPath("$.data.queues[0].name").value("judge.queue"))
                .andExpect(jsonPath("$.data.queues[0].ready").value(12))
                .andExpect(jsonPath("$.data.queues[0].unacked").value((Object) null))
                .andExpect(jsonPath("$.data.queues[1].name").value("lint.queue"))
                .andExpect(jsonPath("$.data.queues[1].ready").value(0))
                .andExpect(jsonPath("$.data.queues[2].name").value("result.queue"))
                .andExpect(jsonPath("$.data.queues[2].ready").value(1))
                .andExpect(jsonPath("$.data.workers.judge").value(2))
                .andExpect(jsonPath("$.data.workers.lint").value(0))
                .andExpect(jsonPath("$.data.todayJudged").value(0))
                .andExpect(jsonPath("$.data.avgJudgeTimeMs").value((Object) null));
    }

    @Test
    void 큐가_셋_다_있으면_lint_수치도_나오고_result_소비자는_워커에_안_들어간다() throws Exception {
        given(amqpAdmin.getQueueInfo("judge.queue")).willReturn(new QueueInformation("judge.queue", 0, 4));
        given(amqpAdmin.getQueueInfo("lint.queue")).willReturn(new QueueInformation("lint.queue", 7, 1));
        given(amqpAdmin.getQueueInfo("result.queue")).willReturn(new QueueInformation("result.queue", 3, 9));

        call(STATUS, Role.ADMIN)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.queues[*].name",
                        org.hamcrest.Matchers.contains("judge.queue", "lint.queue", "result.queue")))
                .andExpect(jsonPath("$.data.queues[*].ready", org.hamcrest.Matchers.contains(0, 7, 3)))
                .andExpect(jsonPath("$.data.queues[1].unacked").value((Object) null))
                .andExpect(jsonPath("$.data.queues[2].unacked").value((Object) null))
                .andExpect(jsonPath("$.data.workers.judge").value(4))
                .andExpect(jsonPath("$.data.workers.lint").value(1))
                // workers에는 judge·lint 둘뿐이다
                .andExpect(jsonPath("$.data.workers.length()").value(2));
    }

    @Test
    void 큐가_하나도_없어도_200이고_전부_0이다() throws Exception {
        // mock 기본값이 null = 없는 큐
        call(STATUS + "?page=0&size=999", Role.ADMIN) // 현황은 쿼리를 보지 않는다
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.queues", hasSize(3)))
                .andExpect(jsonPath("$.data.queues[*].ready", org.hamcrest.Matchers.contains(0, 0, 0)))
                .andExpect(jsonPath("$.data.workers.judge").value(0))
                .andExpect(jsonPath("$.data.workers.lint").value(0));
    }

    @Test
    void RabbitMQ에_못_붙으면_COMMON_500이고_내부_메시지를_노출하지_않는다() throws Exception {
        given(amqpAdmin.getQueueInfo(anyString()))
                .willThrow(new AmqpConnectException(new ConnectException("Connection refused: rabbit-internal:5672")));

        call(STATUS, Role.ADMIN)
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value("COMMON-500"))
                .andExpect(jsonPath("$.data").value((Object) null))
                .andExpect(jsonPath("$.errors").value((Object) null))
                .andExpect(content().string(not(containsString("rabbit-internal"))));
    }

    @Test
    void 명세_현황은_오늘_채점_수와_최근_1시간_평균_채점_시간을_내린다() throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        saveJudged(now.minusMillis(2000), now);                          // 2초 걸림
        saveJudged(now.minusMillis(4000), now);                          // 4초 걸림
        saveJudged(now.minus(50, ChronoUnit.HOURS), now.minus(49, ChronoUnit.HOURS)); // 그저께. 둘 다에서 빠진다
        submissionRepository.save(Submission.create(12L, 10L, "print(1)")); // PENDING. 채점 전

        call(STATUS, Role.ADMIN)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.todayJudged").value(2))
                .andExpect(jsonPath("$.data.avgJudgeTimeMs").value(3000));
    }

    // ---------- 인증 · 권한 ----------

    @Test
    void 관리자가_아니면_403이고_토큰이_없으면_401() throws Exception {
        for (String path : new String[]{FAILURES, STATUS}) {
            for (Role role : new Role[]{Role.STUDENT, Role.PROFESSOR}) {
                call(path, role)
                        .andExpect(status().isForbidden())
                        .andExpect(jsonPath("$.success").value(false))
                        .andExpect(jsonPath("$.code").value("COMMON-403"))
                        .andExpect(jsonPath("$.data").value((Object) null))
                        .andExpect(jsonPath("$.errors").value((Object) null))
                        .andExpect(jsonPath("$.path").value(path))
                        .andExpect(jsonPath("$.timestamp", matchesPattern("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}")));
            }
            mvc.perform(get(path))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("COMMON-401"));
        }
    }

    @Test
    void 권한_검사가_입력_검증보다_먼저다() throws Exception {
        // 학생에게 400을 주면 관리자 API의 파라미터 규칙이 새어 나간다
        call(FAILURES + "?page=0&size=abc", Role.STUDENT).andExpect(status().isForbidden());
        mvc.perform(get(FAILURES + "?page=0")).andExpect(status().isUnauthorized());
    }

    @Test
    void 토큰이_잘못되면_401이고_사유별_코드가_온다() throws Exception {
        String expired = new JwtProvider(jwtSecret, -60).createAccessToken(1L, Role.ADMIN);
        String otherKey = new JwtProvider("another-secret-another-secret-0123456789", 3600)
                .createAccessToken(1L, Role.ADMIN);
        String valid = jwtProvider.createAccessToken(1L, Role.ADMIN);

        for (String path : new String[]{FAILURES, STATUS}) {
            withHeader(path, "Bearer " + expired).andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("AUTH-002"));
            for (String bad : new String[]{
                    otherKey,                                // 다른 키로 서명
                    valid.substring(0, valid.length() - 2),  // 서명이 잘림
                    "not-a-jwt", "",
                    token("1", "SUPERADMIN"),                // 없는 역할
                    token("1", "admin"),                     // 대소문자가 다른 역할
                    token("1", null),                        // 역할 없음
                    token("abc", "ADMIN"),                   // 숫자가 아닌 사용자 id
            }) {
                withHeader(path, "Bearer " + bad).andExpect(status().isUnauthorized())
                        .andExpect(jsonPath("$.code").value("AUTH-001"));
            }
            // Bearer 형식이 아니면 토큰이 없는 것으로 본다
            for (String header : new String[]{valid, "bearer " + valid, "Basic " + valid, "Bearer"}) {
                withHeader(path, header).andExpect(status().isUnauthorized())
                        .andExpect(jsonPath("$.code").value("COMMON-401"));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "PATCH", "DELETE"})
    void 조회_전용이라_다른_메서드는_관리자도_COMMON_400이고_다른_역할은_403(String method) throws Exception {
        for (String path : new String[]{FAILURES, STATUS}) {
            mvc.perform(request(HttpMethod.valueOf(method), path).header("Authorization", bearer(Role.ADMIN)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("COMMON-400"));
            mvc.perform(request(HttpMethod.valueOf(method), path).header("Authorization", bearer(Role.STUDENT)))
                    .andExpect(status().isForbidden());
            mvc.perform(request(HttpMethod.valueOf(method), path)).andExpect(status().isUnauthorized());
        }
    }

    @Test
    void 없는_관리자_경로는_관리자에게_COMMON_400_다른_역할에게는_403() throws Exception {
        for (String path : new String[]{"/api/v1/admin", "/api/v1/admin/users", "/api/v1/admin/status/extra",
                "/api/v1/admin/judge-failures/1"}) {
            call(path, Role.ADMIN).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("COMMON-400"));
            call(path, Role.PROFESSOR).andExpect(status().isForbidden());
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
        }
    }

    @Test
    void 관리자는_학생_교수_API를_쓸_수_없다() throws Exception {
        for (String path : new String[]{"/api/v1/courses/me", "/api/v1/problems/1", "/api/v1/submissions/me/1",
                "/api/v1/professor/problems/1"}) {
            call(path, Role.ADMIN).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("COMMON-403"));
        }
    }

    // ---------- 도우미 ----------

    private ResultActions call(String path, Role role) throws Exception {
        return withHeader(path, bearer(role));
    }

    private ResultActions withHeader(String path, String authorization) throws Exception {
        return mvc.perform(get(path).header("Authorization", authorization));
    }

    private String bearer(Role role) {
        return "Bearer " + jwtProvider.createAccessToken(1L, role);
    }

    /** 서버 키로 서명했지만 내용이 이상한 토큰. role이 null이면 claim을 넣지 않는다. */
    private String token(String subject, String role) {
        var builder = Jwts.builder().subject(subject);
        if (role != null) {
            builder.claim("role", role);
        }
        return builder.signWith(Keys.hmacShaKeyFor(jwtSecret.getBytes(StandardCharsets.UTF_8))).compact();
    }

    /** FAILED 제출과 그 judge_failures 행을 만든다. */
    private long saveFailure(long problemId, Instant failedAt, String reason, int retryCount) {
        long id = submissionRepository.save(Submission.create(problemId, 10L, "print(1)")).getId();
        jdbc.update("update submissions set status = 'FAILED', judged_at = ? where id = ?",
                failedAt.atOffset(ZoneOffset.UTC), id);
        jdbc.update("insert into judge_failures (submission_id, retry_count, reason, failed_at) values (?, ?, ?, ?)",
                id, retryCount, reason, failedAt.atOffset(ZoneOffset.UTC));
        return id;
    }

    /** 채점이 끝난(DONE·AC) 제출. */
    private void saveJudged(Instant submittedAt, Instant judgedAt) {
        long id = submissionRepository.save(Submission.create(12L, 10L, "print(1)")).getId();
        jdbc.update("update submissions set status = 'DONE', verdict = 'AC', submitted_at = ?, judged_at = ? where id = ?",
                submittedAt.atOffset(ZoneOffset.UTC), judgedAt.atOffset(ZoneOffset.UTC), id);
    }
}
