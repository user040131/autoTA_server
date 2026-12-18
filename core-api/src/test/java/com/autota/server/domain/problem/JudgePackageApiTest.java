package com.autota.server.domain.problem;

import com.autota.server.domain.auth.jwt.JwtProvider;
import com.autota.server.domain.user.entity.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 채점 환경 패키지 조회(PROB-10) API 테스트. 보안 필터까지 실제 빈으로 돈다(DB만 H2).
 * 바깥 클래스는 저장소에 든 설정값(application.yml) 그대로, 안쪽 클래스는 패키지를 넣은 설정으로 돈다.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:judge-package;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class JudgePackageApiTest {
    private static final String URL = "/api/v1/judge-packages";

    @Autowired WebApplicationContext context;
    @Autowired JwtProvider jwtProvider;

    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    @Test
    void 학생과_교수는_채점_환경의_Python_버전을_조회한다() throws Exception {
        for (Role role : new Role[]{Role.STUDENT, Role.PROFESSOR}) {
            request(mvc, role)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.code").value("COMMON-200"))
                    .andExpect(jsonPath("$.data.pythonVersion").value("3.12"));   // judge-image의 FROM python:3.12-slim
        }
    }

    @Test
    void 채점_이미지에_설치한_패키지가_나온다() throws Exception {
        request(mvc, Role.STUDENT)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.packages.length()").value(1))
                .andExpect(jsonPath("$.data.packages[0].name").value("pytest"))
                .andExpect(jsonPath("$.data.packages[0].version").value("9.2.0"));
    }

    @Test
    void 관리자는_COMMON_403() throws Exception {
        expectError(request(mvc, Role.ADMIN), 403, "COMMON-403");
    }

    @Test
    void 토큰이_없으면_COMMON_401() throws Exception {
        expectError(mvc.perform(get(URL)), 401, "COMMON-401");
    }

    @Test
    void Swagger에_설명과_예시가_나온다() throws Exception {
        String api = "$.paths['" + URL + "'].get";
        mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath(api + ".tags[0]").value("문제"))
                .andExpect(jsonPath(api + ".summary").value("채점 환경 패키지 조회"))
                .andExpect(jsonPath(api + ".description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.JudgePackagesResponse.properties.pythonVersion.example")
                        .value("3.12"))
                .andExpect(jsonPath("$.components.schemas.JudgePackage.properties.name.example").value("numpy"))
                .andExpect(jsonPath("$.components.schemas.JudgePackage.properties.version.example").value("2.1.3"));
    }

    @Nested
    @TestPropertySource(properties = {
            "judge-image.packages[0].name=numpy", "judge-image.packages[0].version=2.1.3",
            "judge-image.packages[1].name=pandas", "judge-image.packages[1].version=2.2.3"
    })
    class 패키지를_설정하면 {
        /** 이 클래스의 설정으로 뜬 컨텍스트. 바깥 클래스의 mvc를 쓰지 않는다. */
        @Autowired WebApplicationContext configured;

        @Test
        void 이름과_버전이_설정한_순서대로_나온다() throws Exception {
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(configured).apply(springSecurity()).build();

            request(mvc, Role.PROFESSOR)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.pythonVersion").value("3.12"))
                    .andExpect(jsonPath("$.data.packages[*].name").value(contains("numpy", "pandas")))
                    .andExpect(jsonPath("$.data.packages[*].version").value(contains("2.1.3", "2.2.3")));
        }
    }

    // ---------- 헬퍼 ----------

    private ResultActions request(MockMvc mvc, Role role) throws Exception {
        return mvc.perform(get(URL).header("Authorization", "Bearer " + jwtProvider.createAccessToken(1L, role)));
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
