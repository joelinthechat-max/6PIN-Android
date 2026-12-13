# 6PIN Android — Milestone 2 Implementation Status

Audit date: 2026-12-12  
Branch: `work/6pin-milestone-2-rebrand`  
Repository access only (no Supabase dashboard, no physical devices, no live FCM verification).

## Status legend

- **COMPLETE** — implemented and verified in this environment
- **IMPLEMENTED** — code exists; external/device verification remains
- **PARTIAL** — substantial code exists; important wiring or verification missing
- **NOT IMPLEMENTED** — missing
- **BLOCKED** — cannot finish without external access

## 1. What was inspected

- Root project layout (Signal Android multi-module tree)
- Branch `work/6pin-milestone-2-rebrand` vs `main`
- `docs/6pin-manus-handover-audit.md`, `docs/6pin-milestone-1-baseline.md`, `docs/6pin-supabase-android-integration.md`
- `app/src/main/java/org/thoughtcrime/securesms/supabase/*`
- `supabase/migrations/*` (device registration + PQ prekeys)
- `.github/workflows/*`
- README (still upstream Signal branding text)

## 2. Architecture (as found)

The repository remains a Signal Android fork. A parallel **6PIN Supabase transport layer** lives under:

`app/src/main/java/org/thoughtcrime/securesms/supabase/`

It does **not** replace Signal’s registration, WebSocket, or message pipeline. Production messaging still initializes Signal service endpoints unless the host app is explicitly rewired.

### Supabase client foundation (IMPLEMENTED)

| Component | File | Role |
|---|---|---|
| Config | `SupabaseConfiguration.kt` | Publishable key + URL; rejects service-role secrets |
| Factory | `SupabaseClientFactory.kt` | Builds client bundle when key is present |
| REST | `SupabaseRestClient.kt` | Authenticated PostgREST / Auth / Storage calls |
| Auth | `SupabaseAuthApi.kt` | Sign-up, password sign-in, refresh, recover, verify, password update, sign-out |
| Session store | `AndroidKeystoreSupabaseSessionStore.kt` | Encrypted local session persistence |
| Chat repo | `SupabaseChatRepository.kt` | Profiles, conversations, ciphertext messages, receipts, device/prekey RPCs |
| Protocol store | `SupabaseSignalProtocolStore.kt` | Keystore-backed identity, prekeys, sessions |
| Libsignal manager | `SupabaseLibsignalManager.kt` | Device register, session bootstrap, encrypt/decrypt envelopes |
| Attachments | `EncryptedAttachmentService.kt` | AES-GCM file encrypt + key envelope via libsignal |
| Realtime | `SupabaseRealtimeClient.kt` | Phoenix websocket postgres_changes for messages/receipts |
| Push registration | `SupabasePushRegistration.kt` | FCM token registration helper |

### Database migrations in repo (IMPLEMENTED — not claimed applied live)

- `supabase/migrations/20261212000100_libsignal_device_prekeys.sql`
- `supabase/migrations/20261212000200_signal_device_registration_and_pq_prekeys.sql`

These define:

- `register_signal_device` RPC (assigns device_number 1–255, advisory lock)
- `claim_device_prekey` RPC (membership-gated, atomic claim, returns Kyber signature)
- Kyber signature constraint on `device_prekeys`
- Unique active `(user_id, device_number)` index

Live project state from prior handover notes (not re-verified here):

- RLS enabled on observed public tables
- Realtime publication includes conversations/messages/receipts
- Edge Function `send-chat-notification` avoids plaintext bodies
- Zero `user_devices` registrations at last external audit
- Existing message rows still largely plaintext body (legacy)

## 3. Feature classification

### Authentication

| Capability | Status |
|---|---|
| Email/password sign-up | IMPLEMENTED (`SupabaseAuthApi.signUp`) |
| Email verification (resend + verify token_hash) | IMPLEMENTED (API only) |
| Password login | IMPLEMENTED |
| Password reset request + update | IMPLEMENTED (API only) |
| Session persistence (Keystore-backed) | IMPLEMENTED |
| Expired session refresh | IMPLEMENTED (`refreshSessionIfNeeded`) |
| Auth-aware navigation / full UI | PARTIAL / NOT wired into main Signal registration flow |
| Logout (local + remote) | IMPLEMENTED |

