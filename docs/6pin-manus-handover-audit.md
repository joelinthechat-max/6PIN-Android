# 6PIN Android — Manus Handover Audit

Audit date: 2026-12-12

## Repository state

- Repository: `joelinthechat-max/6PIN-Android`
- Default branch: `main`
- Working branch created for the next work: `work/6pin-milestone-2-rebrand`
- Original Signal-Android source tree and upstream history are present.
- The most recent baseline commit is `94ec2db8fc8ecf5ad4dbe6dcc6572b9a2d7410f6`.

## Milestone 1 — Foundation and build verification

The baseline report is at `docs/6pin-milestone-1-baseline.md`.

Recorded findings:
- Gradle wrapper 9.6.0; Android Gradle Plugin 9.4.0; Kotlin 2.2.20.
- Java/JVM target 21; compile SDK 37; target SDK 36; min SDK 23; Build Tools 36.0.0.
- The original Play Prod Debug APKs were generated in Manus's build environment.
- Unit tests did not pass: 6,083 discovered; 3,281 failed; 0 errors; 37 skipped.
- The reported failure was missing ARM64 Conscrypt JNI library during Robolectric initialization.
- No GitHub Actions workflow runs were found during this audit.

Status: PARTIAL. APK packaging is reported successful, but unit-test verification is blocked and needs a repeatable CI/build run.

## Milestone 2 — Rebranding

A separate branch was created to avoid modifying `main`.

Changes made on `work/6pin-milestone-2-rebrand`:
- Application display name changed from Signal to 6PIN in the default string resource.
- Generated APK archive base name changed from Signal to 6PIN.

Not yet completed:
- Launcher icon and adaptive/monochrome icon assets.
- Application ID/package migration.
- User-facing Signal branding and URL audit.
- Build and UI regression verification.

Important package note:
- Current Android namespace is `org.thoughtcrime.securesms`.
- Package identity must not be changed with a blind global replace. The manifest, component references, test runner, Firebase configuration, generated BuildConfig/R classes, and app links need a coordinated migration plan.

Status: IN PROGRESS. The two changes above are isolated on the working branch and have not been merged to `main`.

## Milestone 3 — Supabase

The connected Supabase organization contains a project named `6PIN`:
- Project ref: `ncrzeuzeqihxerzggkpa`
- Region: `eu-west-1`
- Status: INACTIVE

The project API reports two deployed Edge Functions:
- `news-feed` (version 4)
- `send-chat-notification` (version 5)

The database table and migration listing calls failed because the database is not currently accessible while the project is inactive. Therefore, the existing schema, RLS policies, and migrations have not been verified. The two functions have not been assumed to be 6PIN messaging functions and have not been modified.

No Supabase project was restored, no schema was changed, and no resources were overwritten during this audit.

Status: BLOCKED pending safe access to the existing project and inspection of its current resources.

## Next actions

1. Re-run baseline build and unit tests in a reproducible environment or CI.
2. Complete icon assets and visible branding on the working branch.
3. Plan the package/application ID migration and validate dependent configuration before changing it.
4. Restore/access the existing Supabase 6PIN project only after confirming the plan/cost implications.
5. Inspect existing migrations, tables, RLS, buckets, and Edge Function source before designing or applying any new backend changes.

## Safety of changes

No secrets were added to the repository. No existing Supabase resources were modified. The original upstream source and license notices were retained.
