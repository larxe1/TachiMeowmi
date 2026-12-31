import { createClient } from "@supabase/supabase-js";

const CORS_HEADERS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, x-client-info, apikey, content-type",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
};

const ALLOWED_SITE_KEYS = new Set(["anilist", "mal", "mangaupdates", "mangadex"]);
const MAX_ITEMS = 50;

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

function normalizeTitleKey(raw: unknown): string {
  if (typeof raw !== "string") return "";
  return raw
    .normalize("NFKC")
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, " ")
    .trim()
    .slice(0, 160);
}

function isValidScore(val: unknown): val is number {
  return typeof val === "number" && Number.isFinite(val) && val >= 0 && val <= 10;
}

function sanitizeSites(raw: unknown): Record<string, Record<string, unknown>> {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return {};
  const result: Record<string, Record<string, unknown>> = {};
  for (const [key, value] of Object.entries(raw as Record<string, unknown>)) {
    const k = key.toLowerCase();
    if (!ALLOWED_SITE_KEYS.has(k)) continue;
    if (!value || typeof value !== "object" || Array.isArray(value)) continue;
    const obj = value as Record<string, unknown>;
    if (!isValidScore(obj.score)) continue;
    const clean: Record<string, unknown> = {
      score: Math.round(obj.score * 100) / 100,
    };
    if (typeof obj.rawScore === "number" && Number.isFinite(obj.rawScore) && obj.rawScore >= 0 && obj.rawScore <= 100) {
      clean.rawScore = Math.round(obj.rawScore * 100) / 100;
    }
    if (typeof obj.scale === "number" && Number.isInteger(obj.scale) && obj.scale >= 1 && obj.scale <= 100) {
      clean.scale = obj.scale;
    }
    if (typeof obj.votes === "number" && Number.isInteger(obj.votes) && obj.votes >= 0 && obj.votes <= 100000000) {
      clean.votes = obj.votes;
    }
    if (typeof obj.remoteId === "number" && Number.isInteger(obj.remoteId) && obj.remoteId > 0) {
      clean.remoteId = obj.remoteId;
    }
    if (typeof obj.remoteKey === "string" && obj.remoteKey.trim().length > 0 && obj.remoteKey.length <= 128) {
      clean.remoteKey = obj.remoteKey.trim();
    }
    if (typeof obj.url === "string" && obj.url.startsWith("https://") && obj.url.length <= 300) {
      clean.url = obj.url.trim();
    }
    result[k] = clean;
  }
  return result;
}

function sanitizeReview(raw: unknown): Record<string, unknown> | null {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return null;
  const obj = raw as Record<string, unknown>;
  const summary = typeof obj.summary === "string" ? obj.summary.trim().slice(0, 1200) : "";
  if (!summary) return null;
  const source = typeof obj.source === "string" && obj.source.trim()
    ? obj.source.trim().slice(0, 60)
    : "AniList";
  const clean: Record<string, unknown> = { source, summary };
  if (typeof obj.rating === "number" && Number.isFinite(obj.rating) && obj.rating >= 0 && obj.rating <= 100) {
    clean.rating = Math.round(obj.rating);
  }
  if (typeof obj.author === "string" && obj.author.trim()) {
    clean.author = obj.author.trim().slice(0, 120);
  }
  if (typeof obj.url === "string" && obj.url.startsWith("https://") && obj.url.length <= 300) {
    clean.url = obj.url.trim();
  }
  return clean;
}

function computeAverage(sites: Record<string, Record<string, unknown>>): number | null {
  const scores: number[] = [];
  for (const site of Object.values(sites)) {
    if (typeof site.score === "number" && Number.isFinite(site.score) && site.score > 0 && site.score <= 10) {
      scores.push(site.score);
    }
  }
  if (scores.length === 0) return null;
  const avg = scores.reduce((a, b) => a + b, 0) / scores.length;
  return Math.round(avg * 100) / 100;
}