### Profiles & conversations

| Capability | Status |
|---|---|
| Profile upsert / load | IMPLEMENTED |
| Discoverable profile search | IMPLEMENTED (RLS authoritative) |
| Direct / group conversation create | IMPLEMENTED |
| Membership insert + rollback on failure | IMPLEMENTED |
| Conversation list | IMPLEMENTED |
| Latest-message preview with local decrypt | PARTIAL (decrypt API exists; list UI not integrated) |
| Unread indicators | PARTIAL (receipt APIs exist; UI not integrated) |

### Signal Protocol E2EE

| Capability | Status |
|---|---|
| Identity key generation | IMPLEMENTED |
| Registration ID | IMPLEMENTED |
| Signed EC prekey | IMPLEMENTED |
| Last-resort + one-time Kyber prekeys | IMPLEMENTED |
| Public bundle publish only | IMPLEMENTED |
| Private material never uploaded | IMPLEMENTED by design |
| Keystore-encrypted local store | IMPLEMENTED |
| Device registration RPC | IMPLEMENTED |
| Prekey claim + session build (PQXDH fields) | IMPLEMENTED |
| Per-recipient-device encrypt envelope | IMPLEMENTED |
| Decrypt for this device only | IMPLEMENTED |
| Multi-device routing | IMPLEMENTED in envelope design |
| Two-device interoperability test | BLOCKED (no devices / no live accounts in this environment) |
| Full replacement of Signal transport | NOT IMPLEMENTED |

**Hard rule enforced in repository code:** `SupabaseEncryptedTextPayload` rejects blank ciphertext; chat writes set `body = null` and require `encryption_version > 0`.

### Realtime messaging

| Capability | Status |
|---|---|
| Conversation postgres_changes subscription | IMPLEMENTED |
| Receipt table subscription | IMPLEMENTED |
| Heartbeat / close | IMPLEMENTED |
| Re-read through PostgREST + local decrypt | PARTIAL (callback only; host app must re-fetch) |
| Offline queue / dedupe pipeline | PARTIAL |

### Receipts

| Capability | Status |
|---|---|
| Delivered / read upsert | IMPLEMENTED |
| List receipts | IMPLEMENTED |
| Multi-device semantics | PARTIAL |
| UI status indicators | NOT wired |

### Encrypted attachments

| Capability | Status |
|---|---|
| AES-256-GCM local encrypt | IMPLEMENTED |
| Ciphertext-only Storage upload | IMPLEMENTED |
| Key + metadata inside libsignal envelope | IMPLEMENTED |
| Download + integrity (size + SHA-256) | IMPLEMENTED |
| Generic attachment DB metadata only | IMPLEMENTED |
| End-to-end device test | BLOCKED |

### Push notifications

| Capability | Status |
|---|---|
| Client token registration helper | IMPLEMENTED |
| Edge Function plaintext exclusion (prior audit) | IMPLEMENTED (server-side; not re-executed here) |
| Live FCM delivery verification | BLOCKED |

### UI / branding

| Capability | Status |
|---|---|
| App display name 6PIN | IMPLEMENTED (prior work) |
| Launcher assets | IMPLEMENTED (prior work) |
| Supabase auth / chat Compose/Activity screens | NOT IMPLEMENTED as primary flow |
| Encryption status indicators in chat UI | NOT IMPLEMENTED |
| Application ID migration off `org.thoughtcrime.securesms` | NOT IMPLEMENTED |
| Removal of Signal calling / service endpoints from release path | NOT IMPLEMENTED |

### Testing & CI

| Capability | Status |
|---|---|
| Unit tests for supabase package | PARTIAL / not evidenced as green |
| `./gradlew assembleDebug` in this session | NOT EXECUTED (full Signal tree; no claim) |
| CI workflows present | IMPLEMENTED (`android-ci.yml`, etc.) |
| CI green result claimed | NOT CLAIMED |

## 4. Security measures present in code

