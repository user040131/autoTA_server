# AutoTA 서버

Python 과제를 자동으로 채점하는 서비스의 서버. 학생이 코드를 제출하면 격리된 컨테이너에서 실행해 판정하고, 교수는 결과와 작성 과정 기록을 보고 점수를 확정한다.

2인 팀 프로젝트 [pproject-AutoTA/server](https://github.com/pproject-AutoTA/server)를 포크해 이어서 다듬는 저장소다.

## 구조

```mermaid
flowchart LR
    web[web<br/>React, 별도 저장소] -->|REST| api[core-api<br/>Spring Boot]
    api -->|채점 요청| jq[(judge.queue)]
    jq --> judge[judge-worker<br/>Spring Boot]
    judge -->|제출마다 컨테이너 1개| img[judge-image<br/>Python 3.12]
    judge -->|판정| rq[(result.queue)]
    rq --> api
    api --- db[(PostgreSQL)]
```

| 폴더 | 내용 |
| --- | --- |
| [`core-api/`](core-api) | API 서버. 인증, 수업·과제·문제, 제출, 점수, 관리자 현황 |
| [`judge-worker/`](judge-worker) | 채점 요청을 받아 컨테이너를 띄우고 판정한다. 로컬은 Docker, 운영은 K8s Job |
| [`judge-image/`](judge-image) | 학생 코드를 실행하는 이미지 |
| [`lint-worker/`](lint-worker) | Python 허용 요소 검사기. 아직 core-api와 연결하지 않았다 |
| [`contracts/`](contracts) | 큐 메시지 스키마. 서비스 사이의 유일한 접점 |
| [`infra/`](infra) · [`deploy/`](deploy) | Terraform(AKS), RabbitMQ, K8s 매니페스트 |

## 설계에서 신경 쓴 것

- **서비스끼리는 큐로만 통신한다.** 채점이 밀려도 제출 API는 바로 응답한다. ([ADR 0001](docs/adr/0001-queue-only-communication.md))
- **채점 컨테이너를 직접 격리한다.** 네트워크 차단, 읽기 전용 파일시스템, 권한 제거, 메모리·출력 상한을 건다. ([ADR 0003](docs/adr/0003-no-judge0.md), [격리 항목](docs/architecture.md#4-채점-격리))
- **시간 초과는 CPU 시간으로 판정한다.** 노드가 붐벼도 판정이 덜 흔들리게 하려는 것이다. ([ADR 0004](docs/adr/0004-cpu-time-limit.md))
- **메시지가 두 번 와도 결과는 한 번만 반영한다.** 재시도와 중복 처리 규칙은 [`contracts/README.md`](contracts/README.md)에 있다.

## 로컬에서 실행

Docker가 필요하다. `.env.example`을 `.env`로 복사해 `DB_USERNAME`, `DB_PASSWORD`, `RABBITMQ_USERNAME`, `RABBITMQ_PASSWORD`를 채운 뒤 실행한다.

```bash
docker compose up -d --build
```

- API: http://localhost:8080, Swagger UI: http://localhost:8080/swagger-ui/index.html
- RabbitMQ 관리 화면: http://localhost:15672

테이블은 core-api가 처음 뜰 때 만든다. `sql/seed.sql`이 아직 없어 처음에는 로그인할 계정이 없다.

## 테스트

```bash
cd core-api && ./gradlew test
```

core-api 테스트에는 JDK 21과 Python 3이 필요하고, DB는 H2를 쓴다. Python 명령 이름이 `python`이 아니면 환경 변수 `PYTEST_PYTHONCOMMAND`로 알려 준다. 채점 쪽 테스트는 [`judge-worker`](judge-worker/README.md)와 [`lint-worker`](lint-worker/README.md)의 README를 본다.

## 문서

- [아키텍처](docs/architecture.md)
- [ERD](docs/erd.md)
- [결정 기록(ADR)](docs/adr/README.md)
- [배포](deploy/README.md)
- [Git 컨벤션](docs/conventions/git-convention.md)
