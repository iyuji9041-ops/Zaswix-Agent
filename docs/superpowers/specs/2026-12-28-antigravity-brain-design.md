# Antigravity Brain Integration for Zaswix-Agent — Design Spec

Date: 2026-12-28  
Repo: `iyuji9041-ops/Zaswix-Agent` (`com.zaswix.agent`)  
Selected approach: **Approach 1 — In-app "Sign in with Antigravity" + standalone Termux `agy` bridge**

---

## 1. Intent & Why

The user wants to use **Google Antigravity** as Jarvis's brain inside `Zaswix-Agent` (Android) without relying on API keys (`GEMINI_API_KEY`, etc.), which hit strict free-tier rate limits. Inside the app, the user wants a simple **"Sign in with Antigravity"** option so that signing in activates Antigravity as the brain for:
1. Voice-to-voice conversation (with free, natural-sounding voice replies via Android `TextToSpeech` / Kokoro — no voice API key required).
2. Live web-grounded answers (weather, news, facts) handled by Antigravity's built-in search/tools.
3. Phone control via `Zaswix-Agent`'s existing `PhoneAgent` + `JarvisAccessibilityService`.

---

## 2. Goals, Non-Goals & Anti-Goals

### Goals
- Add an **Antigravity (Sign in)** provider option (`ApiKind.ANTIGRAVITY`) in `Zaswix-Agent`'s **Models** flow with one-tap **Setup / Start / Sign in / Sign out / Status** UI.
- Run Google's official `agy` CLI (`agy --hub --hub-port=1235 --app_data_dir=antigravity-cli`) inside Termux using the existing `com.termux.permission.RUN_COMMAND` permission and `LocalServerManager` patterns.
- Connect directly over `http://localhost:1235` using **Connect-RPC JSON over HTTP** (`exa.language_server_pb.LanguageServerService/*`) with the hub's `x-codeium-csrf-token` header — no Go cross-compilation, no Wire/protobuf codegen, and no binary patching.
- Implement `AntigravitySession : ChatSession` so **all existing callers** (`JarvisService`, `PhoneAgent`, `SharedText`) can use Antigravity seamlessly without rewriting the voice pipeline or accessibility engine.
- Preserve **free natural voice replies** using `SystemVoice` (Android Google TTS) / `Kokoro`, and ensure spoken replies strip markdown/URLs/code blocks and stay concise (1–3 sentences).

### Non-Goals
- Replacing `Zaswix-Agent`'s STT/TTS pipeline (keep Sherpa/Google STT + Kokoro/Android TTS).
- Bundling the `agy` binary inside the APK or embedding a Go supervisor (`agy_ide_bridge`).
- Managing third-party IDE agents (Claude Code, OpenCode, Codex, DeepSeek Harness).
- Bypassing Antigravity account quotas (5-hour / weekly plan limits still apply).
- Weakening HTTPS enforcement for cloud API providers (only loopback `localhost` with `ApiKind.ANTIGRAVITY` is allowed over HTTP).

### Anti-Goals (Would count as failure)
- Requiring the user to type shell commands manually during normal sign-in/start (one-time Termux permission + `allow-external-apps` is acceptable, matching existing `termux/install-termux.sh`).
- Sending any API key or token over plain HTTP to non-loopback hosts.
- Breaking existing OpenAI-compatible, Anthropic, Gemini, Groq, or embedded Qwen model profiles.

---

## 3. Constraints

- **No public OAuth REST API:** Antigravity's account-login brain only runs through the official `agy` binary.
- **Termux dependency:** `agy` runs inside Termux on Android (ARM64). `Zaswix-Agent` already declares `<uses-permission android:name="com.termux.permission.RUN_COMMAND" />` and `<package android:name="com.termux" />` in `AndroidManifest.xml`.
- **Cleartext network policy:** `network_security_config.xml` already allows cleartext only to `localhost`. `Endpoints.secure()` still enforces `https://` for all cloud providers; loopback access for `AntigravityClient` must be scoped explicitly to `ApiKind.ANTIGRAVITY` on `localhost` / `127.0.0.1` (`Endpoints.isLoopback`).
- **Tool calling bridge:** Unlike OpenAI/Anthropic REST APIs, `agy --hub` runs as an agentic cascade session (`StartCascade`, `SendUserCascadeMessage`, `GetCascadeTrajectorySteps`, `CancelCascadeInvocation`). For `PhoneAgent` tool execution, `AntigravitySession` will include the tool schema in the system prompt and parse structured JSON tool-call blocks returned by the assistant turn — **never** executing arbitrary shell/code outside `PhoneAgent`'s existing `SensitiveActions` confirmation gate.
- **Live web search:** When handling plain chat (`JarvisService`), `agy` runs with its built-in web search/tools enabled so questions like weather or news return live, concise spoken answers.
- **Account quota:** Antigravity account sign-in still enforces 5-hour and weekly quota limits; default model selection should favor a fast, efficient model (`Gemini Helium` / hub default).

