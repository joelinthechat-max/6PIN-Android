# 6PIN Android — Manus Handover and Continuation Audit

Audit date: 2026-12-12

## Repository state

- Repository: `joelinthechat-max/6PIN-Android`
- Default branch: `main`
- Active work branch: `work/6pin-milestone-2-rebrand`
- Pull request: #1, draft, targeting `main`
- The original Signal-Android source tree and upstream history remain intact.
- No changes in this work have been merged into `main`.

## Milestone 1 — Foundation and build verification

The original report is `docs/6pin-milestone-1-baseline.md`.

Recorded baseline:
- Gradle wrapper 9.6.0; Android Gradle Plugin 9.4.0; Kotlin 2.2.20.
- Java/JVM target 21; compile SDK 37; target SDK 36; min SDK 23; Build Tools 36.0.0.
- The original Play Prod Debug APK variants were reported packaged successfully by the prior Manus build.
- Unit tests did not pass in that environment: 6,083 discovered; 3,281 failed; 0 errors; 37 skipped.
- The reported common failure was missing ARM64 Conscrypt JNI during Robolectric initialization.

Continuation:
- Added `.github/workflows/android-ci.yml` to build `:Signal-Android:assemblePlayProdDebug` and run `:Signal-Android:testPlayProdDebugUnitTest` on an Ubuntu x86-64 GitHub runner.
- CI initially failed before Gradle because Android SDK package `tools` is retired. The workflow was changed to use `android-actions/setup-android@v4`.
- API 37 is published as SDK package `platforms;android-37.0`; the workflow installs this package and creates the `android-37` SDK-directory alias expected by the project's `compileSdk = 37`.
- Latest workflow run at audit time was still running through SDK package installation; no fresh Gradle build or unit-test result is claimed.

Status: PARTIAL. Prior packaging is a recorded Manus result, not a fresh rebuild. Await a completed CI run and inspect APK/test artifacts.

## Milestone 2 — Rebranding

Changes on `work/6pin-milestone-2-rebrand`:
- Default app display name is now 6PIN.
- Generated APK archive base name is now 6PIN.
- Replaced the adaptive launcher background, foreground and monochrome vector assets with a 6PIN chat-mark.
- Added a vector launcher fallback for Android versions below API 26.
- Added the Android build/unit-test workflow described above.

Still outstanding:
- Explicit application ID migration. The Android namespace remains `org.thoughtcrime.securesms`; the Gradle file does not currently declare a separate 6PIN application ID.
- Full user-facing Signal wording, links, domains, service URLs and branding audit.
- Review/removal of Signal-only service integrations and calling-related product paths from the initial 6PIN release, without deleting libsignal cryptography.
- Full build and UI/device regression verification.
- Confirm package ID, signing setup and Firebase/FCM registration details before publishing under a new Android identity.

The source still initializes Signal's original account, REST, websocket and message sender/receiver stack. Its Gradle BuildConfig still has Signal service endpoints and call-related endpoint constants; the manifest includes call activities and calling-related permissions. Supabase has not yet been wired into the Android application. This must be implemented as an intentional transport/backend migration, not by changing URL constants or blindly deleting Signal code.

Package migration must not be done with a blind global replacement. Java/Kotlin source namespaces, Android application ID, authorities, permissions, deep links, test runner, Firebase config, build variants and generated `BuildConfig`/resource references are separate concerns.

Status: IN PROGRESS. Changes remain on the draft PR branch and have not been merged.

## Milestone 3 — Supabase backend

Existing project:
- Name: `6PIN`
- Project ref: `ncrzeuzeqihxerzggkpa`
- Region: `eu-west-1`
- PostgreSQL: 17.11
- Status: `ACTIVE_HEALTHY` after the user's explicit approval to restore it.

Live backend inventory:
- 32 public tables; all observed public tables have Row Level Security enabled.
- 33 migrations recorded in the project's migration history, including the two safe continuation migrations below.
- Three private Storage buckets: `6pin-media`, `6pin-profiles`, and `6pin-status`.
- Realtime publication includes `conversation_members`, `conversations`, `message_receipts`, and `messages`.
- Existing server-side helpers and triggers enforce membership checks, message identity, receipt timestamp rules, conversation ordering and status expiry.
- Existing row counts: 5 Auth users, 5 profiles, 3 conversations, 8 messages, 3 attachment rows, 0 registered `user_devices`, and 3 push-device rows. Message content was not retrieved for this audit.