interface ScoreRow {
  title_key: string;
  display_title: string;
  schema_version: number;
  average_score: number | null;
  sites: Record<string, Record<string, unknown>>;
  review: Record<string, unknown> | null;
  review_fetched: boolean;
  partial: boolean;
  updated_at: string;
}

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") {
    return new Response("ok", { headers: CORS_HEADERS });
  }
  if (req.method !== "POST") {
    return jsonResponse({ ok: false, error: "Method not allowed" }, 405);
  }

  const authHeader = req.headers.get("Authorization") ?? "";
  const jwt = authHeader.toLowerCase().startsWith("bearer ")
    ? authHeader.slice(7).trim()
    : "";
  if (!jwt) {
    return jsonResponse({ ok: false, error: "Missing bearer token" }, 401);
  }

  const supabaseUrl = Deno.env.get("SUPABASE_URL") ?? "";
  const serviceRoleKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY") ?? "";
  const anonKey = Deno.env.get("SUPABASE_ANON_KEY") ?? "";
  if (!supabaseUrl || !serviceRoleKey || !anonKey) {
    return jsonResponse({ ok: false, error: "Supabase environment not configured" }, 500);
  }

  const anonClient = createClient(supabaseUrl, anonKey, {
    auth: { autoRefreshToken: false, persistSession: false },
  });
  const { data: userData, error: userError } = await anonClient.auth.getUser(jwt);
  if (userError || !userData?.user?.id) {
    return jsonResponse({ ok: false, error: "Unauthorized" }, 401);
  }

  let body: { items?: unknown };
  try {
    body = await req.json();
  } catch {
    return jsonResponse({ ok: false, error: "Invalid JSON body" }, 400);
  }

  if (!Array.isArray(body?.items) || body.items.length === 0) {
    return jsonResponse({ ok: true, upserted: 0 });
  }

  const nowIso = new Date().toISOString();
  const deduped = new Map<string, ScoreRow>();

  for (const rawItem of body.items.slice(0, MAX_ITEMS)) {
    if (!rawItem || typeof rawItem !== "object" || Array.isArray(rawItem)) continue;
    const item = rawItem as Record<string, unknown>;
    const titleKey = normalizeTitleKey(item.title_key ?? item.display_title);
    if (!titleKey || titleKey.length > 200) continue;
    const displayTitleRaw = typeof item.display_title === "string" ? item.display_title.trim() : titleKey;
    const displayTitle = (displayTitleRaw || titleKey).slice(0, 240);
    const schemaVersion = typeof item.schema_version === "number" &&
        Number.isInteger(item.schema_version) &&
        item.schema_version >= 1 &&
        item.schema_version <= 100
      ? item.schema_version
      : 3;
    const sites = sanitizeSites(item.sites);
    const avgFromPayload = isValidScore(item.average_score)
      ? Math.round(item.average_score * 100) / 100
      : null;
    const computedAvg = computeAverage(sites);
    const averageScore = computedAvg ?? avgFromPayload;
    const review = sanitizeReview(item.review);
    const reviewFetched = Boolean(item.review_fetched) || review !== null;
    const partial = Boolean(item.partial);

    deduped.set(titleKey, {
      title_key: titleKey,
      display_title: displayTitle,
      schema_version: schemaVersion,
      average_score: averageScore,
      sites,
      review,
      review_fetched: reviewFetched,
      partial,
      updated_at: nowIso,
    });
  }

  if (deduped.size === 0) {
    return jsonResponse({ ok: true, upserted: 0 });
  }

  const admin = createClient(supabaseUrl, serviceRoleKey, {
    auth: { autoRefreshToken: false, persistSession: false },
  });

  const keys = Array.from(deduped.keys());
  const { data: existingRows } = await admin
    .from("meowmi_review_score_cache")
    .select("title_key,display_title,schema_version,average_score,sites,review,review_fetched,partial")
    .in("title_key", keys);

  const existingByKey = new Map<string, Partial<ScoreRow>>();
  if (Array.isArray(existingRows)) {
    for (const row of existingRows) {
      if (row && typeof row.title_key === "string") {
        existingByKey.set(row.title_key, row as Partial<ScoreRow>);
      }
    }
  }

  const mergedRows: ScoreRow[] = [];
  for (const [key, incoming] of deduped.entries()) {
    const existing = existingByKey.get(key);
    if (!existing) {
      mergedRows.push(incoming);
      continue;
    }

    const existingSites = (existing.sites && typeof existing.sites === "object" && !Array.isArray(existing.sites))
      ? existing.sites as Record<string, Record<string, unknown>>
      : {};
    const mergedSites: Record<string, Record<string, unknown>> = { ...existingSites, ...incoming.sites };
    const mergedAvg = computeAverage(mergedSites) ?? incoming.average_score ?? existing.average_score ?? null;
    const mergedReview = incoming.review ?? existing.review ?? null;
    const mergedReviewFetched = Boolean(incoming.review_fetched || existing.review_fetched || mergedReview);
    const mergedPartial = incoming.partial && Object.keys(mergedSites).length < 2;

    mergedRows.push({
      title_key: key,
      display_title: incoming.display_title || existing.display_title || key,
      schema_version: Math.max(incoming.schema_version, existing.schema_version ?? 1),
      average_score: mergedAvg,
      sites: mergedSites,
      review: mergedReview,
      review_fetched: mergedReviewFetched,
      partial: mergedPartial,
      updated_at: nowIso,
    });
  }

  const { error: upsertError } = await admin
    .from("meowmi_review_score_cache")
    .upsert(mergedRows, { onConflict: "title_key" });

  if (upsertError) {
    return jsonResponse({ ok: false, error: "Could not persist review scores" }, 500);
  }

  return jsonResponse({ ok: true, upserted: mergedRows.length });
});
