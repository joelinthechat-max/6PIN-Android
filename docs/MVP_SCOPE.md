# 6PIN MVP 1.0 — Scope

## Goal
Deliver a usable Android one-to-one messaging MVP. No post-MVP version roadmap is part of this milestone.

## Required for MVP
- Email/password registration and login
- Email verification and password reset
- Basic user profiles
- Find users and start one-to-one conversations
- Reliable text message send/receive
- Realtime message updates
- Authenticated database access and correctly enforced Supabase RLS
- Real libsignal end-to-end encryption and secure key/session handling; do not claim E2EE until independently verified
- Basic sent/delivered/read receipt behavior, as supported by the implementation
- Push notifications
- Android build, installation, and launch verification
- Two-device end-to-end functional test

## Explicitly out of MVP scope
- Encrypted file attachments
- Voice/video calling
- Group chats and group encryption
- Multiple linked devices beyond the minimum device setup required for a one-to-one E2EE session
- Advanced chat customization and advanced Signal feature parity
- iOS application

These are deferred without assigning future version numbers. Do not spend MVP effort implementing them unless required to fix a dependency or security issue.

## Acceptance criteria
1. CI build and relevant automated tests pass on the current branch.
2. Two separate Android accounts can register/sign in and find each other.
3. They can exchange text messages in both directions with realtime updates.
4. E2EE uses the actual libsignal implementation and is verified on two devices; no mock or homemade cryptography.
5. Supabase authorization and RLS prevent users from accessing other users' private data.
6. Push notifications are configured and verified for a new message when the recipient is not actively viewing the conversation.
7. Delivery/read receipt states are verified to the extent included in the MVP.
8. Any feature not meeting these criteria is explicitly marked incomplete; do not represent it as complete.

## Reporting rules
Distinguish source-code presence from verified behavior. Record exact commit SHA, CI run links, test results, and any external configuration or two-device testing that remains blocked. Do not commit credentials or weaken security to make tests pass.