1. Publishable key only in client; configuration rejects secret-looking keys.
2. Ciphertext-only message writes; legacy body column not selected on read.
3. Private identity / prekeys / sessions encrypted with Android Keystore AES-GCM.
4. Attachment bytes encrypted before Storage; decryption keys only inside libsignal envelopes.
5. Device registration and prekey claim are SECURITY DEFINER RPCs with membership checks.
6. Notification dispatch path documented to avoid message text.

## 5. Security limitations

1. Parallel stack: Signal service code remains in the app; production must isolate or remove it.
2. No two-device proof of session interoperability in this environment.
3. Existing DB message rows may still contain plaintext bodies until clients exclusively write ciphertext and data is migrated/rotated.
4. Realtime client signals change only; host must enforce decrypt-or-hide for undecryptable rows.
5. Application ID, Firebase project, and signing identity still Signal-oriented.
6. Live RLS evaluation as non-member was not re-run from this session.

## 6. Environment variables / local build

```bash
./gradlew :app:assemblePlayProdDebug \
  -PSUPABASE_PUBLISHABLE_KEY="$SUPABASE_PUBLISHABLE_KEY"
# optional:
# -PSUPABASE_URL="https://<project-ref>.supabase.co"
```

Never pass `service_role` or `sb_secret_*` keys into the Android build.

## 7. Remaining external configuration

- Confirm migrations applied on project `ncrzeuzeqihxerzggkpa` (or current 6PIN project)
- Auth email templates + redirect deep links for verification/recovery
- FCM service account secret on Edge Function
- Restricted Google Maps key (if retained)
- New application ID + Firebase registration for public release
- Two physical accounts/devices for encrypt/decrypt/receipt/attachment/push tests

## 8. Features that still require two-device testing

1. Device registration + prekey upload
2. Cross-device session establishment (including Kyber path)
3. Ciphertext send/receive and correct device targeting
4. Delivery/read receipt visibility
5. Attachment encrypt → upload → download → decrypt
6. Push notification without plaintext body
7. Identity change / missing prekey failure modes

## 9. Recommended next engineering sequence

1. Wire Supabase Auth into a dedicated 6PIN login/registration UI path (do not half-replace Signal registration).
2. After login: register device → upload prekeys → create/open conversation → establish sessions.
3. Chat screen: send via `SupabaseLibsignalManager.encryptForConversation` + `sendEncryptedTextMessage`; receive via list/realtime + `decryptForThisDevice`.
4. Hide undecryptable ciphertext; never show raw envelopes as message text.
5. Add focused unit tests for envelope encode/decode and attachment AEAD (no network).
6. Keep PR draft until assemble + unit tests + two-device checklist pass.

## 10. Honest acceptance against Final Acceptance Criteria

| Criterion | Verdict |
|---|---|
| Android project compiles | NOT VERIFIED in this session |
| Authentication integrated | PARTIAL (API + session store; UI path incomplete) |
| Profiles / conversations | IMPLEMENTED (repository); UI incomplete |
| Signal key registration | IMPLEMENTED (code + SQL) |
| Real cryptographic sessions | IMPLEMENTED in code; BLOCKED for live proof |
| Encrypt before transmission | IMPLEMENTED in repository path |
| Decrypt locally | IMPLEMENTED |
| Ciphertext stored in Supabase | IMPLEMENTED for new writes |
| Multi-device routing | IMPLEMENTED in envelope |
| Delivery/read receipts | IMPLEMENTED (API) |
| Attachments encrypted before upload | IMPLEMENTED |
| Notification payloads no plaintext | IMPLEMENTED server-side (prior); not re-verified |
| RLS/migrations maintained | IMPLEMENTED in repo migrations |
| Tests cover critical paths | PARTIAL |
| CI configured and passing | Configured; pass NOT CLAIMED |
| Documentation accurate | THIS DOCUMENT |

**Milestone 2 is not COMPLETE.** The cryptographic and transport foundation is substantial and correctly oriented (ciphertext-only, Keystore private material, PQXDH-capable prekey fields). Product integration, UI, application-ID migration, and two-device verification remain open.
