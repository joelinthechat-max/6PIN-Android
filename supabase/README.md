# 6PIN Supabase project

Project ref: `ncrzeuzeqihxerzggkpa`

This directory tracks the deployed Edge Function source and project-level configuration. The Android app now has an initial Supabase REST/Auth repository foundation under `app/src/main/java/org/thoughtcrime/securesms/supabase/`, documented in `docs/6pin-supabase-android-integration.md`. It is not yet wired to the production chat UI, and libsignal session setup, realtime, encrypted attachments and secure session persistence remain outstanding.

## Edge Functions

- `functions/send-chat-notification`: JWT-protected chat push dispatch. Uses the database RPC `claim_notification_deliveries` for atomic retry claims. Message text is never included in notification payloads.
- `functions/news-feed`: JWT-protected news feed cache. This is separate from core messaging.

Both functions require JWT verification. Do not set `verify_jwt = false`.

## Secrets

Server-only secrets are managed in the Supabase project, not in this repository or the Android app.

- `FCM_SERVICE_ACCOUNT_JSON` — required by `send-chat-notification`.
- `NEWSDATA_API_KEY` — required by `news-feed`.
- Supabase project URL, anon/publishable key and service-role key are supplied by the hosted Edge Function environment. Never copy the service-role key into Android or GitHub.

## Deployment notes

Deploy only after reviewing the tracked function source and confirming the corresponding database migrations are present:

```sh
supabase link --project-ref ncrzeuzeqihxerzggkpa
supabase functions deploy send-chat-notification --project-ref ncrzeuzeqihxerzggkpa
supabase functions deploy news-feed --project-ref ncrzeuzeqihxerzggkpa
```

Do not run migrations from this repository yet. The six continuation migrations have been applied and verified on the live project, but generated SQL migration files have not been synchronized into this repository. Reconstruct and verify the complete migration history before using `supabase db push` or resetting any environment.

## Live database notes

See `docs/6pin-manus-handover-audit.md` for the current table, policy, bucket, migration and E2EE audit. Existing legacy message records have not been modified. The ciphertext-only text payload shape is now accepted, but the Android client still needs to enforce client-side libsignal encryption before writing messages.
