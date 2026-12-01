package com.scg.alumni.api.search;

import com.scg.alumni.global.search.SearchKeyword;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Repository;

@Repository
@Slf4j
@RequiredArgsConstructor
public class UnifiedSearchRepository {
    private static final int MIN_CANDIDATE_BATCH = 32;

    private enum PostField {
        TITLE(3, "p.title"), AUTHOR(2, "coalesce(u.name, a.name)"), BODY(1, "p.body");

        private final int rank;
        private final String column;

        PostField(int rank, String column) {
            this.rank = rank;
            this.column = column;
        }
    }

    private final JdbcTemplate jdbc;
    private final Environment environment;

    public List<Map<String, Object>> posts(String keyword, long viewer, Long cursor, int limit) {
        return posts(keyword, viewer, cursor, null, limit);
    }

    public List<Map<String, Object>> posts(String keyword, long viewer, Long cursor, Integer cursorRank, int limit) {
        return searchPosts(keyword, viewer, cursor, cursorRank, limit, false);
    }

    public List<Map<String, Object>> notices(String keyword, long viewer, Long cursor, Integer cursorRank, int limit) {
        return searchPosts(keyword, viewer, cursor, cursorRank, limit, true);
    }

    private List<Map<String, Object>> searchPosts(String value, long viewer, Long cursor, Integer cursorRank, int limit, boolean notice) {
        var keyword = new SearchKeyword(value);
        if (cursor != null && cursorRank == null) cursorRank = postCursorRank(keyword, cursor);
        boolean ngram = environment.getProperty("search.mysql-ngram-enabled", Boolean.class, false)
                && value.codePointCount(0, value.length()) >= 2;
        String kinds = notice ? "p.post_kind = 'NOTICE'" : "p.post_kind in ('COMMUNITY', 'CLUB', 'BUSINESS')";
        int batchSize = Math.max(MIN_CANDIDATE_BATCH, limit);
        List<Map<String, Object>> results = new ArrayList<>(limit);
        for (PostField field : PostField.values()) {
            if (cursorRank != null && field.rank > cursorRank) continue;
            Long beforeId = cursorRank != null && field.rank == cursorRank ? cursor : null;
            boolean fulltext = ngram && field == PostField.BODY;
            while (results.size() < limit) {
                List<Map<String, Object>> candidates;
                try {
                    candidates = postCandidates(keyword, value, viewer, kinds, field, fulltext, beforeId, batchSize);
                } catch (DataAccessException failure) {
                    if (!fulltext || !missingFulltextIndex(failure)) throw failure;
                    log.warn("Fulltext index for posts(title, body) is missing; falling back to search without fulltext");
                    fulltext = false;
                    continue;
                }
                for (var candidate : candidates) {
                    if (postRank(keyword, candidate) != field.rank) continue;
                    candidate.remove("searchableAuthorName");
                    candidate.put("relevance", field.rank);
                    results.add(candidate);
                    if (results.size() == limit) return results;
                }
                if (candidates.size() < batchSize) break;
                beforeId = id(candidates.getLast());
            }
        }
        return results;
    }

