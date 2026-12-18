package com.autota.server.domain.assignment;

import com.autota.server.domain.assignment.entity.Assignment;
import com.autota.server.domain.assignment.repository.AssignmentRepository;
import com.autota.server.domain.auth.jwt.JwtProvider;
import com.autota.server.domain.course.entity.Course;
import com.autota.server.domain.course.entity.Enrollment;
import com.autota.server.domain.course.repository.CourseRepository;
import com.autota.server.domain.course.repository.EnrollmentRepository;
import com.autota.server.domain.user.entity.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * API 명세서(도메인별) 3. assignment 대조 테스트. 보안 필터부터 DB까지 실제 빈으로 돈다(DB만 H2).
 * users 테이블에 FK가 없어 사용자 행 없이 토큰의 id만으로 검증한다.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:assignment;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class AssignmentApiTest {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final long PROFESSOR = 1L, OTHER_PROFESSOR = 2L, STUDENT = 10L, OTHER_STUDENT = 11L, ADMIN = 99L;

    @Autowired WebApplicationContext context;
    @Autowired JwtProvider jwtProvider;
    @Autowired CourseRepository courseRepository;
    @Autowired EnrollmentRepository enrollmentRepository;
    @Autowired AssignmentRepository assignmentRepository;

    MockMvc mvc;
    Long courseId;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        assignmentRepository.deleteAll();
        enrollmentRepository.deleteAll();
        courseRepository.deleteAll();
        Course course = courseRepository.save(Course.create(PROFESSOR, "자료구조", "2026-2", "DS-TEST-01"));
        enrollmentRepository.save(Enrollment.create(course, STUDENT));
        courseId = course.getId();
    }

    // ---------- 3-2. 과제 생성 ----------

    @Test
    void 과제생성_명세_예시_요청은_201과_명세_응답을_돌려준다() throws Exception {
        create(PROFESSOR, Role.PROFESSOR, courseId, "{\"title\":\"2주차 과제\",\"dueAt\":\"2099-11-21T23:59:00\"}")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.code").value("COMMON-201"))
                .andExpect(jsonPath("$.message").value("요청에 성공했습니다."))
                .andExpect(jsonPath("$.data.id").isNumber())
                .andExpect(jsonPath("$.data.courseId").value(courseId))
                .andExpect(jsonPath("$.data.title").value("2주차 과제"))
                .andExpect(jsonPath("$.data.dueAt").value("2099-11-21T23:59:00"))
                .andExpect(jsonPath("$.data.problemCount").value(0))
                // 응시 제한 3개는 생략하면 false
                .andExpect(jsonPath("$.data.fullscreenRequired").value(false))
                .andExpect(jsonPath("$.data.pasteBlocked").value(false))
                .andExpect(jsonPath("$.data.activityLogged").value(false))
                .andExpect(jsonPath("$.data.length()").value(8));
    }

    @Test
    void 과제생성_응시_제한_설정은_저장되고_목록에서_학생과_교수_모두에게_온다() throws Exception {
        create(PROFESSOR, Role.PROFESSOR, courseId, "{\"title\":\"2주차 과제\",\"dueAt\":\"2099-11-21T23:59:00\","
                + "\"fullscreenRequired\":true,\"pasteBlocked\":null,\"activityLogged\":true}")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.fullscreenRequired").value(true))
                .andExpect(jsonPath("$.data.pasteBlocked").value(false))
                .andExpect(jsonPath("$.data.activityLogged").value(true));

        for (ResultActions listed : new ResultActions[]{
                list(PROFESSOR, Role.PROFESSOR, courseId), list(STUDENT, Role.STUDENT, courseId)}) {
            listed.andExpect(jsonPath("$.data[0].fullscreenRequired").value(true))
                    .andExpect(jsonPath("$.data[0].pasteBlocked").value(false))
                    .andExpect(jsonPath("$.data[0].activityLogged").value(true));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"true\"", "1", "\"yes\"", "\"\"", "{}"})
    void 과제생성_응시_제한_설정이_Boolean이_아니면_400이고_errors는_null(String value) throws Exception {
        expectError(create(PROFESSOR, Role.PROFESSOR, courseId,
                "{\"title\":\"2주차 과제\",\"dueAt\":\"2099-11-21T23:59:00\",\"activityLogged\":" + value + "}"),
                400, "COMMON-400")
                .andExpect(jsonPath("$.errors").value(nullValue()));
    }

    @Test
    void 과제생성_과제명_100자는_받고_101자는_400() throws Exception {
        create(PROFESSOR, Role.PROFESSOR, courseId, body("가".repeat(100), "2099-11-21T23:59:00"))
                .andExpect(status().isCreated());
        expectError(create(PROFESSOR, Role.PROFESSOR, courseId, body("가".repeat(101), "2099-11-21T23:59:00")),
                400, "COMMON-400")
                .andExpect(jsonPath("$.errors[*].field").value(hasItem("title")));
    }

    @Test
    void 과제생성_과제명_누락은_400이고_errors가_있다() throws Exception {
        expectError(create(PROFESSOR, Role.PROFESSOR, courseId, "{\"dueAt\":\"2099-11-21T23:59:00\"}"),
                400, "COMMON-400")
                .andExpect(jsonPath("$.message").value("입력값이 올바르지 않습니다"))
                .andExpect(jsonPath("$.errors[*].field").value(hasItem("title")))
                .andExpect(jsonPath("$.errors[0].reason").isString())
                .andExpect(jsonPath("$.errors[0].rejectedValue").hasJsonPath());
    }

    @Test
    void 과제생성_마감이_현재_이전이면_400이고_errors가_있다() throws Exception {
        expectError(create(PROFESSOR, Role.PROFESSOR, courseId, body("2주차 과제", "2020-01-01T00:00:00")),
                400, "COMMON-400")
                .andExpect(jsonPath("$.errors[*].field").value(hasItem("dueAt")));
    }

    @Test
    void 과제생성_마감_누락은_400() throws Exception {
        expectError(create(PROFESSOR, Role.PROFESSOR, courseId, "{\"title\":\"2주차 과제\"}"), 400, "COMMON-400")
                .andExpect(jsonPath("$.errors[*].field").value(hasItem("dueAt")));
    }

    /** 명세 형식(초까지·오프셋 없음)만 받는다. Z는 JS toISOString()이 만드는 형식이라 조용히 통과하면 9시간 어긋난다. */
    @ParameterizedTest
    @ValueSource(strings = {
            "2099-11-21T14:59:00.000Z", // UTC 표기
            "2099-11-21T23:59:00+09:00", // 오프셋
            "2099-11-21T23:59", // 초 없음
            "2099-11-21T23:59:00.123", // 소수 초
            "2099-02-30T10:00:00", // 없는 날짜
            "2099-11-21T24:00:00" // 없는 시각
    })
    void 과제생성_마감_형식이_명세와_다르면_400(String dueAt) throws Exception {
        expectError(create(PROFESSOR, Role.PROFESSOR, courseId, body("2주차 과제", dueAt)), 400, "COMMON-400");
    }

    @Test
    void 과제생성_교수가_아니면_COMMON_403() throws Exception {
        String body = body("2주차 과제", "2099-11-21T23:59:00");
        expectError(create(STUDENT, Role.STUDENT, courseId, body), 403, "COMMON-403")
                .andExpect(jsonPath("$.message").value("권한이 없습니다"));
        expectError(create(ADMIN, Role.ADMIN, courseId, body), 403, "COMMON-403");
    }

    @Test
    void 과제생성_다른_교수의_수업이면_COURSE_004() throws Exception {
        expectError(create(OTHER_PROFESSOR, Role.PROFESSOR, courseId, body("2주차 과제", "2099-11-21T23:59:00")),
                403, "COURSE-004")
                .andExpect(jsonPath("$.message").value("해당 수업에 대한 권한이 없습니다"));
    }

    @Test
    void 과제생성_수업이_없으면_COURSE_001() throws Exception {
        expectError(create(PROFESSOR, Role.PROFESSOR, 999_999L, body("2주차 과제", "2099-11-21T23:59:00")),
                404, "COURSE-001")
                .andExpect(jsonPath("$.message").value("수업을 찾을 수 없습니다"))
                .andExpect(jsonPath("$.path").value("/api/v1/professor/courses/999999/assignments"))
                .andExpect(jsonPath("$.timestamp").isString())
                .andExpect(jsonPath("$.errors").value(nullValue()));
    }

    @Test
    void 과제생성_토큰이_없으면_COMMON_401() throws Exception {
        expectError(mvc.perform(post("/api/v1/professor/courses/{id}/assignments", courseId)
                        .contentType(MediaType.APPLICATION_JSON).content(body("2주차 과제", "2099-11-21T23:59:00"))),
                401, "COMMON-401");
    }

    // ---------- 3-1. 과제·문제 목록 조회 ----------

    @Test
    void 목록_교수는_마감순으로_받고_studentCount에_참여_학생_수가_온다() throws Exception {
        saveAssignment("늦은 과제", "2026-12-05T23:59:00");
        saveAssignment("이른 과제", "2026-11-21T23:59:00");

        list(PROFESSOR, Role.PROFESSOR, courseId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.code").value("COMMON-200"))
                .andExpect(jsonPath("$.message").value("요청에 성공했습니다."))
                .andExpect(jsonPath("$.data", hasSize(2)))
                .andExpect(jsonPath("$.data[0].id").isNumber())
                .andExpect(jsonPath("$.data[0].title").value("이른 과제"))
                .andExpect(jsonPath("$.data[0].dueAt").value("2026-11-21T23:59:00"))
                .andExpect(jsonPath("$.data[0].studentCount").value(1))
                .andExpect(jsonPath("$.data[0].problems").isArray())
                .andExpect(jsonPath("$.data[0].fullscreenRequired").value(false))
                .andExpect(jsonPath("$.data[0].length()").value(10))
                .andExpect(jsonPath("$.data[1].title").value("늦은 과제"));
    }

    @Test
    void 목록_학생은_studentCount가_빠지지_않고_null로_온다() throws Exception {
        saveAssignment("2주차 과제", "2026-11-21T23:59:00");

        list(STUDENT, Role.STUDENT, courseId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(1)))
                .andExpect(jsonPath("$.data[0].studentCount").hasJsonPath())
                .andExpect(jsonPath("$.data[0].studentCount").value(nullValue()))
                .andExpect(jsonPath("$.data[0].problems").isArray());
    }

    @Test
    void 목록_과제가_없으면_빈_배열() throws Exception {
        list(PROFESSOR, Role.PROFESSOR, courseId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(0)));
    }

    @Test
    void 목록_참여하지_않은_학생과_다른_교수는_COURSE_004() throws Exception {
        expectError(list(OTHER_STUDENT, Role.STUDENT, courseId), 403, "COURSE-004");
        expectError(list(OTHER_PROFESSOR, Role.PROFESSOR, courseId), 403, "COURSE-004");
    }

    @Test
    void 목록_관리자는_COMMON_403() throws Exception {
        expectError(list(ADMIN, Role.ADMIN, courseId), 403, "COMMON-403");
    }

    @Test
    void 목록_수업이_없으면_COURSE_001() throws Exception {
        expectError(list(STUDENT, Role.STUDENT, 999_999L), 404, "COURSE-001");
    }

    @Test
    void 목록_토큰이_없으면_COMMON_401() throws Exception {
        expectError(mvc.perform(get("/api/v1/courses/{id}/assignments", courseId)), 401, "COMMON-401");
    }

    // ---------- 2-1. 내 수업 목록의 assignmentCount ----------

    @Test
    void 내수업목록_assignmentCount는_그_수업의_실제_과제_수다() throws Exception {
        saveAssignment("1주차 과제", "2026-11-21T23:59:00");
        saveAssignment("2주차 과제", "2026-11-28T23:59:00");
        Course empty = courseRepository.save(Course.create(PROFESSOR, "알고리즘", "2026-1", "AL-TEST-02"));

        // 최근 학기 순: 자료구조(2026-2, 과제 2개) → 알고리즘(2026-1, 과제 0개)
        mvc.perform(auth(get("/api/v1/courses/me"), PROFESSOR, Role.PROFESSOR))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(2)))
                .andExpect(jsonPath("$.data[0].id").value(courseId))
                .andExpect(jsonPath("$.data[0].assignmentCount").value(2))
                .andExpect(jsonPath("$.data[1].id").value(empty.getId()))
                .andExpect(jsonPath("$.data[1].assignmentCount").value(0));

        // 학생에게도 같은 값이 온다
        mvc.perform(auth(get("/api/v1/courses/me"), STUDENT, Role.STUDENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(1)))
                .andExpect(jsonPath("$.data[0].assignmentCount").value(2));
    }

    // ---------- helpers ----------

    private ResultActions create(long userId, Role role, Long courseId, String json) throws Exception {
        return mvc.perform(auth(post("/api/v1/professor/courses/{id}/assignments", courseId), userId, role)
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private ResultActions list(long userId, Role role, Long courseId) throws Exception {
        return mvc.perform(auth(get("/api/v1/courses/{id}/assignments", courseId), userId, role));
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

    private void saveAssignment(String title, String dueAtSeoul) {
        assignmentRepository.save(Assignment.create(courseId, title,
                LocalDateTime.parse(dueAtSeoul).atZone(SEOUL).toInstant()));
    }

    private static String body(String title, String dueAt) {
        return "{\"title\":\"" + title + "\",\"dueAt\":\"" + dueAt + "\"}";
    }
}
