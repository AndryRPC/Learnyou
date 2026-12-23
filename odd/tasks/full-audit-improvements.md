# Learnyou — Full Audit Improvements

**Branch:** `feat/full-audit-improvements` (base: `main` @ `5327e62`)
**Supabase project:** `tauuheqawpcmsxmtxecs`
**TDD / Runner:** No local JDK/Gradle/Android SDK (Android verified statically; CI compiles APK on GitHub Actions). Automated tests run with `deno` / `python3` for `AnalizadorMusical` logic and Edge Function helpers; Supabase changes verified with `execute_sql` + `get_advisors`.
**Delivery strategy:** `ask-on-risk` (feature branch work-unit commits; push/PR remain user decision).
**Forecast:** ~1,400 authored changed lines across 6 coherent work-unit commits.

## Objective
Fix all verified bugs and gaps found in the full audit of Learnyou (Android app, CI/signing, music analyzer for the Agent, Gemini Live, continuous listening, Lab/Refuerzo, UI/UX, and Supabase backend).

## Authorized Scope & Constraints
- Work on `feat/full-audit-improvements` (do NOT push to `main` or modify `main`).
- Do NOT expose or embed secrets in the public repo or APK.
- Do NOT delete existing user data (`memoria_eventos`, `conversaciones`, `mensajes`, `lab_muestras`).
- Keep artifact code/comments clean, neutral, and idiomatic to the existing codebase (Spanish UI copy matching existing app; no persona slang).
- Conventional commits, no `Co-Authored-By`.
- Never claim Gradle compilation or device testing passed locally (no JDK/Android SDK here).

## Tasks
- [x] **T1 — CI, manifest, and dead code cleanup:** Pinned `sherpa-onnx` to `v2.0.4` and matching `sherpa-onnx-2.0.4.aar`, added optional fixed signature from `DEBUG_KEYSTORE_B64` secret, copied `app/res/`, triggered on PRs, set `allowBackup="false"` and app icon in `app/AndroidManifest.xml`, deleted obsolete `.github/workflows/custom/AndroidManifest.xml`, removed dead `LabApp` and `VivoApp`, aligned `PipelineModels.kt` defaults with `Ajustes.kt`. Commit: `0983871`.
- [x] **T2 — Local music analyzer + Agent (`AgenteActivity.kt`) & Live (`Vivo.kt`) fixes:** Added `AnalizadorMusical.kt` (YIN pitch/Hz/cents, Goertzel chroma, chord/progression detection, Krumhansl-Schmuckler key, onset BPM on raw PCM) and wired it into `AgenteActivity.kt` sending `analisis_musical` to `oidos` and `cerebro`. Fixed mic collision, chunk alignment, dynamic `proveedor`, cancel button, markdown rendering, `meta` on chat reload, `onDestroy` cleanup. Upgraded `Vivo.kt` to `AudioWorklet` (32 ms chunks + fallback), `sessionResumption`, `contextWindowCompression`, 3-model fallback, `estadisticas_dia`, permission filtering, confirm save before dismiss. Removed `Vivo.ponerBoton` call from `Refuerzo.kt`. JS syntax verified with `node --check`. Commit: `4d82477`.
- [x] **T3 — Continuous listening, Refuerzo, Lab, and offline sync hardening:** Fixed `SherpaTagEngine` so specific false positives don't suppress `Music`/`Musical instrument`/`Singing`, implemented `vad.reset()`, added 2-window confirmation for noisy classes (`Horse`, `Clip-clop`, `Patter`, etc.) and kept music detection active with speech (`>= 0.45`). Decoupled ASR into dedicated `ejecutorAsr` thread so VAD/capture isn't blocked, passed raw audio (no AGC) + `evento_uuid` to diagnostic CSV/Lab. Switched `SonidoAmbiente` and `Refuerzo` to 10 s circular ring buffers (brief sounds survive periodic speech). Added `LabStorageLock` mutex shared across pipeline/Lab/Refuerzo, lowered `Refuerzo` default cap to 50/day, paused `Refuerzo` when Lab is active. Upgraded `ColaSincronizador` + `ColaOfflineDb` to batched uploads (up to 25), `Retry-After` handling, SQLite index on `(estado, id)`, and transactional batch delete/retry. Commit: `284e694`.
- [x] **T4 — Frontend UI/UX, accessibility, and privacy controls:** Added shared `UiTema.kt`. Updated `MainActivity.kt` (`onPause`/`onResume` handler lifecycle, masked `inputClave` with validation + toast, safe `grabarHuellaVocal` with service pause/restore + countdown + `STATE_INITIALIZED` + error handling + `try/finally`, `SIN HUELLA` banner, direct `Lab` nav button, integrated `Refuerzo` button, `fitsSystemWindows`). Updated `OidoForegroundService.kt` (dedicated async `Learnyou-CloudSync` thread off the 1 s loop, notification `PendingIntent` + **Detener** privacy action, 12 h safety wake lock timeout, `stopForeground(STOP_FOREGROUND_REMOVE)`). Updated `Ajustes.kt` (decimal rounding on SeekBar, confirmation dialog on reset, `fitsSystemWindows`). Updated `Metricas.kt` (off-main-thread WAV count, CED/ASR discard counters, Refuerzo status, consistent margins, `fitsSystemWindows`). Added `fitsSystemWindows` to `LaboratorioActivity`. Commit: `ca0333c`.
- [ ] **T5 — Supabase RPCs, cron, schema & Edge Functions upgrade:** Versioned SQL migration (`supabase/migrations/20261223_audit_improvements.sql`) and all 7 Edge Functions (`supabase/functions/*/index.ts`) committed locally. Pending: apply migration + deploy functions once Supabase MCP is re-authenticated.
- [x] **T6 — Partial verification:** `deno check` passed on `oidos` (other 6 only skipped local npm download of `@supabase/supabase-js@2.49.4`); synthetic DSP tests caught and fixed a YIN parabolic interpolation sign bug (`C6` -> exact `1048.4 Hz`) and improved BPM hop to 10 ms (`75/90/109/120/140` accurate; `160` octave-halved to `80`). `node --check` passed on `Vivo.kt` JS. No local JDK/Gradle/Android SDK available — push branch/PR triggers GitHub Actions APK build.

## Progress Log
- Created feature branch `feat/full-audit-improvements` from `main` (`5327e62`).
