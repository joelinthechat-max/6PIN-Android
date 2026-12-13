# 6PIN Android Supabase client foundation

This branch adds a first Android-side Supabase REST/Auth integration layer in the
app/src/main/java/org/thoughtcrime/securesms/supabase/ directory.

## Build configuration

The project URL defaults to the existing 6PIN Supabase project. Supply the
publishable key at build time; do not commit it to Git:

- Gradle property: -PSUPABASE_PUBLISHABLE_KEY=...
- Or environment variable: SUPABASE_PUBLISHABLE_KEY
- SUPABASE_URL can also be overridden with a Gradle property or environment variable.

Example build command:

    ./gradlew :app:assemblePlayProdDebug -PSUPABASE_PUBLISHABLE_KEY="$SUPABASE_PUBLISHABLE_KEY"

Only the Supabase publishable key belongs in a mobile app. Never use a
service_role key or an sb_secret_ key in Android, Gradle properties committed
to source control, or a public build artifact.

## Included contracts

- SupabaseClientFactory creates a shared bundle of the encrypted session store, REST client, Auth API, and chat repository. It returns null until a publishable key is provided.

- SupabaseConfiguration reads build-time configuration and rejects secret keys.
- SupabaseRestClient adds the publishable API key and the current user's access
  token, and executes network calls off the main thread.
- SupabaseAuthApi supports email/password sign-up, sign-in, refresh, current-user
  lookup, and sign-out. When given the encrypted session store, it saves and clears sessions.
- SupabaseChatRepository reads the signed-in user's profile/conversations/messages,
  creates direct/group conversations, sends ciphertext-only text messages, and
  registers an Android FCM token.
- Message reads intentionally do not request the legacy plaintext body column.
  New text writes set body = null, include ciphertext, and require a positive
  encryption_version.

## Required app integration still outstanding

This is a transport and repository foundation, not a complete messenger. The
calling application still has to provide and wire:

1. An encrypted on-device SupabaseSessionProvider implementation. The included
   interface intentionally does not persist access or refresh tokens.
2. The registration/login UI and lifecycle wiring. Call refreshSessionIfNeeded before authenticated requests when resuming the app.
3. A real libsignal session/key-bootstrap layer that produces the ciphertext
   passed to SupabaseEncryptedTextPayload. The payload wrapper validates the
   shape only; it does not encrypt bytes and must not be mistaken for E2EE.
4. Repository/ViewModel integration with the app's chat list and conversation UI.
5. Realtime message/receipt subscriptions, delivered/read receipt updates, offline
   retry/queue semantics, and conflict handling.
6. Client-side attachment encryption, key-envelope delivery, and encrypted
   Supabase Storage upload/download.
7. FCM token lifecycle wiring and two-account/device end-to-end tests.
8. Removal or isolation of remaining Signal-owned service endpoints and
   calling-related code before a production release.

Do not route production messages through this layer until the libsignal
implementation and two-account verification are complete.

## Database safety

No database DDL, migrations, stored data, RLS policies, buckets, or Edge Functions
are changed by this Android client foundation. The live project has migration
history that is not yet fully mirrored in this repository. Do not run
supabase db push, reset, or replay reconstructed migrations until the complete
migration source history has been reconciled and reviewed.
