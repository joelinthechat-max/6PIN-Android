# Grok Milestone 2 Review — 6PIN Android

**Executive verdict: NOT COMPLETE**

Reviewed branch: `work/6pin-milestone-2-rebrand`  
Head at review close: `27bf3f8b11d9e9756df84862ac2a8d6008b3a05f`  
Access: GitHub repository only. No live Supabase, FCM, AWS, or physical devices.

---

## 1. What was inspected

- `docs/MILESTONE_2_IMPLEMENTATION.md`
- `docs/MILESTONE_2_CURRENT_AUDIT_ADDENDUM.md`
- `docs/GROK_MILESTONE_2_REVIEW_PROMPT.md`
- `docs/MILESTONE_2_BUILD_FAILURE_AND_FIX.md`
- `app/src/main/AndroidManifest.xml` (launcher aliases)
- `app/src/main/java/org/thoughtcrime/securesms/auth/SupabaseAuthActivity.kt`
- `app/src/main/java/org/thoughtcrime/securesms/supabase/*`
- `supabase/migrations/*`
- `.github/workflows/android-ci.yml`
- GitHub Actions run history for this branch

Documentation was treated as claims and checked against source.

---

## 2. Verified architecture and startup path

### Launcher → 6PIN auth (VERIFIED in source)

`AndroidManifest.xml`:

- Activity `.auth.SupabaseAuthActivity` is declared.
- Multiple activity-aliases named `.RoutingActivity` (and variants) hold `MAIN` / `LAUNCHER` and **target** `.auth.SupabaseAuthActivity`.
- Deep link scheme `sixpin` is used for auth callbacks.

This confirms the addendum: a launcher-reachable 6PIN path exists. The earlier statement that “no auth/chat UI exists” was **incorrect**.

### UI technology

`SupabaseAuthActivity` is implemented with **Android Views** (programmatic `LinearLayout` / `ScrollView` / `EditText` / `Button`), not Compose, and not Signal `MainActivity`.

### Auth → chat flow (IMPLEMENTED in code)

Traced in `SupabaseAuthActivity`:

1. `onCreate` → `SupabaseClientFactory.create`
2. Session restore via `refreshSessionIfNeeded` or email-link `adoptRedirectSession`
3. Sign-up / sign-in / resend verification / password recovery
4. Email confirmation gate (`email_confirmed_at`)
5. `openMainApp()` → profile upsert, `SupabaseSignalProtocolStore` + `SupabaseLibsignalManager`, `registerThisDevice`
6. `showChatHome()` / `refreshConversations()`
7. Conversation open → realtime subscribe → `prepareConversationForSending`
8. `sendCurrentMessage` → `encryptForConversation` then `sendEncryptedTextMessage`
9. Receive path → `decryptForThisDevice`; undecryptable content shown as locked, not raw ciphertext
10. Attachments via `EncryptedAttachmentService`
11. Receipts via `markMessageDelivered` / `markMessageRead`

---

## 3. Changes made in this review

| Commit | Change |
|---|---|
| `2121b2160f9952e2ec7d3f87afd1b7527bd055f0` | **FAILED / ACCIDENTAL** — push replaced protocol store with placeholder (immediately corrected) |
| `27bf3f8b11d9e9756df84862ac2a8d6008b3a05f` | **Restored** full `SupabaseSignalProtocolStore.kt` and kept `deleteAllSessions` nullable-check (no `return@updateState`) |

Prior related commits (not authored in this session):

- `ff3ea46285ca4703cfd6d34989ef937873c5f9c4` — fixed `clearSenderKeySharedWith` Kotlin inference error
- `1302fc50069586827e96aeb21c12e47d973a28ca` — documented that failure

### Why the extra fix mattered

