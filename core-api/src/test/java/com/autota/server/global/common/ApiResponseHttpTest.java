package com.autota.server.global.common;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/** DB 없이 컨트롤러 + ApiResponseStatusAdvice만 올려 HTTP 상태와 본문을 그대로 본다. */
class ApiResponseHttpTest {
    @RestController
    static class Sample {
        @GetMapping("/ok") ApiResponse<Map<String, Object>> ok() { return ApiResponse.ok(Map.of("id", 7)); }
        @GetMapping("/ok-empty") ApiResponse<Void> okEmpty() { return ApiResponse.ok(); }
        @GetMapping("/created") ApiResponse<Map<String, Object>> created() { return ApiResponse.created(Map.of("id", 7)); }
        @GetMapping("/accepted") ApiResponse<Map<String, Object>> accepted() { return ApiResponse.accepted(Map.of("id", 7)); }
    }

    MockMvc mvc = MockMvcBuilders.standaloneSetup(new Sample()).setControllerAdvice(new ApiResponseStatusAdvice()).build();

    @Test
    void 팩토리마다_HTTP_상태와_본문이_공통_응답_객체대로_나간다() throws Exception {
        check("/ok", 200, "{\"success\":true,\"code\":\"COMMON-200\",\"message\":\"요청에 성공했습니다.\",\"data\":{\"id\":7}}");
        check("/ok-empty", 200, "{\"success\":true,\"code\":\"COMMON-200\",\"message\":\"요청에 성공했습니다.\",\"data\":null}");
        check("/created", 201, "{\"success\":true,\"code\":\"COMMON-201\",\"message\":\"요청에 성공했습니다.\",\"data\":{\"id\":7}}");
        check("/accepted", 202, "{\"success\":true,\"code\":\"COMMON-202\",\"message\":\"요청에 성공했습니다.\",\"data\":{\"id\":7}}");
    }

    private void check(String path, int status, String body) throws Exception {
        MvcResult r = mvc.perform(get(path)).andReturn();
        String actual = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
        System.out.println("RESULT " + path + " -> HTTP " + r.getResponse().getStatus() + " " + actual);
        assertEquals(status, r.getResponse().getStatus());
        assertEquals(body, actual); // 필드 4개, 순서까지 동일. httpStatus 같은 여분 필드가 없어야 한다
    }
}