    private List<Map<String, Object>> postCandidates(SearchKeyword keyword, String value, long viewer, String kinds,
                                                      PostField field, boolean fulltext, Long beforeId, int batchSize) {
        String fulltextCandidate = fulltext ? " or match(p.title, p.body) against (? in natural language mode)" : "";
        String sql = """
                select p.id, p.post_kind as postKind, p.club_id as clubId, c.category as clubCategory, p.title, p.body,
                       substring(coalesce(p.body, ''), 1, 200) as summary, p.created_at as createdAt,
                       coalesce(u.name, a.name) as searchableAuthorName,
                       case when u.status = 'WITHDRAWN' then '탈퇴한 사용자' else coalesce(u.name, a.name) end as authorName
                from posts p left join clubs c on c.id = p.club_id left join users u on u.id = p.user_id and u.deleted_at is null
                left join admins a on a.id = p.admin_id
                where p.deleted_at is null and p.status = 'PUBLISHED' and %s
                  and (p.post_kind <> 'CLUB' or (p.club_id is not null and u.id is not null))
                  and not exists (select 1 from user_blocks b where b.blocker_id = ? and b.blocked_id = p.user_id and b.deleted_at is null)
                  and (lower(%s) like ? escape '!'%s)
                  and (? is null or p.id < ?)
                order by p.id desc limit ?
                """.formatted(kinds, field.column, fulltextCandidate);
        List<Object> args = new ArrayList<>(List.of(viewer, keyword.containsPattern()));
        if (fulltext) args.add(value);
        args.addAll(Arrays.asList(beforeId, beforeId, batchSize));
        return jdbc.queryForList(sql, args.toArray());
    }

    private int postCursorRank(SearchKeyword keyword, long cursor) {
        return jdbc.queryForList("""
                select p.title, p.body, coalesce(u.name, a.name) as searchableAuthorName
                from posts p left join users u on u.id = p.user_id and u.deleted_at is null
                left join admins a on a.id = p.admin_id where p.id = ?
                """, cursor).stream().findFirst().map(post -> Math.max(1, postRank(keyword, post))).orElse(1);
    }

    private int postRank(SearchKeyword keyword, Map<String, Object> post) {
        if (keyword.indexIn((String) post.get("title")) >= 0) return PostField.TITLE.rank;
        if (keyword.matchesName((String) post.get("searchableAuthorName"))) return PostField.AUTHOR.rank;
        return keyword.indexIn((String) post.get("body")) >= 0 ? PostField.BODY.rank : 0;
    }

