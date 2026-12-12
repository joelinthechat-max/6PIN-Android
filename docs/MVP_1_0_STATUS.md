# 6PIN MVP 1.0 — Live Status

Last updated: 2026-12-12  
Branch: `work/6pin-milestone-2-rebrand`  
Head when written: see latest commit on branch (verify with `git rev-parse HEAD`).

Scope authority: `docs/MVP_SCOPE.md`.

## CI

| Commit | Workflow | Result |
|---|---|---|
| `ae42c86e9cde` | [Android build and unit tests #49024849359](https://github.com/joelinthechat-max/6PIN-Android/actions/runs/49024849359) | **FAILURE** (Gradle exit 1; no APK artifacts) |
| `23347d78d90d` | [Android build and unit tests #49026226585](https://github.com/joelinthechat-max/6PIN-Android/actions/runs/49026226585) | In progress / check conclusion before treating as pass |

Compile-related fixes landed after the failed run:

- `ff3ea462` / later commits: remove `return@updateState` type-inference breaks in `SupabaseSignalProtocolStore`
- `85a9c2fd`: `EditText.isSingleLine` instead of deprecated `singleLine`
- `23347d78`: JSONObject key iteration as sequence (ConcurrentModification risk)

**Do not claim CI green until the workflow conclusion is `success` on the current HEAD.**

## MVP requirements

| Requirement | Source | Runtime |
|---|---|---|
| Email/password registration & login | Implemented (`SupabaseAuthApi` + `SupabaseAuthActivity`) | Not verified here |
| Email verification & password reset | Implemented (API + deep link `sixpin://auth`) | Not verified (needs Supabase email config) |
| Basic profiles | Implemented (load/upsert/search) | Not verified |
| One-to-one conversations | Implemented (create/list/open) | Not verified |
| Real libsignal E2EE | Implemented (`SupabaseLibsignalManager` + Keystore store) | **Blocked** — needs two devices |
| Encrypted text messaging | Implemented (encrypt before write; body null) | **Blocked** — two devices |
| Realtime updates | Implemented (Phoenix client + activity refresh) | Not verified |
| Sent/delivered/read receipts | Implemented (repository + activity hooks) | Not verified |
| Push notifications | Implemented (registration helper + Edge Function design) | **Blocked** — FCM secrets/devices |
| Android build / install / launch | Manifest launcher → `SupabaseAuthActivity` | Build CI pending; install not verified |
| Two-device messaging | Code path present | **Blocked** |

Out of MVP (do not expand): attachments, groups, calling, iOS, multi-device linking beyond minimum E2EE session.

## Manual two-device procedure (owner)

1. Confirm migrations applied on 6PIN Supabase project.  
2. Build with publishable key only:  
   `./gradlew :Signal-Android:assemblePlayProdDebug -PSUPABASE_PUBLISHABLE_KEY=...`  
3. Install on two devices/emulators with two accounts.  
4. Verify email, complete login, confirm device registration succeeds.  
5. Search user, start direct chat, exchange text both ways.  
6. Confirm DB rows store ciphertext with null body.  
7. Background app; send message; confirm push without plaintext body.  
8. Confirm delivered/read indicators update.

## Single most important next action

**Obtain a green CI conclusion on the current branch HEAD.** Until that exists, treat the MVP build as unverified.
