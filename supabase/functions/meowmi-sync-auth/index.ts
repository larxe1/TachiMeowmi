import { createClient } from "@supabase/supabase-js";

const CORS_HEADERS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, x-client-info, apikey, content-type",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
};

function jsonResponse(body: Record<string, unknown>, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      ...CORS_HEADERS,
      "Content-Type": "application/json",
      "Cache-Control": "no-store",
    },
  });
}

async function sha256Hex32(input: string): Promise<string> {
  const bytes = new TextEncoder().encode(input);
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  const arr = Array.from(new Uint8Array(digest));
  return arr.map((b) => b.toString(16).padStart(2, "0")).join("").slice(0, 32);
}

function isDuplicateUserError(message: string): boolean {
  const lower = message.toLowerCase();
  return lower.includes("already") || lower.includes("exists") || lower.includes("duplicate");
}

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") {
    return new Response("ok", { headers: CORS_HEADERS });
  }
  if (req.method !== "POST") {
    return jsonResponse({ ok: false, error: "Method not allowed" }, 405);
  }

  let googleAccessToken = "";
  try {
    const payload = await req.json();
    googleAccessToken = typeof payload?.googleAccessToken === "string"
      ? payload.googleAccessToken.trim()
      : "";
  } catch {
    return jsonResponse({ ok: false, error: "Invalid JSON body" }, 400);
  }

  if (!googleAccessToken || googleAccessToken.length < 20 || googleAccessToken.length > 4096) {
    return jsonResponse({ ok: false, error: "Missing or invalid googleAccessToken" }, 400);
  }

  let permissionId = "";
  try {
    const aboutResp = await fetch(
      "https://www.googleapis.com/drive/v3/about?fields=user(permissionId)",
      {
        method: "GET",
        headers: {
          Authorization: `Bearer ${googleAccessToken}`,
          Accept: "application/json",
        },
      },
    );
    if (!aboutResp.ok) {
      return jsonResponse({ ok: false, error: "Invalid Google Drive token" }, 401);
    }
    const aboutData = await aboutResp.json();
    permissionId = typeof aboutData?.user?.permissionId === "string"
      ? aboutData.user.permissionId.trim()
      : "";
  } catch {
    return jsonResponse({ ok: false, error: "Failed to verify Google Drive token" }, 502);
  }

  if (!permissionId) {
    return jsonResponse({ ok: false, error: "Google Drive permissionId unavailable" }, 401);
  }

  const supabaseUrl = Deno.env.get("SUPABASE_URL") ?? "";
  const serviceRoleKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY") ?? "";
  const anonKey = Deno.env.get("SUPABASE_ANON_KEY") ?? "";
  if (!supabaseUrl || !serviceRoleKey || !anonKey) {
    return jsonResponse({ ok: false, error: "Supabase environment not configured" }, 500);
  }

  const hash32 = await sha256Hex32(`tachimeowmi-drive:${permissionId}`);
  const email = `meowmi-${hash32}@sync.tachimeowmi.local`;

  const admin = createClient(supabaseUrl, serviceRoleKey, {
    auth: { autoRefreshToken: false, persistSession: false },
  });

  const { error: createError } = await admin.auth.admin.createUser({
    email,
    email_confirm: true,
    app_metadata: {
      provider: "tachimeowmi_drive",
      isolated: true,
    },
  });

  if (createError && !isDuplicateUserError(createError.message)) {
    return jsonResponse({ ok: false, error: "Could not initialize sync account" }, 500);
  }

  const { data: linkData, error: linkError } = await admin.auth.admin.generateLink({
    type: "magiclink",
    email,
  });

  const hashedToken = linkData?.properties?.hashed_token ?? "";
  if (linkError || !hashedToken) {
    return jsonResponse({ ok: false, error: "Could not issue sync session token" }, 500);
  }

  const anonClient = createClient(supabaseUrl, anonKey, {
    auth: { autoRefreshToken: false, persistSession: false },
  });

  const { data: verifyData, error: verifyError } = await anonClient.auth.verifyOtp({
    token_hash: hashedToken,
    type: "magiclink",
  });

  const session = verifyData?.session;
  if (verifyError || !session?.access_token || !session?.refresh_token || !session?.user?.id) {
    return jsonResponse({ ok: false, error: "Could not verify sync session" }, 500);
  }

  return jsonResponse({
    ok: true,
    access_token: session.access_token,
    refresh_token: session.refresh_token,
    expires_at: session.expires_at ?? Math.floor(Date.now() / 1000) + 3600,
    user_id: session.user.id,
  });
});