---

## 4. Approaches Considered

| Approach | Description | Trade-offs | Decision |
| :--- | :--- | :--- | :--- |
| **1. In-app Sign-In + Termux `agy --hub` (Connect-RPC JSON)** | Termux scripts install & run `agy --hub --hub-port=1235`; `Zaswix-Agent` talks Connect-RPC JSON directly over `http://localhost:1235` with CSRF header, opens the Google OAuth URL in browser, and wraps it in `AntigravitySession : ChatSession`. | Requires Termux on phone; **zero Go build**, **zero protobuf deps**, **lightweight**, matches `Zaswix-Agent`'s existing `LocalServerManager` design. | **Picked** |
| **2. Full AntiGem-style `agy_ide_bridge` + Wire protobuf** | Port/bundle AntiGem's Go supervisor and Square Wire `.proto` generated client inside `Zaswix-Agent`. | Heavy APK/CI complexity (Go cross-compile + Wire codegen + ongoing upstream sync); overkill for a single-agent voice assistant. | Rejected |
| **3. Official `google-antigravity` Python SDK** | Run the Python SDK for orchestration. | Requires `GEMINI_API_KEY`, which hits the exact rate limits the user wants to avoid. | Rejected |

---

## 5. Architecture & Detailed Design

### A. Termux Scripts (`termux/`)
Add minimal, idempotent scripts alongside the existing `llama-server` scripts:
1. **`termux/install-antigravity.sh`**
   - Checks/installs `agy` via official installer (`curl -fsSL https://antigravity.google/cli/install.sh | bash`).
   - Ensures `allow-external-apps = true` in `~/.termux/termux.properties` (reusing the same safe backup pattern as `termux/install-termux.sh`).
   - Copies `start-antigravity.sh` into `~/.jarvis/` and marks executable (`chmod 700`).
2. **`termux/start-antigravity.sh`**
   - Idempotent launcher: if `http://127.0.0.1:1235` already responds, exits 0.
   - Runs `agy --hub --hub-port=1235 --app_data_dir=antigravity-cli` (no binary patching, standard `x-codeium-csrf-token` header).
   - Captures startup logs (including any Google OAuth URL printed during login) to `~/.jarvis/antigravity.log` with `chmod 600`.
   - Default host bound to loopback only (`127.0.0.1:1235`).

