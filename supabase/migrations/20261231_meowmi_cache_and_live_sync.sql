-- TachiMeowmi Case 3 (Shared Review-Score Cache) + Case 1 (Smart Hybrid Live Sync Pulses)
-- Prefixed with meowmi_ to stay completely isolated from Wallet and Audiobook tables.
-- Additive and idempotent.

CREATE TABLE IF NOT EXISTS public.meowmi_review_score_cache (
    title_key TEXT PRIMARY KEY CHECK (char_length(title_key) BETWEEN 1 AND 200),
    display_title TEXT NOT NULL CHECK (char_length(display_title) BETWEEN 1 AND 240),
    schema_version INTEGER NOT NULL DEFAULT 3 CHECK (schema_version >= 1 AND schema_version <= 100),
    average_score DOUBLE PRECISION CHECK (average_score IS NULL OR (average_score >= 0 AND average_score <= 10)),
    sites JSONB NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(sites) = 'object'),
    review JSONB,
    review_fetched BOOLEAN NOT NULL DEFAULT FALSE,
    partial BOOLEAN NOT NULL DEFAULT FALSE,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_meowmi_review_score_cache_updated_at
    ON public.meowmi_review_score_cache (updated_at DESC);

ALTER TABLE public.meowmi_review_score_cache ENABLE ROW LEVEL SECURITY;

GRANT SELECT ON public.meowmi_review_score_cache TO anon, authenticated;
REVOKE INSERT, UPDATE, DELETE ON public.meowmi_review_score_cache FROM anon, authenticated;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM pg_policies
        WHERE schemaname = 'public'
          AND tablename = 'meowmi_review_score_cache'
          AND policyname = 'meowmi_review_score_cache_select_public'
    ) THEN
        CREATE POLICY "meowmi_review_score_cache_select_public"
            ON public.meowmi_review_score_cache
            FOR SELECT
            TO anon, authenticated
            USING (true);
    END IF;
END $$;

CREATE TABLE IF NOT EXISTS public.meowmi_sync_pulses (
    user_id UUID NOT NULL REFERENCES auth.users(id) ON DELETE CASCADE,
    device_id TEXT NOT NULL CHECK (char_length(device_id) BETWEEN 1 AND 128),
    platform TEXT NOT NULL CHECK (platform IN ('android', 'windows', 'webui')),
    event_kind TEXT NOT NULL CHECK (event_kind IN ('reading_position', 'drive_synced')),
    manga_key TEXT CHECK (manga_key IS NULL OR char_length(manga_key) <= 300),
    manga_title TEXT CHECK (manga_title IS NULL OR char_length(manga_title) <= 240),
    chapter_number DOUBLE PRECISION,
    page_index INTEGER CHECK (page_index IS NULL OR page_index >= 0),
    page_count INTEGER CHECK (page_count IS NULL OR page_count >= 0),
    drive_synced_at BIGINT,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (user_id, device_id)
);

CREATE INDEX IF NOT EXISTS idx_meowmi_sync_pulses_user_updated
    ON public.meowmi_sync_pulses (user_id, updated_at DESC);

ALTER TABLE public.meowmi_sync_pulses ENABLE ROW LEVEL SECURITY;

REVOKE ALL ON public.meowmi_sync_pulses FROM anon;
GRANT SELECT, INSERT, UPDATE, DELETE ON public.meowmi_sync_pulses TO authenticated;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM pg_policies
        WHERE schemaname = 'public'
          AND tablename = 'meowmi_sync_pulses'
          AND policyname = 'meowmi_sync_pulses_select_own'
    ) THEN
        CREATE POLICY "meowmi_sync_pulses_select_own"
            ON public.meowmi_sync_pulses
            FOR SELECT
            TO authenticated
            USING ((select auth.uid()) = user_id);
    END IF;

    IF NOT EXISTS (
        SELECT 1
        FROM pg_policies
        WHERE schemaname = 'public'
          AND tablename = 'meowmi_sync_pulses'
          AND policyname = 'meowmi_sync_pulses_insert_own'
    ) THEN
        CREATE POLICY "meowmi_sync_pulses_insert_own"
            ON public.meowmi_sync_pulses
            FOR INSERT
            TO authenticated
            WITH CHECK ((select auth.uid()) = user_id);
    END IF;

    IF NOT EXISTS (
        SELECT 1
        FROM pg_policies
        WHERE schemaname = 'public'
          AND tablename = 'meowmi_sync_pulses'
          AND policyname = 'meowmi_sync_pulses_update_own'
    ) THEN
        CREATE POLICY "meowmi_sync_pulses_update_own"
            ON public.meowmi_sync_pulses
            FOR UPDATE
            TO authenticated
            USING ((select auth.uid()) = user_id)
            WITH CHECK ((select auth.uid()) = user_id);
    END IF;

    IF NOT EXISTS (
        SELECT 1
        FROM pg_policies
        WHERE schemaname = 'public'
          AND tablename = 'meowmi_sync_pulses'
          AND policyname = 'meowmi_sync_pulses_delete_own'
    ) THEN
        CREATE POLICY "meowmi_sync_pulses_delete_own"
            ON public.meowmi_sync_pulses
            FOR DELETE
            TO authenticated
            USING ((select auth.uid()) = user_id);
    END IF;
END $$;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_publication WHERE pubname = 'supabase_realtime')
       AND NOT EXISTS (
           SELECT 1
           FROM pg_publication_tables
           WHERE pubname = 'supabase_realtime'
             AND schemaname = 'public'
             AND tablename = 'meowmi_sync_pulses'
       ) THEN
        ALTER PUBLICATION supabase_realtime ADD TABLE public.meowmi_sync_pulses;
    END IF;
END $$;
