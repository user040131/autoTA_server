package com.autota.server.global.exception;

import com.autota.server.global.security.RestAccessDeniedHandler;
import com.autota.server.global.security.RestAuthenticationEntryPoint;
import com.autota.server.global.security.SecurityErrorWriter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 실패를 가상으로 일으켜 실패 응답이 명세(공통 응답 객체 · 에러 코드 전체)대로 나가는지 본다.
 * DB 없이 가짜 컨트롤러 + GlobalExceptionHandler, 그리고 시큐리티 단계의 응답 작성기를 직접 호출한다.
 */
class ErrorResponseTest {
    /** 명세 "에러 코드 전체" 표 22줄을 그대로 옮긴 것. enum이 아니라 이 표와 비교한다. */
    private static final String[][] SPEC = {
            {"400", "COMMON-400", "입력값이 올바르지 않습니다"},
            {"401", "COMMON-401", "인증이 필요합니다"},
            {"403", "COMMON-403", "권한이 없습니다"},
            {"500", "COMMON-500", "서버 오류입니다"},
            {"401", "AUTH-001", "유효하지 않은 토큰입니다"},
            {"401", "AUTH-002", "만료된 토큰입니다"},
            {"401", "AUTH-003", "이메일 또는 비밀번호가 올바르지 않습니다"},
            {"404", "COURSE-001", "수업을 찾을 수 없습니다"},
            {"404", "COURSE-002", "참여 코드에 해당하는 수업이 없습니다"},
            {"409", "COURSE-003", "이미 참여한 수업입니다"},
            {"403", "COURSE-004", "해당 수업에 대한 권한이 없습니다"},
            {"404", "ASSIGNMENT-001", "과제를 찾을 수 없습니다"},
            {"404", "PROBLEM-001", "문제를 찾을 수 없습니다"},
            {"404", "SUBMISSION-001", "제출을 찾을 수 없습니다"},
            {"409", "SUBMISSION-002", "마감이 지났습니다"},
            {"409", "SUBMISSION-003", "재제출할 수 없는 문제입니다"},
            {"400", "SUBMISSION-004", "코드가 너무 큽니다"},
            {"403", "SUBMISSION-005", "해당 제출에 대한 권한이 없습니다"},
            {"404", "RUN-001", "실행 기록을 찾을 수 없습니다"},
            {"403", "RUN-002", "해당 실행에 대한 권한이 없습니다"},
            {"409", "RUN-003", "코드 실행을 지원하지 않는 문제입니다"},
            {"429", "RUN-004", "잠시 후 다시 실행해 주세요"},
    };
    private static final List<String> FIELDS = List.of("success", "code", "message", "data", "timestamp", "path", "errors");
    private static final String BAD_INPUT = "입력값이 올바르지 않습니다";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    record Body(@NotBlank(message = "제목은 필수입니다") String title) {}

    @RestController
    static class Failing {
        @GetMapping("/fail/{code}")
        void fail(@PathVariable String code) {
            for (ErrorCode e : ErrorCode.values()) {
                if (e.getCode().equals(code)) throw new BusinessException(e);
            }
            throw new IllegalArgumentException("ErrorCode enum에 없는 코드: " + code);
        }

        @PostMapping("/valid")
        void valid(@Valid @RequestBody Body body) {}

        @GetMapping("/num/{id}")
        void num(@PathVariable Long id) {}

        @GetMapping("/boom")
        void boom() { throw new IllegalStateException("예상 못 한 오류"); }

        @GetMapping("/denied")
        void denied() { throw new AccessDeniedException("x"); }

        @GetMapping("/unauth")
        void unauth() { throw new BadCredentialsException("x"); }
    }

    MockMvc mvc = MockMvcBuilders.standaloneSetup(new Failing()).setControllerAdvice(new GlobalExceptionHandler()).build();

    @Test
    void 명세의_에러코드_22개가_전부_표대로_나간다() throws Exception {
        assertEquals(SPEC.length, ErrorCode.values().length, "enum의 코드 수가 명세 표(22개)와 다르다");
        for (String[] row : SPEC) {
            Map<String, Object> body = call(get("/fail/" + row[1]), Integer.parseInt(row[0]), row[1], row[2], "/fail/" + row[1]);
            assertNull(body.get("errors"), row[1] + ": 검증 에러가 아니면 errors는 null");
        }
    }

