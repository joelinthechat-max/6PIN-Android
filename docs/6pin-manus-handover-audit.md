# 6PIN Android — Manus Handover and Continuation Audit

Audit date: 2026-12-12

## Repository state

- Repository: `joelinthechat-max/6PIN-Android`
- Default branch: `main`
- Active work branch: `work/6pin-milestone-2-rebrand`
- Pull request: #1, draft, targeting `main`
- Original Signal-Android source tree and upstream history remain intact.
- No changes in this work have been merged into `main`.

## Milestone 1 — Foundation and build verification

The original report is `docs/6pin-milestone-1-baseline.md`.

Recorded baseline:
- Gradle wrapper 9.6.0; Android Gradle Plugin 9.4.0; Kotlin 2.2.20.
- Java/JVM target 21; compile SDK 37; target SDK 36; min SDK 23; Build Tools 36.0.0.
- The original Play Prod Debug APK variants were reported packaged successfully by Manus.
- Unit tests did not pass in that environment: 6,083 discovered; 3,281 failed; 0 errors; 37 skipped.
- Reported common failure: missing ARM64 Conscrypt JNI during Robolectric initialization.

Continuation:
- Added `.github/workflows/android-ci.yml` to build `:Signal-Android:assemblePlayProdDebug` and run `:Signal-Android:testPlayProdDebugUnitTest` on Ubuntu x86-64.
- Replaced retired Android SDK setup action with `android-actions/setup-android@v4`.
- Android 17 API 37 is installed as `platforms;android-37.0`; CI installs this package and creates the SDK path alias expected by the project's `compileSdk = 37`.
- Latest run at this audit time had passed SDK installation and was executing the Gradle build/test step. No passing build or test result is claimed until the run completes and artifacts/reports are checked.

Status: PARTIAL. Prior packaging is a recorded Manus result, not a fresh rebuild. The current CI run must finish before the build/test baseline is verified.

## Milestone 2 — Rebranding

Changes on `work/6pin-milestone-2-rebrand`:
- Default app display name is 6PIN.
- Generated APK archive base name is 6PIN.
- Adaptive launcher background, foreground and monochrome vector assets now use a 6PIN chat mark.
- Added a legacy vector launcher fallback for Android versions below API 26.
- Added the Android build/unit-test workflow.
- Updated this continuation audit and the draft PR description.

Still outstanding:
- Explicit application ID migration. The Android namespace remains `org.thoughtcrime.securesms`; no final 6PIN application ID has been applied.
- Full user-facing Signal wording, links, domains and service URL audit.
- Review/removal of Signal-only service integrations and calling-related product paths from the initial 6PIN release, without deleting libsignal cryptography.
- Full build and UI/device regression verification.
- Confirm package ID, signing setup and Firebase/FCM registration details before publishing under a new Android identity.

The source still initializes Signal's original account, REST, websocket and message sender/receiver stack. The Gradle BuildConfig still contains Signal service endpoints and call-related constants; the manifest includes call activities and calling-related permissions. Supabase is not yet wired into the Android app. This must be an intentional transport/backend migration, not URL substitutions or a blind deletion of Signal code.

Do not globally replace `org.thoughtcrime.securesms`. Java/Kotlin namespace, Android application ID, authorities, permissions, deep links, test runner, Firebase config, build variants and generated `BuildConfig`/resource references must be migrated together.

Status: IN PROGRESS. Changes remain on the draft PR branch and have not been merged.

## Milestone 3 — Supabase backend

Existing project:
- Name: `6PIN`
- Project ref: `ncrzeuzeqihxerzggkpa`
- Region: `eu-west-1`
- PostgreSQL: 17.11
- Status: `ACTIVE_HEALTHY` after the user's explicit approval to restore it.

Live backend inventory:
- 32 public tables; all observed public tables have RLS enabled.
- 36 recorded migrations, including five continuation migrations below.
- Three private Storage buckets: `6pin-media`, `6pin-profiles`, and `6pin-status`.
- Realtime publication includes `conversation_members`, `conversations`, `message_receipts`, and `messages`.
- Existing SQL helpers/triggers enforce membership, message identity, receipt timestamp rules, conversation ordering and status expiry.
- Aggregate counts only: 5 Auth users, 5 profiles, 3 conversations, 8 messages, 3 attachment rows, 0 registered `user_devices`, and 3 push-device rows. Message content was not retrieved.

Existing deployed Edge Functions:
- `send-chat-notification`, version 7: verifies the JWT, verifies that caller is a conversation member and the message sender, filters recipients by mute/block state, and sends a generic notification without message text. It uses the server-side FCM service account secret and removes unregistered tokens.
- `news-feed`, version 5: separate news-fetch/cache feature, not core messaging.
- The news function was inspected but not changed.