### B. Android HTTP Client & Auth (`com.zaswix.agent.ai` / `com.zaswix.agent.agent`)
1. **`AntigravityClient.kt`** (small OkHttp JSON client, no new dependencies):
   - Fetches CSRF token via `GET http://localhost:1235/` (reads `x-codeium-csrf-token` header or JSON/HTML fallback pattern observed in `antigem`'s `manager.go`).
   - Calls Connect-RPC JSON endpoints (`POST /exa.language_server_pb.LanguageServerService/<Method>` with `Content-Type: application/json` and `x-codeium-csrf-token`):
     - `GetAuthStatus` → check `authResult.hasValidAuth`
     - `Login` → start sign-in (`{"isGcpTos": false}`), surface browser OAuth URL (`https://accounts.google.com/...`) via `Intent.ACTION_VIEW` (or verification URL if present)
     - `AuthLogout` → sign out
     - `GetUserStatus` → optional display name / email for UI status
     - `StartCascade` → create conversation session
     - `SendUserCascadeMessage` → send prompt
     - `GetCascadeTrajectorySteps` → poll for assistant text & completion (with cancellation)
     - `CancelCascadeInvocation` → cancel in-flight turn on barge-in / Stop
2. **`ApiKind.ANTIGRAVITY` + Provider Preset (`Settings.kt`)**:
   - Add `ANTIGRAVITY` to `ApiKind`.
   - Add preset: `ProviderPreset("antigravity", "Antigravity (Google Sign-In)", ApiKind.ANTIGRAVITY, "http://localhost:1235", "auto", needsKey = false)`.
   - Skip `apiKey` requirement and `Endpoints.secure()` HTTPS check **only** when `preset.kind == ApiKind.ANTIGRAVITY && Endpoints.isLoopback(baseUrl)`.
   - Keep `Endpoints.secure()` completely unchanged for all other providers.
3. **`AntigravitySession.kt : ChatSession`**:
   - Keeps a single `cascadeId` per `ChatSession` (created lazily on first `send()`).
   - **Plain chat mode (`tools.isEmpty()`):** sends the system instruction (first turn: persona, reply language, concise 1–3 spoken sentences, no markdown/URLs, live web search allowed) + user text; polls `GetCascadeTrajectorySteps` and emits text deltas via `onText` so `ReplyStreamer` speaks quickly.
   - **Phone-control mode (`tools.isNotEmpty()`):** sends compact tool specs + strict single-JSON-object output contract (`{"tool": "...", "arguments": {...}}` or `{"reply": "..."}`); parses tool calls into `AssistantTurn.toolCalls` and returns tool outputs (and brief screen summaries) in the next cascade message. Existing `SensitiveActions` confirmation gate remains untouched and mandatory before Send/Call/Pay/etc.
   - Maps `cancel()` directly to `CancelCascadeInvocation`.
4. **`AiRouter.kt` & `LocalServerManager.kt`**:
   - Reuse `LocalServerManager` with a parameterized script path (`start-antigravity.sh`) for `ApiKind.ANTIGRAVITY` profiles so auto-start, throttling, and Termux failure messages work identically.
   - Add an `Antigravity` health check (`GET http://localhost:1235/` with 700 ms timeout; returns OK on HTTP 200/401/403 from the hub).

### C. In-App Sign-In UI (`ui/`)
- Add an **Antigravity (No API key)** card/action in `ModelEditActivity` (and/or `ModelsFragment`) when `Antigravity` is selected:
  - **Setup & Start** button (triggers Termux `install-antigravity.sh` / `start-antigravity.sh` via `RUN_COMMAND` when hub is down).
  - **Sign in with Google** button (calls `Login`, opens the OAuth URL in browser, polls `GetAuthStatus` until authenticated, then automatically saves/activates the Antigravity profile as primary brain).
  - **Status badge:** *Not installed / Hub stopped / Signed out / Signed in (account name)* + **Sign out** button.
  - Keep strings in both `values/strings.xml` and `values-hi/strings.xml`.

### D. Natural Voice Reply (No API Key)
- Keep `Zaswix-Agent`'s existing `SystemVoice` (Android `TextToSpeech` — uses Google's neural `en-IN`/`hi-IN`/`en-US` voices on device) and optional `Kokoro`.
- Clean spoken output (strip markdown, code blocks, URLs) before passing to `Speaker.speak(...)` if not already stripped for chat replies.
- *(Optional follow-up, noted as builder call):* Adding an Android voice/pitch picker to Settings can be a separate tiny follow-up task so this PR stays focused.

---

## 6. Builder Calls (Defaults Chosen for You)

1. **Direct Connect-RPC JSON from Kotlin** instead of adding a second Node/Python proxy process inside Termux — fewer moving parts, lower RAM on phone, and direct access to `Login` / `GetAuthStatus` / `CancelCascadeInvocation`.
2. **Loopback port `1235` (`http://localhost:1235`)** — matches `antigem`'s default and already works with `Zaswix-Agent`'s existing `network_security_config.xml` (`<domain>localhost</domain>`).
3. **JSON tool-call protocol in `AntigravitySession`** for `PhoneAgent` — keeps `PhoneAgent` and `SensitiveActions` unchanged; avoids requiring a separate MCP server inside `Zaswix-Agent` for v1.
4. **Keep existing TTS engines (`SystemVoice` / `Kokoro`) as-is** for v1, plus markdown/URL stripping on Antigravity replies (voice picker UI can be added next if wanted).
5. **Fallback behavior:** If the Antigravity hub is stopped or signed out, `AiRouter` skips it cleanly and falls back to the user's next configured model (e.g., Gemini/Groq/on-device Qwen) or speaks a clear setup hint.

---

## 7. Verification Plan

- **Pure Kotlin unit tests (`./gradlew testDebugUnitTest`):**
  - `AntigravityClientTest` (using mock HTTP server / fake responses): CSRF token extraction (header + JSON + HTML), `GetAuthStatus`, `Login` URL extraction, `StartCascade`, `SendUserCascadeMessage`, `GetCascadeTrajectorySteps` parsing, error mapping.
  - `AntigravitySessionTest`: plain chat turn + streaming callback, tool-call JSON parsing (valid, fenced markdown, invalid fallback), tool-output formatting, cancellation.
  - `EndpointsTest` / `AiRouterTest`: confirm `http://localhost:1235` is permitted **only** for `ApiKind.ANTIGRAVITY` and cloud `http://` remains strictly rejected.
- **On-device smoke test notes (documented for user):**
  1. Run Termux setup once (or tap Setup in app) & allow Termux `RUN_COMMAND`.
  2. Tap **Sign in with Google** → complete browser sign-in → confirm status shows **Signed in**.
  3. Ask *"Aaj ka mausam kaisa hai?"* → confirm live answer spoken via Android TTS (no API key).
  4. Say *"Open YouTube and search for music"* → confirm `PhoneAgent` executes actions with existing confirmation gate.
