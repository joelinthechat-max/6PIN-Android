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
- The first workflow run was observed as queued at audit time. Its result has not yet been verified.

Status: PARTIAL. Prior packaging is a recorded Manus result, not a fresh local rebuild. The newly added CI run must complete successfully before the build/test baseline can be called verified.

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

Package migration must not be done with a blind global replacement. Java/Kotlin source namespaces, Android application ID, authorities, permissions, deep links, test runner, Firebase config, build variants and generated `BuildConfig`/resource references are separate concerns.

Status: IN PROGRESS. Changes remain on the draft PR branch and have not been merged.

## Milestone 3 — Supabase backend

Existing project:
- Name: `6PIN`
- Project ref: `ncrzeuzeqihxerzggkpa`
- Region: `eu-west-1`
- PostgreSQL: 17.11

Restoration:
- The user explicitly approved restoring this existing project.
- The restore request was accepted by Supabase.
- The latest project status observed during this audit was `COMING_UP`, not `ACTIVE_HEALTHY`.
- Database table inspection and extension listing still fail with a database-not-accessible response.
- Supabase migration listing returned an empty array; because the database is still coming up, this must be rechecked once it becomes healthy.

Existing deployed Edge Functions, inspected but not changed:
- `send-chat-notification`, version 5: authenticates the caller, checks that the caller belongs to the conversation and sent the specified message, filters recipients using mute/block records, and sends a generic push notification without plaintext message content. It depends on existing chat-related tables including `conversation_members`, `messages`, `profiles`, `user_blocks`, `push_devices` and `notification_deliveries`. Their presence, columns and RLS remain unverified while the database is unavailable.
- `news-feed`, version 4: a separate news-fetch/cache function that depends on `news_categories` and `news_articles`. It is not the core messaging backend.

No database schema, storage bucket, RLS policy, or Edge Function has been modified during this continuation. The existing functions are being preserved until their dependencies can be inspected.

## Security and architecture notes

- Keep Signal/libsignal end-to-end encryption on the Android clients. Store ciphertext and public key material only; never upload message plaintext or client private keys.
- Supabase service-role credentials must remain in server-side Edge Function secrets, never in the Android APK or repository.
- Exposed database tables need explicit least-privilege grants and Row Level Security policies.
- The app build script currently contains a Google Maps client key. Verify it is restricted to the appropriate Android package/signing certificate before any public release; do not treat an Android client key as a server secret.
- Preserve applicable upstream AGPL-3.0 notices and copyright attributions.

## Next verified steps

1. Wait for the accepted Supabase restore to reach `ACTIVE_HEALTHY`, then inspect tables, columns, RLS, storage buckets, migrations, extensions and existing function dependencies.
2. Reconcile the actual existing schema with the current `send-chat-notification` function before adding or altering any chat tables.
3. Add only missing schema/policies/functions, verify them with SQL and Supabase security/performance issues, then commit matching migration files to this repository.
4. Check the GitHub Actions run and fix any build/test failures found.
5. Complete the coordinated app identity and visible-brand audit on this branch.
6. Keep the PR draft until build, backend and product-scope checks pass.

## Change safety

- No credentials or service-role keys were added to the repository.
- No Supabase schema or function was changed.
- No commit was made directly to `main`.
- Original upstream source, cryptographic library integration and license notices were preserved.