    @Test
    void 필드_검증_실패는_COMMON_400이고_errors에_field_rejectedValue_reason이_온다() throws Exception {
        Map<String, Object> body = call(post("/valid").contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"\"}"),
                400, "COMMON-400", BAD_INPUT, "/valid");
        List<?> errors = (List<?>) body.get("errors");
        assertEquals(1, errors.size());
        Map<?, ?> error = (Map<?, ?>) errors.get(0);
        assertEquals(List.of("field", "rejectedValue", "reason"), new ArrayList<>(error.keySet()));
        assertEquals("title", error.get("field"));
        assertEquals("", error.get("rejectedValue"));
        assertEquals("제목은 필수입니다", error.get("reason"));
    }

    @Test
    void 본문이_깨졌거나_없으면_COMMON_400() throws Exception {
        call(post("/valid").contentType(MediaType.APPLICATION_JSON).content("{깨진 json"), 400, "COMMON-400", BAD_INPUT, "/valid");
        call(post("/valid").contentType(MediaType.APPLICATION_JSON), 400, "COMMON-400", BAD_INPUT, "/valid");
    }

    @Test
    void 경로_변수_타입이_틀리면_COMMON_400이고_errors가_온다() throws Exception {
        Map<String, Object> body = call(get("/num/abc"), 400, "COMMON-400", BAD_INPUT, "/num/abc");
        Map<?, ?> error = (Map<?, ?>) ((List<?>) body.get("errors")).get(0);
        assertEquals("id", error.get("field"));
        assertEquals("abc", error.get("rejectedValue"));
    }

    @Test
    void 예상_못_한_예외는_COMMON_500이고_내부_메시지를_노출하지_않는다() throws Exception {
        Map<String, Object> body = call(get("/boom"), 500, "COMMON-500", "서버 오류입니다", "/boom");
        assertFalse(body.toString().contains("예상 못 한 오류"));
    }

    @Test
    void 지원하지_않는_메서드는_COMMON_400() throws Exception {
        call(post("/boom"), 400, "COMMON-400", BAD_INPUT, "/boom");
    }

    @Test
    void 컨트롤러_안에서_난_인가_인증_실패는_403_401() throws Exception {
        call(get("/denied"), 403, "COMMON-403", "권한이 없습니다", "/denied");
        call(get("/unauth"), 401, "COMMON-401", "인증이 필요합니다", "/unauth");
    }

    @Test
    void 시큐리티_단계_실패도_같은_형식으로_나간다() throws Exception {
        SecurityErrorWriter writer = new SecurityErrorWriter(JSON);
        RestAuthenticationEntryPoint entryPoint = new RestAuthenticationEntryPoint(writer);
        String path = "/api/v1/courses/me";

        // 토큰 없음
        MockHttpServletResponse res = new MockHttpServletResponse();
        entryPoint.commence(request(null), res, new BadCredentialsException("x"));
        verify("security:토큰 없음", res, 401, "COMMON-401", "인증이 필요합니다", path);

        // 유효하지 않은 토큰 / 만료된 토큰 (필터가 사유를 요청 속성에 남긴 경우)
        res = new MockHttpServletResponse();
        entryPoint.commence(request(ErrorCode.INVALID_TOKEN), res, new BadCredentialsException("x"));
        verify("security:잘못된 토큰", res, 401, "AUTH-001", "유효하지 않은 토큰입니다", path);

        res = new MockHttpServletResponse();
        entryPoint.commence(request(ErrorCode.EXPIRED_TOKEN), res, new BadCredentialsException("x"));
        verify("security:만료된 토큰", res, 401, "AUTH-002", "만료된 토큰입니다", path);

        // 역할 불일치
        res = new MockHttpServletResponse();
        new RestAccessDeniedHandler(writer).handle(request(null), res, new AccessDeniedException("x"));
        verify("security:역할 불일치", res, 403, "COMMON-403", "권한이 없습니다", path);
    }

    // ---------- helpers ----------

    private Map<String, Object> call(MockHttpServletRequestBuilder request, int status, String code, String message, String path) throws Exception {
        return verify(path, mvc.perform(request).andReturn().getResponse(), status, code, message, path);
    }

    /** 실패 응답 공통 형식: 필드 7개(순서까지), success=false, data=null, timestamp 형식, path. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> verify(String label, MockHttpServletResponse res, int status, String code, String message, String path) throws Exception {
        String raw = res.getContentAsString(StandardCharsets.UTF_8);
        System.out.println("RESULT " + label + " -> HTTP " + res.getStatus() + " " + raw);
        Map<String, Object> body = JSON.readValue(raw, LinkedHashMap.class);
        assertEquals(status, res.getStatus(), code + ": HTTP 상태");
        assertEquals(FIELDS, new ArrayList<>(body.keySet()), code + ": 필드 7개와 순서");
        assertEquals(false, body.get("success"));
        assertEquals(code, body.get("code"));
        assertEquals(message, body.get("message"));
        assertTrue(body.containsKey("data") && body.get("data") == null, code + ": data는 항상 null");
        assertTrue(((String) body.get("timestamp")).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}"), code + ": timestamp 형식");
        assertEquals(path, body.get("path"));
        assertTrue(body.containsKey("errors"), code + ": errors 키는 항상 있다");
        return body;
    }

    private static MockHttpServletRequest request(ErrorCode reason) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/courses/me");
        if (reason != null) request.setAttribute(RestAuthenticationEntryPoint.AUTH_ERROR_ATTRIBUTE, reason);
        return request;
    }
}
