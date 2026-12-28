# Antigravity Brain Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add an in-app **Antigravity (Google Sign-In)** brain option to `Zaswix-Agent` backed by Google's official `agy --hub` running inside Termux over `http://localhost:1235` (Connect-RPC JSON).

**Architecture:** Termux runs `agy --hub --hub-port=1235 --app_data_dir=antigravity-cli` with no binary patching or extra bridge daemon. `AntigravityClient` speaks Connect-RPC JSON with the hub's `x-codeium-csrf-token` header; `AntigravitySession` adapts it to the existing `ChatSession` interface (chat streaming + JSON tool calls for `PhoneAgent`); `AiRouter` and `LocalServerManager` handle loopback gating and Termux auto-start; `ModelEditActivity` adds Setup/Start/Sign-In/Sign-Out controls.

**Tech Stack:** Kotlin (JVM 17 / Android SDK 35), OkHttp, `org.json`, JUnit + Robolectric, Termux bash scripts.

**Spec:** `docs/superpowers/specs/2026-12-28-antigravity-brain-design.md`

## Global Constraints

- Do NOT weaken `Endpoints.secure()` for cloud providers; plain HTTP is allowed **only** for `ApiKind.ANTIGRAVITY` when `Endpoints.isLoopback(url)` is true.
- Keep `AiMode.OFFLINE` excluding all saved servers (including Antigravity loopback) so `PrivacyBoundaryTest` stays green.
- Zero new Gradle dependencies (reuse OkHttp and `org.json`).
- Keep `PhoneAgent`'s `SensitiveActions` confirmation gate untouched.
- Add user-facing strings in both `app/src/main/res/values/strings.xml` and `app/src/main/res/values-hi/strings.xml`.
- Keep all existing tests passing and add focused unit tests for every new component.

## Review Focus

1. Non-loopback HTTP URL for `ApiKind.ANTIGRAVITY` (e.g., `http://example.com:1235`) → must be rejected by `Endpoints.allowedFor(preset, url)`.
2. `agy --hub` prints an OAuth URL (`https://accounts.google.com/...`) in `~/.jarvis/antigravity.log` or returns `verificationRequired.verificationUrl` / `ineligible.verificationUrl` → `AntigravityClient.extractLoginUrl(...)` extracts it cleanly without matching unrelated URLs or malformed fragments.
3. `AntigravitySession` receives a phone-control response wrapped in ```json fences or plain prose → parser cleanly extracts tool call JSON or falls back to plain reply text (never crashes).
4. `AntigravitySession` receives spoken chat reply containing markdown/URLs/code blocks → stripped cleanly before speaking via `SystemVoice` / `Kokoro`.
5. `AiMode.OFFLINE` with a saved Antigravity profile → `AiRouter.plan()` returns empty (or embedded Qwen only), never calling `localhost:1235`.

---

### Task 1: Termux Scripts (`install-antigravity.sh` & `start-antigravity.sh`)

**Files:**
- Create: `termux/install-antigravity.sh`
- Create: `termux/start-antigravity.sh`
- Test: `bash -n termux/install-antigravity.sh termux/start-antigravity.sh`

**Interfaces:**
- Produces: `~/.jarvis/start-antigravity.sh` (launched by `LocalServerManager` via `com.termux.RUN_COMMAND`) and `~/.jarvis/antigravity.log` (`chmod 600`).

- [ ] **Step 1: Write `termux/start-antigravity.sh`**
  Idempotently checks if `127.0.0.1:1235` responds; locates `agy` (`$HOME/.local/bin/agy`, `$HOME/.gemini/bin/agy`, or `command -v agy`); starts `agy --hub --hub-port=1235 --app_data_dir=antigravity-cli` in the background logging to `$HOME/.jarvis/antigravity.log` with `umask 077`.
- [ ] **Step 2: Write `termux/install-antigravity.sh`**
  Installs `agy` using the official installer (`curl -fsSL https://antigravity.google/cli/install.sh | bash`) if absent, copies `start-antigravity.sh` to `~/.jarvis/` (`chmod 700`), enables `allow-external-apps = true` in `~/.termux/termux.properties` (with `.bak-<timestamp>` backup), and starts `start-antigravity.sh`.