Existing deployed Edge Functions, inspected but not changed:
- `send-chat-notification`, version 5: authenticates the caller, checks that the caller belongs to the conversation and sent the specified message, filters recipients using mute/block records, and sends a generic notification without plaintext message content. It depends on `conversation_members`, `messages`, `profiles`, `user_blocks`, `push_devices` and `notification_deliveries`.
- `news-feed`, version 4: a separate news-fetch/cache function that depends on `news_categories` and `news_articles`. It is not the core messaging backend.
- Neither function was modified in this continuation.

Safe database improvements applied and verified:
1. Migration `20261212094557_add_notification_deliveries_recipient_index` adds an index on `public.notification_deliveries(recipient_id)`, covering an unindexed foreign key detected by the database linter.
2. Migration `20261212095034_allow_ciphertext_only_text_messages` changes the `message_content_required` check so a text message may contain either a legacy body or ciphertext. Existing records were not altered. The encryption-shape check still requires `ciphertext` and a positive `encryption_version` to be present together.

Important E2EE limitation:
- The eight existing message rows were counted by type and encryption-column presence only: five text, two image and one file. All eight currently have a non-null `body` and null `ciphertext`/null `encryption_version`.
- Their contents have not been read, copied, or rewritten. They have been preserved.
- The new constraint enables ciphertext-only text writes but does not force all clients to encrypt. Existing plaintext compatibility remains until the Android client is migrated. Do not describe the app/backend as E2EE-complete.
- `user_devices` currently has zero device-key registrations. The Android app still needs secure device/key registration and a compatible prekey/session bootstrap using libsignal; do not implement custom cryptography.
- Before production, new client writes must encrypt on-device; attachment bytes and sensitive metadata must be encrypted before upload; never upload client private keys.

Current Supabase lint/audit findings:
- Auth leaked-password protection is disabled. Supabase documents this setting as available on Pro and above; do not upgrade the project plan or incur a charge without explicit user approval.
- Six multiple-permissive-policy performance warnings remain across admin broadcasts, news and status policies. These policies combine distinct admin/recipient or owner/viewer use cases; do not remove access logic merely to silence the linter.
- An unindexed foreign key on notification delivery recipients was fixed and verified. Unused-index notices remain; current data volume is too small to justify dropping them.
- No general health issues were reported by the Supabase health check.

## Security and architecture notes

- Keep Signal/libsignal end-to-end encryption on the Android clients. Store ciphertext and public key material only; never upload message plaintext or client private keys.
- Supabase service-role credentials must remain in server-side Edge Function secrets, never in the Android APK or repository.
- Exposed database tables need explicit least-privilege grants and Row Level Security policies.
- The app build script contains a Google Maps Android client key. Verify it is restricted to the eventual package name and signing certificate before any public release.
- Preserve applicable upstream AGPL-3.0 notices and copyright attributions.
- Existing database rows and Edge Functions were preserved except for the two explicit schema migrations listed above.

## Next verified steps

1. Finish the Android CI run and fix any build/test failures found.
2. Build the Supabase Android integration against the existing Signal UI and libsignal, selecting dependencies that are compatible with the repository's Kotlin 2.2.20 / AGP 9.4.0 / Java 21 toolchain and minSdk 23. Do not blindly upgrade the build stack.
3. Design and implement device key registration, signed/prekey distribution, ciphertext message persistence, group-key/device-key envelopes and key rotation using libsignal's supported APIs.
4. Implement Auth, profile creation, contacts, conversations, message Realtime, encrypted Storage, receipts and FCM token registration; test owner/member isolation and non-member access.
5. Review notification delivery retries/idempotency and test the existing `send-chat-notification` function without leaking message plaintext.
6. Complete the coordinated 6PIN application identity, branded resources, Signal visible-string/domain review and removal of calling features from the initial product.
7. Keep the PR draft until build, backend, crypto integration and product-scope checks pass.

## Change safety

- No service-role or other backend secret was added to the repository.
- Existing message rows were not read, overwritten or deleted.
- Existing Edge Functions were inspected but not changed.
- Database changes were limited to the two named, verified migrations.
- No commit was made directly to `main`.
- Original upstream source, libsignal integration and license notices were preserved.
