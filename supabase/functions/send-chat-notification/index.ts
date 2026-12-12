import "jsr:@supabase/functions-js/edge-runtime.d.ts";
import { createClient } from "npm:@supabase/supabase-js@2";

const cors = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers":
    "authorization, x-client-info, apikey, content-type",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
};
const json = (body: unknown, status = 200) =>
  new Response(JSON.stringify(body), {
    status,
    headers: { ...cors, "content-type": "application/json" },
  });
const enc = new TextEncoder();

function b64url(input: Uint8Array | string) {
  const bytes = typeof input === "string" ? enc.encode(input) : input;
  let binary = "";
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary).replace(/=/g, "").replace(/\+/g, "-").replace(/\//g, "_");
}

async function accessToken(serviceAccount: any) {
  const now = Math.floor(Date.now() / 1000);
  const header = b64url(JSON.stringify({ alg: "RS256", typ: "JWT" }));
  const claim = b64url(JSON.stringify({
    iss: serviceAccount.client_email,
    scope: "https://www.googleapis.com/auth/firebase.messaging",
    aud: serviceAccount.token_uri,
    iat: now,
    exp: now + 3600,
  }));
  const unsigned = `${header}.${claim}`;
  const pem = serviceAccount.private_key.replace(
    /-----BEGIN PRIVATE KEY-----|-----END PRIVATE KEY-----|\s/g,
    "",
  );
  const der = Uint8Array.from(atob(pem), (char) => char.charCodeAt(0));
  const key = await crypto.subtle.importKey(
    "pkcs8",
    der,
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
    false,
    ["sign"],
  );
  const signature = new Uint8Array(
    await crypto.subtle.sign(
      "RSASSA-PKCS1-v1_5",
      key,
      enc.encode(unsigned),
    ),
  );
  const assertion = `${unsigned}.${b64url(signature)}`;
  const response = await fetch(serviceAccount.token_uri, {
    method: "POST",
    headers: { "content-type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
      assertion,
    }),
  });
  if (!response.ok) throw new Error("Google token exchange failed");
  return (await response.json()).access_token as string;
}