- [ ] **Step 3: Syntax-check scripts with `bash -n`**
  Expected: exit 0, no errors.

### Task 2: Provider Model & Loopback Guard (`Settings.kt`, `Endpoints.kt`, `AiRouter.kt`, `LocalServerManager.kt`)

**Files:**
- Modify: `app/src/main/java/com/zaswix/agent/ai/Endpoints.kt`
- Modify: `app/src/main/java/com/zaswix/agent/Settings.kt`
- Modify: `app/src/main/java/com/zaswix/agent/ai/LocalServerManager.kt`
- Modify: `app/src/main/java/com/zaswix/agent/ai/AiRouter.kt`
- Modify: `app/src/main/java/com/zaswix/agent/ai/ProviderModels.kt` (skip `/models` fetch for `ANTIGRAVITY`)
- Test: `app/src/test/java/com/zaswix/agent/ai/AntigravityRoutingTest.kt`

**Interfaces:**
- Produces:
  - `ApiKind.ANTIGRAVITY`
  - `ProviderPreset("antigravity", "Antigravity (Google Sign-In)", ApiKind.ANTIGRAVITY, "http://localhost:1235", "auto", false)`
  - `Endpoints.allowed(kind: ApiKind, url: String): Boolean` (returns `true` for `ANTIGRAVITY` on clean loopback `http`/`https` without userinfo/query/fragment; otherwise delegates to `secure(url)`)
  - `LocalServerManager.prepareScript(baseUrl: String, scriptPath: String, hasAlternative: Boolean, status: (String) -> Unit): Boolean`
  - `LocalServerManager.requestInstallAntigravity(): StartResult`
  - `LocalServerManager.antigravityScriptPath: String` (`"/data/data/com.termux/files/home/.jarvis/start-antigravity.sh"`)

- [ ] **Step 1: Write failing `AntigravityRoutingTest`** testing:
  - `Endpoints.allowed(ApiKind.ANTIGRAVITY, "http://localhost:1235")` is `true`
  - `Endpoints.allowed(ApiKind.ANTIGRAVITY, "http://127.0.0.1:1235")` is `true`
  - `Endpoints.allowed(ApiKind.ANTIGRAVITY, "http://example.com:1235")` is `false`
  - `Endpoints.allowed(ApiKind.ANTIGRAVITY, "http://localhost:1235?x=1")` is `false`
  - `Endpoints.allowed(ApiKind.OPENAI_COMPATIBLE, "http://localhost:1235")` is `false`
  - `Endpoints.secure("http://localhost:1235")` remains `false`
  - `AiRouter.plan("hello", TaskKind.CHAT)` returns empty in `AiMode.OFFLINE` even with a saved Antigravity profile
- [ ] **Step 2: Run test to verify failure**
- [ ] **Step 3: Implement minimal changes in `Endpoints.kt`, `Settings.kt`, `LocalServerManager.kt`, `AiRouter.kt`, `ProviderModels.kt`**
- [ ] **Step 4: Run `AntigravityRoutingTest` + `PrivacyBoundaryTest` to verify pass**

### Task 3: `AntigravityClient` & `AntigravitySession` (`Llm.kt` wiring)

**Files:**
- Create: `app/src/main/java/com/zaswix/agent/agent/AntigravityClient.kt`
- Create: `app/src/main/java/com/zaswix/agent/agent/AntigravitySession.kt`
- Modify: `app/src/main/java/com/zaswix/agent/agent/Llm.kt`
- Test: `app/src/test/java/com/zaswix/agent/agent/AntigravityClientTest.kt`
- Test: `app/src/test/java/com/zaswix/agent/agent/AntigravitySessionTest.kt`

