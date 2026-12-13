# Milestone 2 — Current branch verification addendum

Audit date: 2026-12-12  
Branch: `work/6pin-milestone-2-rebrand`  
Audited branch head: `683af006b4315bfb81c31c5ae2682ed9dbe3dfa1`

This addendum corrects inaccurate statements in the original Milestone 2 report. It records what is visible in repository source at the audited branch head; it does not claim live Supabase, FCM, or two-device verification.

## Correction: a primary 6PIN login-to-chat path exists

The original report classified the Supabase UI path as not implemented. That is incorrect for this branch.

Evidence:

- `app/src/main/AndroidManifest.xml` declares `.auth.SupabaseAuthActivity`.
- The launcher alias `.RoutingActivity` has MAIN/LAUNCHER filters and targets `.auth.SupabaseAuthActivity`.
- `SupabaseAuthActivity.onCreate` creates the Supabase client bundle and restores a saved session or displays the 6PIN sign-in screen.
- The activity contains sign-up, sign-in, email verification resend/callback, password recovery, and sign-out flows.
- `openMainApp()` loads/creates the profile, constructs `SupabaseSignalProtocolStore` and `SupabaseLibsignalManager`, and attempts device registration before showing the chat home.
- `showChatHome()` and `refreshConversations()` render the conversation list and allow starting a new chat.
- `prepareConversationForSending()` establishes sessions and gates the composer until recipient device sessions are ready.
- `sendCurrentMessage()` calls `encryptForConversation()` before `sendEncryptedTextMessage()`.
- The receive path calls `decryptForThisDevice()`; undecryptable content is shown as a locked/unavailable message rather than raw ciphertext.
- Attachment sending uses `EncryptedAttachmentService.send()`; the receive path offers download/decryption.
- Conversation realtime subscriptions call back into the activity to refresh messages.

This is a real, launcher-reachable 6PIN-specific Activity path. It is currently implemented with Android Views rather than a dedicated Jetpack Compose screen, and it is separate from the inherited Signal MainActivity and Signal chat UI. Therefore the accurate classification is **IMPLEMENTED (dedicated native Activity path; not Compose/MainActivity integration)**, not NOT IMPLEMENTED.

## Updated status matrix

| Area | Repository evidence | Honest status |
|---|---|---|
| Launcher routes into 6PIN auth | Manifest `.RoutingActivity` alias targets `.auth.SupabaseAuthActivity` | IMPLEMENTED |
| Email/password UI and auth callbacks | `SupabaseAuthActivity.kt` + `SupabaseAuthApi.kt` | IMPLEMENTED in code; live email delivery not verified |
| Session persistence | `AndroidKeystoreSupabaseSessionStore.kt` | IMPLEMENTED in code |
| Profile and conversation UI | `SupabaseAuthActivity.kt` calls `SupabaseChatRepository` | IMPLEMENTED in code |
| Device registration and libsignal sessions | `SupabaseLibsignalManager.kt` + protocol store + migrations | IMPLEMENTED in code; two-device proof BLOCKED |
| Ciphertext-only message writes | `sendCurrentMessage` encrypts before repository write; repository sets `body = null` | IMPLEMENTED in code |
| Receive/decrypt and receipts | Activity receive path + repository receipt methods | IMPLEMENTED in code; server behavior/device semantics unverified |
| Realtime | `SupabaseRealtimeClient.kt` and Activity subscription | IMPLEMENTED in code; reconnect/resilience needs review |
| Encrypted attachments | `EncryptedAttachmentService.kt` | IMPLEMENTED in code; end-to-end test unverified |
| Push | registration helper and Edge Function source | IMPLEMENTED in code; live FCM delivery unverified |
| Compose integration with inherited MainActivity | Dedicated Activity is Views-based and not the Signal MainActivity navigation | NOT IMPLEMENTED |
| Application ID migration | Namespace and package remain `org.thoughtcrime.securesms`; flavor applicationId needs explicit review | NOT IMPLEMENTED / requires migration plan |
| Signal service/calling isolation | Signal endpoints and inherited services remain in source/build config | NOT IMPLEMENTED |
| Two-device interoperability | No physical-device test evidence in this repository audit | BLOCKED |
| Build and unit tests | CI run for this exact SHA was in progress at audit time | PENDING; do not claim pass |

## CI evidence at audit time

GitHub Actions run `49022357330` ("Android build and unit tests") was running against the exact audited SHA. Its setup and Android SDK installation steps had passed; the Gradle build/unit-test step was still in progress. Run `49022357325` ("Android CI") was queued. No green result is claimed here.

Previous run `49015511744` ("Android build and unit tests") on parent SHA `6d90bc5b383928790683b6046639d131c674d122` had failed. Its logs must be inspected before concluding whether the current changes fixed the failure.

## What should happen next

1. Do not rebuild the login/chat flow from scratch. Review and improve the existing launcher-reachable Activity.
2. Review its lifecycle, coroutine cancellation, session refresh, registration idempotency, device-key rotation, and error handling.
3. Add focused tests for libsignal envelope routing/validation and attachment AES-GCM authentication/integrity. Avoid tests that only assert non-empty strings.
4. Review Supabase migrations and Edge Function against the actual Kotlin request/response contracts.
5. Isolate inherited Signal service endpoints and calling features behind a release-safe boundary.
6. Plan the application ID migration as a dedicated breaking-change task; do not casually rename the namespace or package.
7. Verify CI on the current head and arrange two independent test accounts/devices before claiming E2EE complete.

**Milestone 2 remains NOT COMPLETE.** The primary UI path exists in code, but build/CI, live backend behavior, security review, and two-device E2EE interoperability remain unverified.
