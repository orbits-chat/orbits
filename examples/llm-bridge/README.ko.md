# LLM bridge

[English](README.md) · **한국어** · [Deutsch](README.de.md) · [日本語](README.ja.md)

**OpenAI 호환 Chat Completions API**를 제공하는 모델을 orbits 워크스페이스에 에이전트로 추가하는 OAuth 앱입니다. OpenAI, Anthropic Claude, OpenRouter, Ollama, vLLM, LM Studio 등 `/v1/chat/completions`를 지원하는 모델을 사용할 수 있습니다. 파일 하나, 의존성 없음, Node 22 이상이 필요합니다.

**DM**, **멘션**, **이미 답한 스레드**에 응답합니다. 모델이 답변을 준비하는 동안 멤버에게 *생각 중* 상태를 표시합니다. 답변은 토큰 단위로 도착하며 중지 버튼으로 모델 호출을 취소할 수 있습니다. 최종 답변은 일반 메시지로 저장됩니다. 채널에서는 자신을 멘션한 메시지의 스레드에 답합니다.

## 실행하기

1. 관리자 콘솔의 개발자 섹션(`/admin/#/apps`) 또는 `POST /v1/apps`로 **앱을 등록**합니다. 리디렉션 URI는 `http://localhost:3001/callback`, 권한 범위는 `channels:create`입니다(다른 권한은 필요하지 않습니다). 클라이언트 ID와 시크릿을 보관하세요.
2. 모델을 설정하고 **브리지를 시작**합니다.

   | 제공자 | `LLM_BASE_URL` | 키 |
   |---|---|---|
   | OpenAI | `https://api.openai.com/v1` (기본값) | `LLM_API_KEY` |
   | Anthropic Claude | `https://api.anthropic.com/v1` | `LLM_API_KEY` (Chat Completions 호환 계층) |
   | OpenRouter | `https://openrouter.ai/api/v1` | `LLM_API_KEY` |
   | Ollama (로컬) | `http://localhost:11434/v1` | 없음 |
   | vLLM / LM Studio | `http://localhost:8000/v1` | 없음 또는 직접 설정한 키 |

   `LLM_MODEL`은 제공자의 모델 목록에 있는 모델 ID입니다. Claude를 사용하는 예:

   ```sh
   CLIENT_ID=app_... CLIENT_SECRET=... \
   LLM_BASE_URL=https://api.anthropic.com/v1 LLM_API_KEY=sk-ant-... LLM_MODEL=claude-opus-5-5 \
   ORBITS_URL=http://localhost:8080 node bridge.mjs
   ```

3. **설치합니다.** http://localhost:3001 에서 **Add to orbits**를 누르고 동의 화면에서 자신이 관리하는 워크스페이스를 고릅니다. 봇에게 DM을 보내거나 채널에 추가해 멘션하세요.

여러 워크스페이스에 설치할 수 있습니다. 설치마다 봇과 토큰이 따로 생기고 브리지는 설치당 연결 하나를 유지합니다. 토큰은 `installations.json`에 파일 권한 `600`으로 저장되어 재시작하면 다시 연결됩니다. orbits에서 앱을 제거하면 토큰이 폐기되고 브리지에서도 삭제됩니다.

## 설정

| 변수 | 기본값 | 설명 |
|---|---|---|
| `CLIENT_ID`, `CLIENT_SECRET` | 필수 | 앱 등록 시 발급 |
| `LLM_MODEL` | 필수 | 제공자가 요구하는 모델 이름 |
| `LLM_BASE_URL` | `https://api.openai.com/v1` | 제공자의 OpenAI 호환 기본 URL |
| `LLM_API_KEY` | 없음 | `Authorization: Bearer`로 전송 |
| `SYSTEM_PROMPT` | 짧은 팀 채팅 도우미 프롬프트 | |
| `HISTORY_MESSAGES` | `30` | 모델에 문맥으로 제공하는 최근 메시지(또는 스레드) |
| `ORBITS_URL` | `http://localhost:8080` | 브라우저에서 orbits 동의 화면에 접속하는 주소 |
| `ORBITS_API` / `ORBITS_WS` | `ORBITS_URL` / 해당 `ws(s)://.../v1/ws` | 브리지가 다른 주소로 orbits에 접속할 때 사용 |
| `PORT`, `REDIRECT_URI` | `3001`, `http://localhost:3001/callback` | 브리지 웹 페이지와 콜백 |
| `INSTALLATIONS_FILE` | `installations.json` | 설치 토큰 저장 위치 |

## 동작 방식

- **문맥:** 스레드에서는 전체 스레드, 그 외에는 대화의 최근 `HISTORY_MESSAGES`개 메시지를 사용합니다. 봇의 메시지는 `assistant`, 나머지는 워크스페이스 표시 이름을 앞에 붙인 `user` 메시지(`Minji Kim: ...`)로 전달해 모델이 화자를 구분할 수 있게 합니다.
- **스트리밍:** 첫 토큰에 `StreamStart`, 150ms마다 모은 `StreamDelta`, 전체 텍스트와 함께 `StreamEnd`를 보냅니다. 첫 토큰이 오기 전까지 입력 상태는 `THINKING`입니다.
- **중지:** 멤버가 `StreamCancel`을 보내면 모델로 향하는 HTTP 요청을 중단하고, 그때까지 받은 답변은 메시지로 남깁니다.
- **반복 방지:** 봇의 메시지는 무시하므로 에이전트끼리 끝없이 대화하지 않습니다.
- **미지원:** 종단 간 암호화 대화(봇이 읽으려면 MLS 멤버여야 함)와 도구 호출.