Continuation migrations applied and verified:
1. `20261212094557_add_notification_deliveries_recipient_index`: adds an index on `public.notification_deliveries(recipient_id)` to cover an unindexed foreign key.
2. `20261212095034_allow_ciphertext_only_text_messages`: allows text messages to use a ciphertext-only payload while keeping legacy body-only compatibility. No existing rows were altered.
3. `20261212095227_respect_profile_discoverability_for_avatars`: changes the private avatar bucket's SELECT policy to call the same `private.is_profile_discoverable()` helper as profile rows. It no longer allows avatar reads merely because a profile record exists.
4. `20261212095334_retry_stale_notification_deliveries`: adds a server-side RPC for atomic notification delivery claims. Only the JWT role `service_role` may execute it; `anon` and `authenticated` cannot.
5. `20261212095404_fix_notification_claim_conflict_target`: fixes the RPC's named primary-key conflict target.

Notification retry behavior:
- The deployed `send-chat-notification` function now calls `claim_notification_deliveries`.
- A delivery is initially claimed once, or may be reclaimed after five minutes if no successful `sent_at` exists. Already-sent recipients are not reclaimed.
- SQL verification confirmed the RPC is SECURITY DEFINER with an empty search path, denies execution to `anon` and `authenticated`, and grants execution to `service_role`.
- A dry run with a simulated service-role JWT and an empty recipient array passed and touched no delivery rows. A real FCM notification was deliberately not sent to any existing account, so full live push delivery still needs an app-driven test.

Important E2EE limitation:
- Eight existing message rows were counted only by type/encryption-column presence: five text, two image and one file. All eight have non-null `body` and null `ciphertext`/`encryption_version`.
- Message contents have not been read, copied, or rewritten. The rows remain untouched.
- The new text constraint enables ciphertext-only writes but does not yet force all clients to encrypt. Legacy plaintext compatibility remains until the Android app is migrated. Do not describe the app/backend as E2EE-complete.
- `user_devices` currently has zero device-key registrations. The Android app still needs secure device/key registration and prekey/session bootstrap using libsignal's supported APIs; do not implement custom cryptography.
- Before production, new client writes must encrypt on-device; attachment bytes and sensitive metadata must be encrypted before upload; never upload client private keys.

Current Supabase audit findings:
- Auth leaked-password protection is disabled. Supabase documents this feature as Pro plan or above; do not upgrade the project or incur a charge without explicit approval.
- Six multiple-permissive-policy performance warnings remain across admin broadcasts, news and status. These policies combine distinct admin/recipient or owner/viewer use cases; do not remove access logic merely to silence the linter.
- The unindexed notification-delivery recipient foreign key was fixed and verified. Unused-index notices remain; current data volume is too small to justify dropping them.
- No general health issues were reported by the Supabase health check.

## Security and architecture notes

- Keep Signal/libsignal end-to-end encryption on Android clients. Store ciphertext and public key material only; never upload message plaintext or client private keys.
- Supabase service-role credentials stay in server-side Edge Function secrets, never in the Android APK or repository.
- Public tables have RLS; private media/profile/status bucket policies are scoped to conversation membership, profile discoverability, ownership or eligible status viewers.
- The app build script contains a Google Maps Android client key. Verify it is restricted to the eventual package name and signing certificate before public release.
- Preserve AGPL-3.0 notices and upstream copyright attributions.

## Next steps

1. Finish the current Android CI run, inspect build artifacts and unit-test reports, and fix all reproducible failures.
2. Integrate Supabase Auth, PostgREST, Realtime, Storage and Functions in Android using dependencies compatible with Kotlin 2.2.20 / AGP 9.4.0 / Java 21 / minSdk 23. Do not blindly upgrade the build stack.
3. Implement libsignal-based device registration, signed/one-time prekey distribution, session bootstrap, ciphertext message writes and encrypted attachment uploads.
4. Implement profile/contact/conversation/message/receipt/presence flows and FCM device registration; validate RLS as both members and non-members.
5. Test notification retries and multi-device behavior through app-driven test accounts without exposing message text.
6. Complete the coordinated 6PIN application ID, Firebase identity, branding/domain audit and removal of calling features from the initial release.
7. Keep the PR draft until build, backend, crypto integration and device regression checks pass.

## Change safety

- No service-role key or backend secret was added to the repository.
- Existing message rows were not read, overwritten or deleted.
- Existing Edge Functions were preserved except for the push retry correction.
- Database changes are limited to the five named migrations.
- No changes were made directly to `main`.
- Original upstream source, libsignal integration and license notices were preserved.