    private boolean missingFulltextIndex(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.sql.SQLException sql && sql.getErrorCode() == 1191) return true;
        }
        return false;
    }

    public List<Map<String, Object>> people(String value, long viewer, LocalDate today, Integer cursorGroup, Long cursorId, int limit) {
        var keyword = new SearchKeyword(value);
        int batchSize = Math.max(MIN_CANDIDATE_BATCH, limit);
        List<Map<String, Object>> results = new ArrayList<>(limit);
        while (results.size() < limit) {
            var candidates = personCandidates(keyword.containsPattern(), viewer, today, cursorGroup, cursorId, batchSize);
            if (candidates.isEmpty()) break;
            var appointments = appointmentsFor(candidates, today);
            for (var candidate : candidates) {
                var activeAppointments = appointments.getOrDefault(id(candidate), List.of());
                if (!keyword.matchesName((String) candidate.get("name")) && activeAppointments.stream().noneMatch(appointment ->
                        keyword.indexIn(appointment.organizationName()) >= 0 || keyword.indexIn(appointment.title()) >= 0)) continue;
                candidate.put("organizations", activeAppointments.stream().map(SearchAppointment::organizationName).distinct().toList());
                results.add(candidate);
                if (results.size() == limit) return results;
            }
            if (candidates.size() < batchSize) break;
            var lastCandidate = candidates.getLast();
            cursorGroup = ((Number) lastCandidate.get("officer")).intValue();
            cursorId = id(lastCandidate);
        }
        return results;
    }

    private List<Map<String, Object>> personCandidates(String containsPattern, long viewer, LocalDate today,
                                                        Integer cursorGroup, Long cursorId, int limit) {
        return jdbc.queryForList("""
                select * from (select u.id, u.name,
                    case when exists (select 1 from officer_histories h join officer_terms t on t.id = h.officer_term_id
                        where h.user_id = u.id and h.deleted_at is null and h.started_at <= ?
                          and exists (select 1 from officer_history_approvals approval where approval.officer_history_id = h.id)
                          and (h.ended_at is null or h.ended_at >= ?) and t.started_at <= ? and t.ended_at >= ?)
                    then 1 else 0 end as officer
                from users u where u.deleted_at is null and u.status <> 'WITHDRAWN' and u.account_blocked = false
                  and (lower(u.name) like ? escape '!' or exists (
                      select 1 from alumni_organization_officers matching
                      join alumni_organizations org on org.id = matching.organization_id
                      where matching.user_id = u.id and matching.ended_at_recorded_at is null
                        and matching.effective_started_at <= ? and (matching.ended_at is null or matching.ended_at >= ?)
                        and org.dissolved_at is null
                        and (lower(org.name) like ? escape '!' or lower(matching.title) like ? escape '!')))
                  and not exists (select 1 from user_blocks b where b.blocker_id = ? and b.blocked_id = u.id and b.deleted_at is null)
                  and (exists (select 1 from officer_histories h join officer_terms t on t.id = h.officer_term_id
                        where h.user_id = u.id and h.deleted_at is null and h.started_at <= ?
                          and exists (select 1 from officer_history_approvals approval where approval.officer_history_id = h.id)
                          and (h.ended_at is null or h.ended_at >= ?) and t.started_at <= ? and t.ended_at >= ?)
                       or exists (select 1 from alumni_organization_officers o join alumni_organizations a on a.id = o.organization_id
                        where o.user_id = u.id and o.ended_at_recorded_at is null and o.effective_started_at <= ?
                          and (o.ended_at is null or o.ended_at >= ?) and a.dissolved_at is null))
                ) result where (? is null or officer < ? or (officer = ? and id < ?))
                order by officer desc, id desc limit ?
                """, today, today, today, today, containsPattern, today, today, containsPattern, containsPattern, viewer,
                today, today, today, today, today, today, cursorGroup, cursorGroup, cursorGroup, cursorId, limit);
    }

    private Map<Long, List<SearchAppointment>> appointmentsFor(List<Map<String, Object>> people, LocalDate today) {
        String placeholders = String.join(",", Collections.nCopies(people.size(), "?"));
        List<Object> parameters = new ArrayList<>();
        parameters.add(today);
        parameters.add(today);
        people.forEach(person -> parameters.add(id(person)));
        Map<Long, List<SearchAppointment>> appointments = new HashMap<>();
        jdbc.query("""
                select distinct o.user_id, a.name, o.title from alumni_organization_officers o
                join alumni_organizations a on a.id = o.organization_id
                where o.ended_at_recorded_at is null and o.effective_started_at <= ?
                  and (o.ended_at is null or o.ended_at >= ?) and a.dissolved_at is null
                  and o.user_id in (%s) order by a.name
                """.formatted(placeholders), rs -> {
                    long userId = rs.getLong("user_id");
                    appointments.computeIfAbsent(userId, ignored -> new ArrayList<>())
                            .add(new SearchAppointment(rs.getString("name"), rs.getString("title")));
                }, parameters.toArray());
        return appointments;
    }

    private static long id(Map<String, Object> row) {
        return ((Number) row.get("id")).longValue();
    }

    private record SearchAppointment(String organizationName, String title) { }

    public List<Map<String, Object>> unitAppointments(long userId, long viewer, LocalDate today) {
        return jdbc.queryForList("""
                select a.id as organizationId, a.name as organizationName, o.title,
                       o.effective_started_at as startedAt, o.ended_at as endedAt, o.president
                from alumni_organization_officers o join alumni_organizations a on a.id = o.organization_id
                join users u on u.id = o.user_id
                where o.user_id = ? and u.deleted_at is null and u.status <> 'WITHDRAWN' and u.account_blocked = false
                  and o.ended_at_recorded_at is null and o.effective_started_at <= ?
                  and (o.ended_at is null or o.ended_at >= ?) and a.dissolved_at is null
                  and not exists (select 1 from user_blocks b where b.blocker_id = ? and b.blocked_id = u.id and b.deleted_at is null)
                order by a.name, o.id desc
                """, userId, today, today, viewer);
    }

}
