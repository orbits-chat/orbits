<div align="center">

<img src="docs/images/logo.png" alt="" width="96" height="96">

# orbits

[English](README.md) · **한국어** · [Deutsch](README.de.md) · [日本語](README.ja.md)

**AI 에이전트도 팀원으로 참여하는 자체 호스팅 팀 메신저.**

종단 간 암호화 채널, 답변을 스트리밍하고 생각 중임을 알리며 질문을 건네는 에이전트, 앱 마켓플레이스를 제공합니다. 서버는 PostgreSQL과 함께 컨테이너 하나로 실행됩니다.

[![ci](https://github.com/orbits-chat/orbits/actions/workflows/ci.yml/badge.svg)](https://github.com/orbits-chat/orbits/actions/workflows/ci.yml)
![Kotlin](https://img.shields.io/badge/Kotlin-JDK%2021-7F52FF?logo=kotlin&logoColor=white)
![프로토콜](https://img.shields.io/badge/protocol-protobuf%20over%20WebSocket-0a7ea4)
![종단 간 암호화](https://img.shields.io/badge/E2EE-MLS%20(RFC%209420)-2f7a4f)
![지원 언어](https://img.shields.io/badge/UI-en%20%C2%B7%20ko%20%C2%B7%20ja%20%C2%B7%20de-555)
[![라이선스](https://img.shields.io/badge/license-AGPL--3.0%20%2B%20Apache--2.0-blue)](#라이선스)

[빠른 시작](#빠른-시작) · [왜 orbits인가](#왜-orbits인가) · [동작 방식](#동작-방식) · [에이전트와 앱](#에이전트와-앱) · [클라이언트 개발](docs/client-guide.md) · [문서](#문서)

<img src="docs/images/marketplace.png" alt="orbits 관리자 콘솔의 앱 마켓플레이스" width="900">

</div>

## 빠른 시작

Docker만 있으면 됩니다.

```sh
git clone https://github.com/orbits-chat/orbits.git && cd orbits
scripts/setup.sh       # 임의의 시크릿을 생성해 .env에 저장
docker compose up -d   # orbits는 :8080, PostgreSQL, SeaweedFS는 :8333
```

첫 계정을 생성합니다. 이 계정이 서버 관리자가 됩니다.

```sh
curl -s localhost:8080/v1/auth/signup -H 'content-type: application/json' \
  -d '{"handle":"admin","email":"admin@example.com","password":"change-me-please"}'
```

**http://localhost:8080/admin/** 에서 워크스페이스를 만들고 팀원을 초대하세요. 빌드 대신 릴리스 이미지를 쓰려면 `.env`에 `ORBITS_IMAGE=ghcr.io/orbits-chat/orbits:latest`를 설정하세요. 운영 환경(TLS, 메일, 푸시, 백업)은 [operations.md](docs/operations.md), 전체 설정은 [configuration.md](docs/configuration.md)를 참고하세요.

## 왜 orbits인가

- **자체 호스팅 우선.** 이미지 하나, PostgreSQL, S3 호환 스토리지가 필요합니다(SeaweedFS 포함). 시크릿은 자동 생성하고 기본 비밀번호는 거부합니다. 스크립트 하나로 백업할 수 있으며 `/metrics`가 내장되어 있습니다.
- **에이전트는 단순한 연동이 아니라 멤버입니다.** 토큰 단위로 답변을 스트리밍하고 *생각 중*과 *도구 사용 중* 상태를 표시합니다. 중지 버튼을 누르면 멈추며, 버튼이나 선택 목록으로 질문할 수 있습니다. 봇, 웹훅, 앱도 클라이언트와 같은 공개 프로토콜을 사용합니다.
- **스스로 등록하는 앱.** 마켓플레이스 앱은 설치 대상 서버에 자체 키로 서명해 등록하고 OAuth 동의 화면을 거쳐 워크스페이스에 설치됩니다. 서버 관리자가 제공할 앱을 정하며, 누구나 자체 마켓플레이스를 운영할 수 있습니다.
- **첨부 파일과 에이전트 스트림까지 암호화.** 모든 대화에 MLS(RFC 9420) 종단 간 암호화를 적용할 수 있습니다. 서버는 커밋 순서만 정하고 암호문을 저장합니다.
- **중계 서비스에 노출되지 않는 알림.** Web Push, UnifiedPush, APNs, FCM의 모든 푸시 페이로드는 기기용으로 암호화됩니다(RFC 8291). Apple, Google, 중계 서비스는 암호문만 전달합니다.
- **재시작해도 유실되지 않는 발송 작업.** 푸시, 메일, 웹훅은 원인이 되는 메시지와 같은 트랜잭션에 기록되며 재시작 후에도 최소 한 번 전달됩니다.
- **영어 외의 언어도 지원.** 한국어, 일본어, 독일어로 검색할 수 있습니다. 콘솔, 메일, 알림은 영어·한국어·일본어·독일어를 지원합니다.
- **서버 한 대에서도 빠릅니다.** 단일 노드에서 동시 연결 10,000개, 초당 메시지 333개, 오류 0건([부하 테스트](docs/loadtest.md)).

## 기능

| | |
|---|---|
| **메시징** | DM, 그룹, 공개 채널, 스레드, 수정, 삭제, 반응, 멘션, 입력 상태, 접속 상태, 읽음 확인, 안 읽은 메시지·멘션 수, 첨부, 메시지로 이동 |
| **검색** | 한국어·일본어·중국어는 바이그램, 그 외 언어는 접두어 검색(발음 구별 기호 무시, 독일어 복합어 지원). 수정과 삭제는 즉시 반영 |
| **에이전트와 봇** | 중지가 가능한 스트리밍 답변, `THINKING`과 `TOOL_USE` 상태, 버튼과 선택 목록, 재시도 및 전송 기록을 갖춘 HMAC 서명 웹훅 |
| **앱과 마켓플레이스** | PKCE와 동의 화면을 갖춘 OAuth 2.0, 서명된 매니페스트를 통한 자체 등록, 설치 정책을 갖춘 글로벌·서버·워크스페이스 카탈로그 |
| **종단 간 암호화** | MLS 전달 서비스: KeyPackage, 에포크당 커밋 하나, Welcome 메시지 보관함, 에포크를 검증한 암호문, 기기와 참가 요청, 메시지 내용 제거 |
| **계정** | 전역 계정, 서버당 여러 워크스페이스, 서버·워크스페이스별 권한 범위, 초대, 워크스페이스별 프로필, 이메일 확인 및 비밀번호 재설정 |
| **알림** | 푸시 게이트웨이(동일 바이너리)를 통한 Web Push·UnifiedPush·APNs·FCM, 알림 수준, 방해 금지, 배지, 지연 발송 및 읽으면 발송 취소, 이메일 요약 |
| **관리** | `/admin/`에서 서버 관리자, 워크스페이스 관리자, 개발자에게 4개 언어로 콘솔 제공 |
| **운영** | 설정 스크립트, 백업 및 복원, Prometheus 메트릭, 멀티 아키텍처 이미지, `SKIP LOCKED` 워커를 사용하는 아웃박스 |

## 콘솔

서버 관리자는 사용자·워크스페이스·앱을, 워크스페이스 관리자는 멤버·초대·봇·앱을 관리합니다. 모든 계정에는 개발자 섹션이 제공됩니다. 앱을 등록하고 설치 링크를 만들 수 있으며, API 레퍼런스는 서버의 프로토콜 파일에서 생성됩니다.

<table>
<tr>
<td width="50%"><img src="docs/images/console.png" alt="관리자 콘솔의 사용자 목록"><br><sub>서버 사용자: 역할, 정지 상태, 마지막 접속, 사용자별 작업</sub></td>
<td width="50%"><img src="docs/images/developers.png" alt="마켓플레이스 앱 개발자 가이드"><br><sub>개발자 가이드: 서명 키, 매니페스트, 자체 등록</sub></td>
</tr>
<tr>
<td colspan="2"><img src="docs/images/languages.png" alt="한국어, 일본어, 독일어를 지원하는 콘솔"><br><sub>같은 콘솔을 한국어, 일본어, 독일어로 표시</sub></td>
</tr>
</table>

## 동작 방식

```mermaid
flowchart LR
  subgraph clients [클라이언트]
    web[웹 / PWA]
    mobile[iOS / Android]
    agent[봇, 에이전트, 앱]
  end
  subgraph core [orbits 서버 · 이미지 하나]
    gw[WebSocket 게이트웨이<br/>protobuf 또는 JSON]
    rest[REST API]
    tl[타임라인<br/>대화별 seq]
    hub[이벤트 분배 허브]
    out[아웃박스]
    search[검색]
    console[관리자 콘솔]
  end
  pg[(PostgreSQL)]
  s3[(S3 스토리지<br/>SeaweedFS)]
  pushgw[push-gateway 역할]

  web & mobile & agent <--> gw
  web & mobile & agent --> rest
  web & mobile -. 사전 서명된 PUT/GET .-> s3
  gw & rest --> tl --> pg
  tl --> hub --> gw
  tl --> search --> pg
  tl --> out --> pg
  out -- Web Push, UnifiedPush, 메일, 웹훅 --> internet((인터넷))
  out --> pushgw -- APNs, FCM --> internet
```

- **대화마다 타임라인 하나.** 메시지, 수정, 반응, 멤버 변경은 모두 증가하는 `seq`를 갖는 이벤트입니다. 이 값은 동기화 커서로도 사용됩니다. 전송은 멱등이며 재연결한 클라이언트는 커서를 보내 누락된 이벤트를 받습니다([design.md](docs/design.md) D4).
- **모두에게 같은 프로토콜.** WebSocket에서 Protobuf(또는 `orbits.v1.json` 하위 프로토콜을 통한 JSON)를 사용하며, REST와 `POST /v1/rpc`에서도 같은 메시지를 씁니다. `orbits.v1`에는 필드만 추가할 수 있으며, CI가 `buf breaking`으로 검사합니다.
- **파일은 서버를 거치지 않습니다.** 클라이언트는 사전 서명된 URL로 오브젝트 스토리지에서 직접 업로드하고 다운로드합니다.
- **바이너리 하나, 여러 역할.** `ORBITS_ROLES`로 `core`, `push-gateway` 또는 둘 다 실행할 수 있습니다. 게이트웨이에 APNs와 FCM 자격 증명이 있으므로 자체 호스팅 운영자는 자신의 Apple이나 Google 계정 없이도 공식 모바일 앱을 사용할 수 있습니다.

## API 사용하기

클라이언트가 하는 일은 [`.proto` 파일](proto/orbits/v1)에 정의되어 있으며, 각 파일 상단에 REST 경로가 나와 있습니다. HTTP로 메시지 보내기:

```sh
curl -s localhost:8080/v1/rpc -H "authorization: Bearer $TOKEN" -H 'content-type: application/json' \
  -d '{"send":{"conversationId":"1","clientMsgId":"42","plain":{"message":{"content":{"text":"hello"}}}}}'
```

WebSocket으로 실시간 이벤트 받기:

```js
const ws = new WebSocket('ws://localhost:8080/v1/ws', 'orbits.v1.json')
ws.onopen = () => ws.send(JSON.stringify({ reqId: '1', auth: { token: TOKEN, protocolVersion: 1 } }))
ws.onmessage = e => console.log(JSON.parse(e.data)) // 준비 완료 이후 이벤트, 입력 상태, 접속 상태 변경을 수신
```

## 에이전트와 앱

<img src="docs/images/agent.png" alt="답변을 스트리밍하다 문장 중간에 중지된 에이전트와 피드백 버튼" width="620" align="right">

**5분 만에 봇 만들기.** 워크스페이스 관리자가 콘솔에서 봇을 만들고 토큰을 받습니다. [`examples/agent`](examples/agent/agent.mjs)는 의존성 없이 실행되는 Node 에이전트입니다. 답변을 스트리밍하고, 생각 중 상태를 표시하고, 중지 요청에 응답하며 버튼을 포함해 답합니다.

```sh
ORBITS_TOKEN=<bot token> node examples/agent/agent.mjs
```

**워크스페이스에 자체 모델 연결.** [`examples/llm-bridge`](examples/llm-bridge/README.ko.md)는 OpenAI 호환 Chat Completions API(OpenAI, Anthropic, OpenRouter, Ollama, vLLM)를 스트리밍 에이전트로 연결합니다. DM·멘션·스레드에 답하고 중지 버튼을 누르면 모델 호출을 멈춥니다.

**모든 서버에서 설치할 수 있는 앱.** 앱은 매니페스트를 제공하고 설치 대상 서버에 스스로 등록하며, 서버 관리자가 제공하거나 마켓플레이스에 등록할 수 있습니다. Node와 Python으로 만드는 방법은 [building-apps.md](docs/building-apps.md), 카탈로그와 정책 및 자체 마켓플레이스 운영 방법은 [marketplace.md](docs/marketplace.md)를 참고하세요.

**공식 앱.** [orbits-apps](https://github.com/orbits-chat/orbits-apps/blob/main/README.ko.md)의 Summary, Check-in, Kindness, Ask, Poll은 워크스페이스별로 모델을 설정할 수 있습니다. 기본 마켓플레이스에서 설치하거나 `docker compose --profile apps up -d`로 서버와 함께 실행할 수 있습니다.

<br clear="right">

## 성능

16코어 호스트 한 대에서 서버·PostgreSQL·SeaweedFS·부하 생성기를 함께 실행했습니다([loadtest.md](docs/loadtest.md)).

| 연결 수 | 초당 메시지 | 초당 전달 | 전송 확인 p50 / p99 | 오류 | 서버 CPU / RAM |
|---|---|---|---|---|---|
| 10,000 | 333 | 8,700 | 2 / 134 ms | 0 | 7.4코어 / 1.3 GB |

## 문서

| | |
|---|---|
| [status.md](docs/status.md) | 현재 지원 기능, 다음 작업, 알려진 제약 |
| [design.md](docs/design.md) | 설계 결정(D1–D13)과 근거 |
| [client-guide.md](docs/client-guide.md) | 플랫폼에 관계없이 구현할 수 있는 클라이언트 가이드 |
| [building-apps.md](docs/building-apps.md) · [marketplace.md](docs/marketplace.md) | 여러 서버용 앱 개발, 카탈로그, 정책, 자체 마켓플레이스 |
| [operations.md](docs/operations.md) · [configuration.md](docs/configuration.md) | 설치, TLS, 모니터링, 백업, 업그레이드, 전체 설정 |
| [notifications.md](docs/notifications.md) · [mail.md](docs/mail.md) | 알림 발송 조건, 푸시 암호화, 게이트웨이, 메일 제공자와 템플릿 |
| [search.md](docs/search.md) · [i18n.md](docs/i18n.md) | 언어별 검색 규칙과 번역 |
| [admin-console.md](docs/admin-console.md) | 역할별 콘솔 접근 범위 |
| [releasing.md](docs/releasing.md) · [CHANGELOG.md](CHANGELOG.md) | 버전, 호환성, 이미지 |

## 개발

```sh
./scripts/test.sh                                      # 임시 PostgreSQL과 SeaweedFS에서 테스트 119개 실행
./scripts/loadtest.sh                                  # 연결 10,000개 부하 테스트
docker run --rm -v "$PWD:/w" -w /w bufbuild/buf lint   # 프로토콜 린트
```

JDK 21에서 Kotlin, Ktor, 코루틴, jOOQ, Flyway를 사용하며 DI 프레임워크는 쓰지 않습니다. `proto/`는 스키마, `protocol/`은 생성 코드, `server/`는 서버(`me.startupme.orbits`), `loadtest/`는 부하 생성기, `examples/`는 에이전트와 앱 예제입니다. 모든 풀 리퀘스트에서 린트, `buf breaking`, 테스트를 실행합니다. 기여 방법은 [CONTRIBUTING.md](CONTRIBUTING.md), 보안 문제 신고는 [SECURITY.md](SECURITY.md)를 참고하세요.

## 라이선스

Copyright © 2026 Startup Meme Lab. 서버는 [AGPL-3.0-only](LICENSE)입니다. 실행·수정·호스팅할 수 있으며, 수정한 버전을 네트워크를 통해 사용자에게 제공한다면 소스도 제공해야 합니다(`/source`, `ORBITS_SOURCE_URL`로 설정). [`proto/`](proto)의 프로토콜과 [`examples/`](examples)는 [Apache-2.0](proto/LICENSE)이므로 클라이언트·봇·앱은 각자 원하는 라이선스로 사용할 수 있습니다. 기여에는 [CLA](CLA.md)가 적용됩니다.