CI run [49022357330](https://github.com/joelinthechat-max/6PIN-Android/actions/runs/49022357330) on `683af006…` **failed** with:

```text
SupabaseSignalProtocolStore.kt:484:54
Return type mismatch: expected 'ERROR CLASS: Cannot infer type variable TypeVariable(_L)', actual 'Unit'.
```

Root cause: labelled `return@updateState` inside generic `updateState { }` lambda.  
`clearSenderKeySharedWith` was fixed earlier; **`deleteAllSessions` still had the same pattern** and was corrected in the restored file.

---

## 4. Build / test / CI evidence

| Check | Result |
|---|---|
| CI on `683af006…` (docs-only head before protocol fix) | **FAIL** — Kotlin compile error above |
| CI on `ff3ea462…` / intermediate heads | Cancelled or superseded; **no verified green** |
| CI on post-restore head `27bf3f8b…` | **NOT VERIFIED in this session** (new run may be queued; do not assume pass) |
| Local `./gradlew` in this environment | **NOT RUN** (full Signal multi-module tree; not executed here) |
| Unit tests for 6PIN supabase package | **NOT RUN** |
| Two-device E2EE | **BLOCKED BY EXTERNAL ACCESS** |

**Do not treat Milestone 2 as build-verified until a green Actions run on the current SHA is observed.**

---

## 5. Findings

### CRITICAL

1. **Build not proven green after protocol-store fixes**  
   - Impact: branch cannot be treated as shippable.  
   - Verify: wait for / trigger `Android build and unit tests` on `27bf3f8b…` (or later). Inspect compile logs, not only workflow badge.

2. **Inherited Signal stack remains fully present**  
   - Evidence: manifest still registers Signal deep links (`sgnl`, `signal.me`, calling-related activities—WebRTC activity present though `enabled="false"`), ApplicationContext and service endpoints remain.  
   - Impact: release binary may still initialize Signal networking / registration paths alongside 6PIN.  
   - Fix direction: feature-flag or build-flavor isolation; do **not** broad-rename packages in this milestone.

### HIGH

3. **No two-device proof of libsignal interoperability**  
   - Code path encrypts per recipient device and requires Kyber prekeys, but no repository artifact proves session establishment between two accounts.  
   - Status: **BLOCKED BY EXTERNAL ACCESS**.

4. **Realtime is notify-only**  
   - `SupabaseRealtimeClient` signals change; Activity must re-fetch. Limited reconnect / offline queue.  
   - Status: **PARTIALLY IMPLEMENTED**.

5. **Application ID still Signal-oriented**  
   - Namespace / package `org.thoughtcrime.securesms` unchanged. Publishing as 6PIN requires a dedicated migration plan.

### MEDIUM

6. **Monolithic Views Activity**  
   - Auth, home, conversation, attachments, and realtime lifecycle share one Activity (~45KB). Harder to test and easy to leak subscriptions.  
   - Recommendation: split ViewModels / fragments without rewriting crypto.

7. **Legacy plaintext message rows may still exist in backend**  
   - Prior handover notes (not re-verified live): historical `body` plaintext, null ciphertext. Client correctly avoids selecting `body` on new reads and writes ciphertext-only.

8. **`allowBackup="true"` on application**  
   - Combined with encrypted prefs, still a backup-surface risk if protocol state or session material is included in backups. Review backup exclusions.

### LOW

9. README still describes upstream Signal product.  
10. Multiple launcher icon aliases increase surface area but are intentional Signal inheritance.

---

## 6. Security review — libsignal / keys

| Topic | Assessment |
|---|---|
| Identity generation | `IdentityKeyPair.generate()` in protocol store init |
| Registration ID | `KeyHelper.generateRegistrationId` |
| Signed EC + Kyber material | Via `PreKeyUtil` + store persistence |
| Private keys uploaded? | **No** — only public bundle fields in `registerSignalDevice` |
| Local persistence | AES-GCM with Android Keystore key + AAD bound to userId |
| Session establish | `SessionBuilder.process(PreKeyBundle)` including Kyber fields |
| Encrypt | `SessionCipher.encrypt` per remote device; envelope JSON with per-device ciphertext |
| Decrypt | Only envelope entry matching local `device_id`; PreKey/Whisper types |
| Homemade crypto replacing libsignal? | **No** for message ratchet; attachments use AES-GCM (appropriate for file AEAD) with key inside libsignal envelope |
| Verified secure in production? | **No** — requires two-device testing |

---

## 7. Security review — attachments & Supabase

| Topic | Assessment |
|---|---|
| Attachment AEAD | AES-256-GCM; random key; IV from cipher |
| Key transport | Inside libsignal-encrypted metadata JSON |
| Storage object | Ciphertext only; path under `conversationId/` |
| Integrity | SHA-256 + plain size check after decrypt |
| SQL RPCs | `register_signal_device` / `claim_device_prekey` are SECURITY DEFINER, `search_path = ''`, membership checks, grants to `authenticated` |
| Live RLS verification | **Not performed** (no dashboard) |
| Service-role in app | Rejected by configuration design |

---

## 8. Milestone 2 requirement status

| Requirement | Status |
|---|---|
| Launcher 6PIN auth entry | **VERIFIED COMPLETE** (source) |
| Email/password auth UI + API | **IMPLEMENTED BUT NOT VERIFIED** (live email) |
| Session persistence (Keystore) | **IMPLEMENTED BUT NOT VERIFIED** |
| Profile / conversation UI | **IMPLEMENTED BUT NOT VERIFIED** |
| Device registration + prekeys | **IMPLEMENTED BUT NOT VERIFIED** |
| Libsignal encrypt before send | **IMPLEMENTED BUT NOT VERIFIED** |
| Decrypt locally; hide ciphertext | **IMPLEMENTED BUT NOT VERIFIED** |
| Multi-device envelope routing | **IMPLEMENTED BUT NOT VERIFIED** |
| Delivery/read receipts API + UI hooks | **PARTIALLY IMPLEMENTED** |
| Realtime updates | **PARTIALLY IMPLEMENTED** |
| Encrypted attachments | **IMPLEMENTED BUT NOT VERIFIED** |
| Push without plaintext | **IMPLEMENTED BUT NOT VERIFIED** (server prior audit) |
| SQL migrations in repo | **IMPLEMENTED BUT NOT VERIFIED** (apply state unknown) |
| Signal service isolation | **NOT IMPLEMENTED** |
| Application ID migration | **NOT IMPLEMENTED** |
| Green CI compile on current SHA | **NOT VERIFIED** |
| Unit tests for crypto envelopes | **NOT IMPLEMENTED** / not evidenced |
| Two-device E2EE | **BLOCKED BY EXTERNAL ACCESS** |

---

## 9. Two-device test plan (human)

1. Apply repo migrations to the 6PIN Supabase project if not already applied.  
2. Build with `-PSUPABASE_PUBLISHABLE_KEY=...` only (never service_role).  
3. Install on Device A and Device B (two accounts).  
4. Verify email on both; confirm `openMainApp` registers `user_devices` rows.  
5. Create direct conversation; confirm both have device rows visible to each other.  
6. Send text A→B and B→A; confirm decrypt; confirm DB `body` is null and `ciphertext` non-null.  
7. Confirm second device of same user receives its envelope entry only.  
8. Send image/file; confirm Storage object is non-plaintext; decrypt opens.  
9. Check delivered/read updates.  
10. Force-kill and restore session; confirm keys still decrypt.  
11. Exhaust/claim prekeys; confirm refill path or clear error (no plaintext fallback).

---

## 10. Prioritized next work

1. Confirm CI green on `27bf3f8b…` (or fix any new compile errors).  
2. Add JVM unit tests for envelope version/scheme validation and attachment AEAD round-trip (no network).  
3. Harden Activity lifecycle (cancel jobs, close realtime in `onDestroy`).  
4. Isolate Signal registration/calling behind flags for 6PIN product builds.  
5. Plan applicationId + Firebase project migration as a separate breaking change.  
6. Execute two-device checklist before any “E2EE complete” claim.

---

## 11. What could not be verified (repository-only)

- Live Supabase schema/RLS as deployed  
- Whether migrations are applied  
- FCM delivery  
- Actual email delivery / redirect allow-list  
- Physical encrypt/decrypt interoperability  
- Gradle assemble/test result on the final SHA  

---

## 12. Action required from repository owner

1. Watch CI on latest `work/6pin-milestone-2-rebrand` SHA; share failing logs if any.  
2. Confirm Supabase migrations applied.  
3. Provide two test accounts/devices for E2EE sign-off.  
4. Decide timeline for Signal-stack isolation and applicationId migration.  
5. Do **not** merge to `main` until CI is green and two-device checks pass.