**Interfaces:**
- Produces:
  - `AntigravityClient(baseUrl: String, http: OkHttpClient = defaultHttp)`
    - `data class AuthState(val hasValidAuth: Boolean, val uiMessage: String = "", val verificationUrl: String? = null, val displayName: String = "")`
    - `fun isHubUp(): Boolean`
    - `fun fetchCsrfToken(): String?`
    - `fun authStatus(): AuthState`
    - `fun login(): AuthState`
    - `fun logout()`
    - `fun userDisplayName(): String`
    - `fun startCascade(): String`
    - `fun sendMessage(cascadeId: String, text: String)`
    - `fun trajectorySteps(cascadeId: String, offset: Int): JSONArray`
    - `fun cancelCascade(cascadeId: String)`
    - `fun extractCsrf(headerValue: String?, body: String): String?` (companion helper)
    - `fun extractLoginUrl(authResult: JSONObject?): String?` (companion helper)
    - `fun extractOAuthUrl(text: String): String?` (companion helper)
  - `AntigravitySession(config: ProviderConfig, system: String, tools: List<ToolSpec>, client: AntigravityClient = AntigravityClient(config.baseUrl)) : ChatSession`
    - `fun cleanSpokenText(raw: String): String` (strips markdown code fences, inline formatting, bare URLs)
    - `fun parseToolOrReply(raw: String, allowedTools: Set<String>): AssistantTurn`

- [ ] **Step 1: Write failing `AntigravityClientTest` & `AntigravitySessionTest`** using `okhttp3.mockwebserver` or a local `HttpServer` (`com.sun.net.httpserver.HttpServer`, zero new deps!) covering CSRF header/JSON/HTML extraction, `AuthState` parsing, OAuth URL extraction, cascade start/send/poll/cancel, spoken markdown/URL cleaning, and fenced JSON tool-call parsing + invalid JSON fallback.
- [ ] **Step 2: Run tests to verify failure**
- [ ] **Step 3: Implement `AntigravityClient.kt`, `AntigravitySession.kt`, and wire `ApiKind.ANTIGRAVITY` in `Llm.kt`**
- [ ] **Step 4: Run tests to verify pass**

### Task 4: In-App "Sign in with Antigravity" UI (`ModelEditActivity` + Strings)

**Files:**
- Modify: `app/src/main/res/layout/activity_model_edit.xml`
- Modify: `app/src/main/java/com/zaswix/agent/ui/ModelEditActivity.kt`
- Modify: `app/src/main/res/values/strings.xml`
- Modify: `app/src/main/res/values-hi/strings.xml`

**Interfaces:**
- Consumes: `AntigravityClient`, `LocalServerManager` (`requestStartScript`, `requestInstallAntigravity`), `ApiKind.ANTIGRAVITY`.
- Produces: When user picks the **Antigravity** chip in `ModelEditActivity`, shows a clean section with:
  - Status text (`Hub stopped` / `Signed out` / `Signed in as <name>`)
  - **Setup & Start** button (runs `start-antigravity.sh` or `install-antigravity.sh` via Termux)
  - **Sign in with Google** button (calls `AntigravityClient.login()`, opens `https://accounts.google.com/...` URL in browser, polls `authStatus()`, auto-marks primary & updates status)
  - **Sign out** button (shown when signed in)
  - Hides API key field & Base URL field cleanly (only Name, optional Model, Antigravity card, Primary switch, Test & Save remain).

- [ ] **Step 1: Add English & Hindi strings** in `values/strings.xml` and `values-hi/strings.xml`.
- [ ] **Step 2: Add compact `antigravityPanel` LinearLayout to `activity_model_edit.xml`** inside the connection card.
- [ ] **Step 3: Wire `ModelEditActivity.kt`** to check `Endpoints.allowed(preset.kind, url)`, toggle `antigravityPanel`, trigger Termux start/setup, open browser OAuth URL safely (`https://accounts.google.com` or `https://` check), poll status cleanly (respecting `isFinishing || isDestroyed`), and sign out.

### Task 5: Full Verification & Commit

- [ ] **Step 1: Check `LocalServerManager` / `ModelEditActivity` callers and `PrivacyBoundaryTest` / `SavedModelKeysTest`**
- [ ] **Step 2: Run full unit test suite (`./gradlew testDebugUnitTest`) and inspect results**
- [ ] **Step 3: Run `git status` & `git diff --stat`, review changes carefully, then commit locally on a feature branch (do NOT push without asking).**
