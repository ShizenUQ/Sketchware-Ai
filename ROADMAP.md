# Sketchware AI — Roadmap

Fork of Sketchware Pro. All original features stay. AI writes Java/XML directly.
Package: `pro.sketchware.ai` (installs next to original Sketchware Pro).

## Phase 1 — Fork, rebrand, CI build  ✅
- applicationId `pro.sketchware.ai`, app name "Sketchware AI", version `v7.1.0-ai.1`
- Upstream Telegram/about workflows removed, new `build.yml`
- Debug build signed with the repo testkey → every new APK installs over the old one

## Phase 2 — AI settings + plain chat  ✅
- Settings screen: provider (OpenAI-compatible / Anthropic / Gemini), base URL, API key, model
- API key encrypted with Android Keystore
- Presets: OpenAI, OpenRouter, DeepSeek, Groq, Anthropic, Gemini + "Fetch models" + Test button
- Chat screen: streaming, markdown, stop button, token counter, saved history
- Long-press reply: copy message / copy code only / edit & resend / delete
- Side menu: AI Chat, AI Settings
- Code: `app/src/main/java/pro/sketchware/ai/`

## Phase 2.5 — Diagnostics  ✅
- Records crashes of Sketchware AI itself (feature, screen, stack trace, versions) before the crash screen
- "Crashed last time" popup on next launch
- Feature error log: AI Chat / AI Settings errors, build failures (tagged BUILD)
- Diagnostics screen in side menu: filter All / Crashes / Errors / Builds, Copy report, Ask AI, Delete
- API keys + storage paths scrubbed from reports, all local
- New features log with: `Diagnostics.error("Feature", "message", throwable_or_detail)`

## Phase 3 — AI inside each project  ✅
- New 4th tab "AI" in every project (next to View / Event / Component); chat is saved per project
- AI tools: list_files, read_file, write_file, patch_file, delete_file, read_build_log (text tags, works with every provider)
- Safe editing: patches must match exactly one place, atomic, lint warnings (brackets, class/file name, XML), per-turn Undo
- "AI Project" type (More → Make AI project): the AI owns java/res/assets/AndroidManifest.xml; Run builds those instead of the blocks. Reversible
- Block projects: AI edits only the custom Java / Resource / Assets files (blocks stay untouched)
- Auto system prompt: Java level, minSdk, AppCompat/Material, file tree, PROJECT.md notes
- Per-project model override; API key/provider stay in AI Settings
- Buttons: Files (view), Undo last, Fix build (feeds last compile log)
- Later: live layout preview, diff preview before applying

## Phase 4 — Build → error → fix loop
- `build` tool (AI taps Run itself); read_build_log already exists
- Parse ECJ / AAPT2 errors (file, line, message), send only errors + nearby code
- Auto retry max ~5, stop if same error twice
- Compile logs passed via file, not Intent (fixes TransactionTooLargeException)

## Phase 5 — Crash loop + polish
- Built apps save crash stack trace → "Fix with AI" button → back to project chat
- Logcat reader → AI
- Code editor: find & replace, file tree
- Remove compile quiz dialog (tq)
- add_permission / add_dependency tools (ask first)

## Phase 6 — Port Mode
- Import GitHub repo URL → AI analyzes stack (chunked, file by file)
- PORT_REPORT.md: ✅ works on Android / 🔄 adaptable (+ Android method) / ❌ PC-only (+ closest alternative)
- Pick features → port one by one with the build-fix loop, report tracks status
- GitHub search tool: find open-source Android equivalents for PC libs
- WebView hybrid option for Electron/React apps (web build done in CI)
- First target: Capri-Desktop
