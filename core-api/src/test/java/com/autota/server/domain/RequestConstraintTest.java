package com.autota.server.domain;

import com.autota.server.domain.auth.jwt.JwtProvider;
import com.autota.server.domain.user.entity.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.hamcrest.Matchers.hasItem;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 요청 DTO에 추가한 제약 확인. 검증은 서비스보다 먼저 돌아서 DB 데이터 없이 400만 본다. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:constraint;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class RequestConstraintTest {
    @Autowired WebApplicationContext context;
    @Autowired JwtProvider jwtProvider;
    @MockitoBean RabbitTemplate rabbitTemplate;

    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    @Test
    void 제출_코드_누락_메시지는_한국어다() throws Exception {
        expect400(send(post("/api/v1/problems/1/submissions"), Role.STUDENT, "{}"), "code")
                .andExpect(jsonPath("$.errors[0].reason").value("코드는 필수입니다"));
    }

    @Test
    void 참여_코드가_16자를_넘으면_400() throws Exception {
        expect400(send(post("/api/v1/enrollments"), Role.STUDENT,
                "{\"joinCode\":\"" + "A".repeat(17) + "\"}"), "joinCode");
    }

    @Test
    void 학기의_N은_1이나_2만_받는다() throws Exception {
        expect400(send(post("/api/v1/professor/courses"), Role.PROFESSOR,
                "{\"name\":\"자료구조\",\"semester\":\"2026-3\"}"), "semester");
        send(post("/api/v1/professor/courses"), Role.PROFESSOR, "{\"name\":\"자료구조\",\"semester\":\"2026-1\"}")
                .andExpect(status().isCreated());
    }

    @Test
    void 로그인_비밀번호가_72자를_넘으면_400() throws Exception {
        expect400(mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"s1@gachon.ac.kr\",\"password\":\"" + "a".repeat(73) + "\"}")), "password");
    }

    @Test
    void 문제_설명과_입출력_형식은_길이_상한이_있다() throws Exception {
        expect400(send(post("/api/v1/professor/assignments/1/problems"), Role.PROFESSOR,
                problem("가".repeat(10001), "입력", "출력", "()")), "description");
        expect400(send(post("/api/v1/professor/assignments/1/problems"), Role.PROFESSOR,
                problem("설명", "가".repeat(2001), "출력", "()")), "inputFormat");
        expect400(send(post("/api/v1/professor/assignments/1/problems"), Role.PROFESSOR,
                problem("설명", "입력", "가".repeat(2001), "()")), "outputFormat");
    }

    @Test
    void 테스트케이스_입력과_기대_출력_합계가_8MB를_넘으면_400이고_8MB는_검증을_통과한다() throws Exception {
        expect400(send(post("/api/v1/professor/assignments/1/problems"), Role.PROFESSOR,
                problem("설명", "입력", "출력", "a".repeat(8 * 1024 * 1024 - 2))), "testcases"); // 기대 출력 "YES" 3바이트 포함
        // 딱 8MB는 검증을 통과해 서비스까지 간다(과제가 없으니 ASSIGNMENT-001).
        send(post("/api/v1/professor/assignments/999999/problems"), Role.PROFESSOR,
                problem("설명", "입력", "출력", "a".repeat(8 * 1024 * 1024 - 3)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ASSIGNMENT-001"));
    }

    private static String problem(String description, String inputFormat, String outputFormat, String input) {
        return "{\"title\":\"문제\",\"description\":\"" + description + "\",\"inputFormat\":\"" + inputFormat
                + "\",\"outputFormat\":\"" + outputFormat + "\",\"timeLimitMs\":1000,\"memoryLimitMb\":128,"
                + "\"resubmitAllowed\":true,\"testcases\":[{\"input\":\"" + input
                + "\",\"expectedOutput\":\"YES\",\"isPublic\":true}]}";
    }

    private ResultActions send(MockHttpServletRequestBuilder request, Role role, String json) throws Exception {
        return mvc.perform(request.header("Authorization", "Bearer " + jwtProvider.createAccessToken(1L, role))
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private ResultActions expect400(ResultActions result, String field) throws Exception {
        return result.andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("COMMON-400"))
                .andExpect(jsonPath("$.errors[*].field").value(hasItem(field)));
    }
}
