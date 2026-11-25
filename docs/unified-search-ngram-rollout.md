# 통합검색 ngram 적용과 API

이 문서는 수동 검토용이다. 인덱스 생성과 환경 설정은 자동 배포나 Flyway에 포함하지 않는다.

## 배포 순서

1. 대상 환경의 DB와 백업을 확인하고 운영 데이터와 분리된 복사본에서 먼저 시험한다. MySQL/PXC 버전, `ngram` 파서, `@@ngram_token_size`, 테이블 크기 및 디스크 여유 공간을 확인한다. 서버 설정을 임의로 변경하지 않는다.
2. [search-ngram-index.sql](search-ngram-index.sql)의 인덱스가 이미 존재하는지 `SHOW INDEX FROM posts`로 확인한다. 동일 컬럼의 FULLTEXT 인덱스가 존재하면 파서까지 확인하고 중복 생성하지 않는다. 기존 인덱스나 Flyway 이력은 수정하지 않는다.
3. 사전 승인된 유지보수 절차에 따라 인덱스를 생성하고 완료·복제 상태·서버 부하를 확인한다. 첫 FULLTEXT 인덱스 생성은 테이블 재구성 및 잠금이 수반될 수 있으므로 실행 계획과 PXC 환경의 영향은 복사본에서 확인한다.
4. 인덱스 존재와 검색 결과를 확인한 후에만 `SEARCH_MYSQL_NGRAM_ENABLED=true`를 해당 환경에 설정한다. 설정은 별도 승인과 GitOps 절차를 따른다. 기본값은 false이다.
5. 장애 시 먼저 설정을 false로 되돌려 FULLTEXT 없이 검색한다. 인덱스 삭제는 별도 검토 대상이다. 운영에서 DB 초기화, 데이터 삭제, 기존 마이그레이션 수정은 하지 않는다.

제목·본문에서 두 글자 이상의 한국어 검색어는 Lucene Nori로 형태소 경계를 확인한다. `인공`은 `인공+지능`과 `인공+관절`을 찾고, `개인+공간`에서 두 형태소에 걸친 부분 문자열은 제외한다. `반대`는 `반대 의견`, `반대에`, `반대합니다`와 일치한다. 형태소가 같고 뜻이 다른 표현도 결과에 포함될 수 있다. 한 글자는 단어 앞부분을 찾고, 작성자와 회원 이름은 단어의 앞이나 끝에서 부분 일치를 허용한다. 소속·직책과 서비스 바로가기에는 제목·본문과 같은 기준을 적용한다.

`LIKE`와 선택적 `MATCH ... AGAINST`는 후보를 찾는 데 쓴다. 서버는 후보를 일정한 크기로 읽어 단어·형태소 경계를 확인하고, 일치하는 결과로 페이지를 채운다. 제목, 작성자, 본문 순으로 정렬하며 같은 순위는 id 내림차순이다. FULLTEXT 사용 여부와 관계없이 같은 기준을 적용한다. 후보가 많은 검색어에서는 추가 조회와 형태소 분석이 발생하므로 대상 데이터에서 부하를 측정한다.

`ngram_token_size`는 서버 시작 시 결정되는 설정이며 기본값은 2다. 서버의 토큰 크기와 불용어 설정에 따라 검색 결과가 달라지므로 사전 확인한다. 참고: [MySQL ngram 파서](https://dev.mysql.com/doc/refman/8.4/en/fulltext-search-ngram.html), [MySQL 온라인 DDL](https://dev.mysql.com/doc/refman/8.4/en/innodb-online-ddl-operations.html).

## API와 프론트 연동

`GET /api/v1/search`의 기존 `shortcuts`, `posts`, `nextPostCursor`, `nextPostRank`, `people`, `nextPersonCursor`는 유지한다. `notices`, `nextNoticeCursor`, `nextNoticeRank`를 추가한다. 공지사항은 `posts.post_kind = 'NOTICE'` 중 게시되고 삭제되지 않은 데이터이며 기존 공지 API처럼 차단한 작성자의 글을 제외한다. `NEWS`는 공지 목록에 섞지 않는다.

공지 더보기에는 같은 검색어와 `noticeCursor`, `noticeRank`를 함께 전달한다. 각 섹션의 커서는 독립적이다. 프론트는 응답 필드의 JSON 순서에 의존하지 말고 `shortcuts → notices → posts → people` 순으로 표시한다. 기존 공지 상세 경로는 `/notices/{id}`다. 검색 화면·클릭 처리·더보기 UI는 프론트에서 별도 구현해야 한다.

공지와 게시물의 `summary`는 본문에서 검색 조건과 처음 일치한 위치 주변 최대 200자다. 잘린 앞뒤에는 `…`을 붙인다. 본문에 일치하는 단어가 없으면 본문 앞부분을 반환한다. 강조 표시를 위한 HTML은 삽입하지 않으며, 기존 `body` 응답은 그대로 유지한다.

로컬 통합 테스트의 `UnifiedSearchMySqlNgramTest`는 `RUN_LOCAL_SEARCH_MYSQL_TEST=true`일 때만 127.0.0.1:13319의 `skku_search_test`에 접속한다. 별도의 임시 MySQL과 가상 테이블·데이터를 준비한 경우에만 실행하며 개발·운영 DB에는 사용하지 않는다.

인덱스가 없는 상태에서 설정이 켜져 MySQL 오류 1191이 발생하면 서버는 FULLTEXT 조건을 빼고 다시 검색하며 경고 로그를 남긴다. 인덱스 준비 후 대상 환경의 GitOps 설정에 `SEARCH_MYSQL_NGRAM_ENABLED=true`를 추가하고 배포를 반영한다. 비활성화하려면 `false`로 되돌린다.
