# Independent Grok review — 6PIN Android Milestone 2

You have access to **this GitHub repository only**. Do not assume access to Supabase Dashboard, AWS, Firebase Console, physical Android devices, secrets, or any external account. Do not claim to have used those systems.

Repository: `joelinthechat-max/6PIN-Android`  
Branch to review: `work/6pin-milestone-2-rebrand`

## Your role

Act as an independent senior Android, Kotlin, application-security, and Signal Protocol reviewer. Review the actual current branch contents. Do not trust prior status documents blindly: verify every important claim against source, migrations, workflows, and tests. In particular, inspect the launcher alias and `SupabaseAuthActivity`; a prior report incorrectly claimed that no launcher-reachable 6PIN auth/chat path existed.

## Review scope

1. **App entry and UI wiring**
   - Trace MAIN/LAUNCHER through activity aliases to the actual entry Activity.
   - Trace sign-up, sign-in, verification, recovery, session restoration, logout, and navigation into chat.
   - Trace profile search, direct conversation creation, conversation list, conversation open, and composer.
   - Identify any mismatch between the 6PIN Activity path and inherited Signal MainActivity/chat flows.
   - State clearly that this Activity uses Android Views or Compose, based on source evidence.

2. **Libsignal correctness**
   - Verify the exact libsignal APIs and version used.
   - Trace identity, registration ID, signed EC prekey, one-time EC/Kyber prekeys, signature verification, prekey claiming, session establishment, encrypt/decrypt, and session persistence.
   - Check device-number consistency, registration idempotency, prekey exhaustion/refill, replay/deduplication, identity changes, and concurrent session mutations.
   - Do not call the implementation secure merely because it imports libsignal or names PQXDH. Identify whether the implementation actually follows the selected library's supported protocol/API contract.

3. **Message and receipt pipeline**
   - Verify encryption occurs before any network write.
   - Verify database writes exclude plaintext and message reads do not select legacy plaintext.
   - Verify recipient-device routing and that only the intended device decrypts.
   - Review realtime auth, subscription filters, heartbeat, close, reconnect, and duplicate events.
   - Verify delivered/read receipt semantics and multi-device behavior.

4. **Attachment security**
   - Verify AES-GCM key/IV generation, key transport only inside the libsignal envelope, ciphertext-only storage, authenticated decryption, path validation, size checks, integrity checks, cleanup, and key/byte lifetime.
   - Identify metadata leakage and resource-exhaustion risks.

5. **Supabase and backend contracts**
   - Compare Kotlin REST/RPC calls with SQL migrations and Edge Function request/response contracts.
   - Review RLS assumptions, SECURITY DEFINER functions, grants, search_path, membership checks, atomic prekey claims, and Storage policies.
   - Do not claim migrations are applied to the live project.

6. **Build, tests, CI**
   - Inspect Gradle modules, product flavors, package/application ID, SDK versions, test dependencies, and workflow commands.
   - Inspect existing test coverage and CI results if present in repository artifacts or workflow files.
   - Do not report a build/test pass unless a corresponding run result is visible to you.

7. **Release boundary**
   - Identify Signal-owned service endpoints, registration, push, calling, WebRTC, and other inherited features that remain enabled or reachable.
   - Recommend a safe isolation strategy that does not break the working 6PIN path.

## Required output

Create a single review report at:

`docs/GROK_MILESTONE_2_REVIEW.md`

Use this structure:

- Executive verdict: COMPLETE / NOT COMPLETE
- Exact branch and commit reviewed
- Verified architecture and startup path
- Findings ranked CRITICAL / HIGH / MEDIUM / LOW
- For every finding: exact file path, line or symbol, impact, reproduction/verification method, and concrete fix
- Security review of libsignal/session/key lifecycle
- Security review of attachments and Supabase/RLS
- UI/product integration status
- Build/test/CI evidence (clearly distinguish PASS, FAIL, NOT RUN, and BLOCKED)
- Two-device test plan that a human can execute
- Prioritized implementation plan
- Explicit list of things you could not verify because you had repository-only access

## Rules

- Repository-only access means no external/live claims.
- Do not invent tests, logs, build results, device tests, or live Supabase state.
- Do not replace real libsignal with homemade cryptography.
- Do not weaken RLS, expose plaintext, upload private keys, or add secrets.
- Do not delete unrelated Signal code or perform a broad package rename as part of this review.
- Do not modify application source code during the review. Only add the review report.
- If the source contradicts an existing document, cite the source and explain the discrepancy.
- Be direct: a substantial implementation is not the same as verified end-to-end security.
