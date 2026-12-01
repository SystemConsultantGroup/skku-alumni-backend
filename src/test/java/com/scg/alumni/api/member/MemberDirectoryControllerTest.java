package com.scg.alumni.api.member;

import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup;

import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@Transactional
class MemberDirectoryControllerTest {

    @Autowired
    private WebApplicationContext webApplicationContext;

    @Autowired
    private JdbcTemplate jdbc;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        jdbc.update("insert into officer_history_approvals (officer_history_id) select id from officer_histories where user_id = 5 and officer_term_id = 3");
        mockMvc = webAppContextSetup(webApplicationContext).build();
    }

    @Test
    void searchIncludesCurrentOfficersRegardlessOfPayment() throws Exception {
        mockMvc.perform(get("/api/v1/members"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(4)));
    }

    /**
     * 목록의 기본 순서는 직급이 높은 사람부터.
     *
     * <p>박성균은 부회장, 김명륜은 이사다. 가입 순서(id 역순)로 늘어놓으면 이사가
     * 먼저 나온다.
     */
    @Test
    void searchOrdersByOfficerRoleRankByDefault() throws Exception {
        mockMvc.perform(get("/api/v1/members"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].name").value("박성균"))
                .andExpect(jsonPath("$.items[0].officerRoleName").value("부회장"))
                .andExpect(jsonPath("$.items[1].id").value(5))
                .andExpect(jsonPath("$.items[1].officerRoleName").value("이사"));
    }

    /**
     * 직급 순으로 늘어놓아도 다음 쪽이 이어져야 한다.
     *
     * <p>커서는 회원 id 하나뿐이라, 직급 자리를 함께 찾지 못하면 두 번째 쪽이
     * 첫 쪽을 되풀이하거나 통째로 비어 버린다.
     */
    @Test
    void searchContinuesAcrossRolesWithCursor() throws Exception {
        mockMvc.perform(get("/api/v1/members").param("size", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].name").value("박성균"))
                .andExpect(jsonPath("$.hasNext").value(true))
                .andExpect(jsonPath("$.nextCursor").value(1));

        mockMvc.perform(get("/api/v1/members").param("size", "1").param("cursor", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].id").value(5))
                .andExpect(jsonPath("$.hasNext").value(true));
    }

    /**
     * 홈의 "최근 임원" 자리는 직급이 아니라 최근에 들어온 순서.
     *
     * <p>이름이 "최근" 이라 직급 순으로 채우면 화면과 말이 어긋난다.
     */
    @Test
    void searchOrdersByRecencyWhenAsked() throws Exception {
        mockMvc.perform(get("/api/v1/members").param("sort", "recent"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(5))
                .andExpect(jsonPath("$.items[1].id").value(3));
    }

    /** 최근 순으로 볼 때도 다음 쪽이 이어져야 한다. */
    @Test
    void searchContinuesWithCursorWhenOrderedByRecency() throws Exception {
        mockMvc.perform(get("/api/v1/members").param("sort", "recent").param("size", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(5))
                .andExpect(jsonPath("$.hasNext").value(true))
                .andExpect(jsonPath("$.nextCursor").value(5));

        mockMvc.perform(get("/api/v1/members").param("sort", "recent").param("size", "1").param("cursor", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].id").value(3))
                .andExpect(jsonPath("$.hasNext").value(true));
    }

    @Test
    void searchSupportsKeywordAndCursorPagination() throws Exception {
        mockMvc.perform(get("/api/v1/members")
                        .param("keyword", "성균테크")
                        .param("size", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].name").value("김명륜"))
                .andExpect(jsonPath("$.hasNext").value(false));
    }

    @Test
    void allSearchRejectsIncidentalMatchesInMajorsAndProfiles() throws Exception {
        jdbc.update("""
                insert into majors (id, name, normalized_name, status, college_id)
                values (901, '일반대학원 법학과', '일반대학원 법학과', 'ACTIVE', 1)
                """);
        jdbc.update("update users set major_id = 901 where id = 1");
        jdbc.update("update users set job_title = '반대 의견 조정 담당' where id = 2");
        jdbc.update("update users set work_address1 = '일반대학원 별관' where id = 3");

        mockMvc.perform(get("/api/v1/members").param("keyword", "반대").param("searchType", "all").param("size", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].id").value(2))
                .andExpect(jsonPath("$.hasNext").value(false));

        mockMvc.perform(get("/api/v1/members").param("keyword", "반대").param("searchType", "major"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(0)));

        mockMvc.perform(get("/api/v1/members").param("keyword", "일반대학원법학과").param("searchType", "major"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].id").value(1));
    }

    @Test
    void allSearchFillsPagesWithValidMatchesAfterSkippingCandidates() throws Exception {
        jdbc.batchUpdate("""
                insert into users (id, student_id, name, password, category, major_id, admission_year, job_title, status)
                values (?, ?, '가상 임원', '', 'UNDERGRADUATE', 2, 2000, '개인공간 관리', 'ACTIVE')
                """, IntStream.rangeClosed(1000, 1035)
                .mapToObj(id -> new Object[]{id, "directory-search-" + id}).toList());
        jdbc.update("""
                insert into officer_histories (user_id, officer_term_id, officer_role_id, started_at)
                select id, 3, 2, '2026-05-01' from users where id between 1000 and 1035
                """);
        jdbc.update("""
                insert into officer_history_approvals (officer_history_id)
                select id from officer_histories where user_id between 1000 and 1035
                """);
        jdbc.update("update users set job_title = '인공지능 연구원' where id = 2");
        jdbc.update("update users set work_address1 = '인공 관절 연구소' where id = 3");

        mockMvc.perform(get("/api/v1/members").param("keyword", "인공").param("searchType", "all").param("size", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].id").value(3))
                .andExpect(jsonPath("$.hasNext").value(true))
                .andExpect(jsonPath("$.nextCursor").value(3));

        mockMvc.perform(get("/api/v1/members").param("keyword", "인공").param("searchType", "all").param("size", "1").param("cursor", "3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].id").value(2))
                .andExpect(jsonPath("$.hasNext").value(false));
    }
}