Deno.serve(async (request: Request) => {
  if (request.method === "OPTIONS") {
    return new Response("ok", { headers: cors });
  }
  if (request.method !== "POST") {
    return json({ error: "Method not allowed" }, 405);
  }
  try {
    const url = Deno.env.get("SUPABASE_URL");
    const anon = Deno.env.get("SUPABASE_ANON_KEY");
    const service = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY");
    const serviceAccountJson = Deno.env.get("FCM_SERVICE_ACCOUNT_JSON");
    if (!url || !anon || !service || !serviceAccountJson) {
      return json({ error: "Push service is not configured" }, 503);
    }

    const authorization = request.headers.get("Authorization") ?? "";
    const userClient = createClient(url, anon, {
      global: { headers: { Authorization: authorization } },
    });
    const { data: { user }, error: authError } = await userClient.auth
      .getUser();
    if (authError || !user) return json({ error: "Unauthorized" }, 401);

    const body = await request.json();
    const conversationId = body?.conversation_id;
    const messageId = body?.message_id;
    if (typeof conversationId !== "string" || typeof messageId !== "string") {
      return json(
        { error: "conversation_id and message_id are required" },
        400,
      );
    }

    const admin = createClient(url, service, {
      auth: { persistSession: false },
    });
    const { data: callerMembership } = await admin
      .from("conversation_members")
      .select("user_id")
      .eq("conversation_id", conversationId)
      .eq("user_id", user.id)
      .maybeSingle();
    if (!callerMembership) return json({ error: "Forbidden" }, 403);

    const { data: message } = await admin
      .from("messages")
      .select("id,sender_id,conversation_id,message_type")
      .eq("id", messageId)
      .eq("conversation_id", conversationId)
      .maybeSingle();
    if (!message || message.sender_id !== user.id) {
      return json({ error: "Invalid message" }, 403);
    }

    const { data: sender } = await admin
      .from("profiles")
      .select("display_name")
      .eq("id", user.id)
      .maybeSingle();
    const senderName = sender?.display_name?.trim() || "6PIN user";

    const { data: memberships } = await admin
      .from("conversation_members")
      .select("user_id,muted_until")
      .eq("conversation_id", conversationId)
      .neq("user_id", user.id);
    const now = Date.now();
    const recipients = (memberships ?? []).filter((member: any) =>
      !member.muted_until || Date.parse(member.muted_until) <= now
    );
    const recipientIds = recipients.map((member: any) => member.user_id);
    if (!recipientIds.length) {
      return json({ sent: 0, reason: "no_unmuted_recipients" });
    }

    const { data: blocks } = await admin
      .from("user_blocks")
      .select("blocker_id,blocked_id")
      .in("blocker_id", [user.id, ...recipientIds])
      .in("blocked_id", [user.id, ...recipientIds]);
    const blocked = new Set(
      (blocks ?? []).flatMap((block: any) => [
        block.blocker_id === user.id ? block.blocked_id : null,
        block.blocked_id === user.id ? block.blocker_id : null,
      ]).filter(Boolean),
    );
    const allowedIds = recipientIds.filter((id: string) => !blocked.has(id));
    if (!allowedIds.length) {
      return json({ sent: 0, reason: "no_allowed_recipients" });
    }

    const { data: devices } = await admin
      .from("push_devices")
      .select("user_id,fcm_token")
      .in("user_id", allowedIds);
    const devicesWithRecipient = (devices ?? []).filter((device: any) =>
      typeof device.user_id === "string" &&
      typeof device.fcm_token === "string" &&
      device.fcm_token.length > 0
    );
    if (!devicesWithRecipient.length) {
      return json({ sent: 0, reason: "no_registered_devices" });
    }

    // Claim one delivery per message and recipient. The unique key makes
    // repeated or concurrent invocations idempotent and blocks push replay.
    const candidateRecipientIds = [
      ...new Set(devicesWithRecipient.map((device: any) => device.user_id)),
    ];
    const { data: claimed, error: claimError } = await admin.rpc(
      "claim_notification_deliveries",
      {
        p_message_id: messageId,
        p_recipient_ids: candidateRecipientIds,
      },
    );
    if (claimError) {
      console.error("Notification claim failed", claimError.message);
      return json({ error: "Could not safely claim notification delivery" }, 500);
    }
    const claimedIds = new Set(
      (claimed ?? []).map((row: any) => row.recipient_id as string),
    );
    if (!claimedIds.size) {
      return json({ sent: 0, reason: "already_dispatched" });
    }
    const claimedDevices = devicesWithRecipient.filter((device: any) =>
      claimedIds.has(device.user_id)
    );

    // The database has no per-user notification-preview preference yet. Keep
    // message text out of push payloads for every account to avoid leaks.
    const serviceAccount = JSON.parse(serviceAccountJson);
    const bearer = await accessToken(serviceAccount);
    const deliveredRecipients = new Set<string>();
    await Promise.all(claimedDevices.map(async (device: any) => {
      const response = await fetch(
        `https://fcm.googleapis.com/v1/projects/${serviceAccount.project_id}/messages:send`,
        {
          method: "POST",
          headers: {
            Authorization: `Bearer ${bearer}`,
            "content-type": "application/json",
          },
          body: JSON.stringify({
            message: {
              token: device.fcm_token,
              notification: { title: senderName, body: "New message" },
              data: {
                conversation_id: conversationId,
                message_id: messageId,
                type: "chat_message",
              },
              android: { priority: "high" },
            },
          }),
        },
      );
      if (response.ok) {
        deliveredRecipients.add(device.user_id);
        return;
      }
      const result = await response.json().catch(() => null);
      if (result?.error?.status === "UNREGISTERED") {
        await admin.from("push_devices").delete()
          .eq("user_id", device.user_id)
          .eq("fcm_token", device.fcm_token);
      } else {
        console.error(
          "FCM delivery failed",
          response.status,
          result?.error?.status ?? "unknown",
        );
      }
    }));
    const successfulIds = [...deliveredRecipients];
    if (successfulIds.length) {
      const { error: markError } = await admin
        .from("notification_deliveries")
        .update({ sent_at: new Date().toISOString() })
        .eq("message_id", messageId)
        .in("recipient_id", successfulIds);
      if (markError) console.error("Could not mark notification delivery", markError.message);
    }
    return json({ sent: successfulIds.length, attempted: claimedIds.size });
  } catch (error) {
    console.error("push dispatch failed", error);
    return json({ error: "Notification dispatch failed" }, 500);
  }
});
