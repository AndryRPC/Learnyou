-- Learnyou audit improvements (2026-12-23)
-- Safe, idempotent migration: preserves all existing user data.

-- 1. Link lab samples directly to memoria_eventos.id for exact correction
ALTER TABLE public.lab_muestras
  ADD COLUMN IF NOT EXISTS evento_uuid uuid;

CREATE INDEX IF NOT EXISTS lab_muestras_evento_uuid_idx
  ON public.lab_muestras (evento_uuid)
  WHERE evento_uuid IS NOT NULL;

-- 2. Atomic model quota tracking RPC (avoids JS SELECT+UPSERT races)
CREATE OR REPLACE FUNCTION public.registrar_cuota_modelo(
  p_modelo text,
  p_ok boolean,
  p_status integer DEFAULT 0,
  p_retry_after_ms integer DEFAULT 0,
  p_error text DEFAULT NULL,
  p_cooldown_min_ms integer DEFAULT 300000
)
RETURNS void
LANGUAGE plpgsql
SECURITY INVOKER
SET search_path = public, pg_temp
AS $$
DECLARE
  v_hoy date := (now() AT TIME ZONE 'UTC')::date;
  v_bloqueado timestamptz;
BEGIN
  IF p_ok THEN
    v_bloqueado := NULL;
  ELSIF p_status = 429 THEN
    v_bloqueado := now() + make_interval(secs => GREATEST(COALESCE(p_retry_after_ms, 0), COALESCE(p_cooldown_min_ms, 300000)) / 1000.0);
  END IF;

  INSERT INTO public.cuota_modelos (
    modelo, llamadas_hoy, dia, bloqueado_hasta, ultimo_429_en, ultimo_error, actualizado_en
  )
  VALUES (
    p_modelo,
    1,
    v_hoy,
    v_bloqueado,
    CASE WHEN NOT p_ok AND p_status = 429 THEN now() ELSE NULL END,
    CASE WHEN p_ok THEN NULL ELSE left(COALESCE(p_error, ''), 1200) END,
    now()
  )
  ON CONFLICT (modelo) DO UPDATE SET
    llamadas_hoy = CASE
      WHEN public.cuota_modelos.dia = v_hoy THEN public.cuota_modelos.llamadas_hoy + 1
      ELSE 1
    END,
    dia = v_hoy,
    bloqueado_hasta = CASE
      WHEN p_ok THEN NULL
      WHEN p_status = 429 THEN v_bloqueado
      ELSE public.cuota_modelos.bloqueado_hasta
    END,
    ultimo_429_en = CASE
      WHEN NOT p_ok AND p_status = 429 THEN now()
      ELSE public.cuota_modelos.ultimo_429_en
    END,
    ultimo_error = CASE
      WHEN p_ok THEN NULL
      WHEN p_error IS NOT NULL AND p_error <> '' THEN left(p_error, 1200)
      ELSE public.cuota_modelos.ultimo_error
    END,
    actualizado_en = now();
END;
$$;

REVOKE ALL ON FUNCTION public.registrar_cuota_modelo(text, boolean, integer, integer, text, integer) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.registrar_cuota_modelo(text, boolean, integer, integer, text, integer) TO service_role;

-- 3. SQL aggregation RPC for estadisticas_rango (removes 6,000-row truncation in Deno)
CREATE OR REPLACE FUNCTION public.estadisticas_rango_sql(
  p_desde timestamptz,
  p_hasta timestamptz
)
RETURNS jsonb
LANGUAGE sql
STABLE
SECURITY INVOKER
SET search_path = public, pg_temp
AS $$
WITH base AS (
  SELECT
    creado_en,
    tipo,
    hablante,
    texto,
    sonidos,
    etiquetas,
    to_char(creado_en AT TIME ZONE 'America/Santo_Domingo', 'HH24') || 'h' AS hora_local
  FROM public.memoria_eventos
  WHERE creado_en >= p_desde AND creado_en <= p_hasta
),
totales AS (
  SELECT
    count(*)::int AS total,
    count(*) FILTER (WHERE tipo = 'voz' AND etiquetas IS NOT NULL AND COALESCE(etiquetas->>'calidad', '') <> 'ruido')::int AS voz_util_etiquetada
  FROM base
),
por_tipo AS (
  SELECT COALESCE(jsonb_object_agg(tipo, cnt), '{}'::jsonb) AS j
  FROM (SELECT tipo, count(*)::int AS cnt FROM base GROUP BY tipo) t
),
por_hablante AS (
  SELECT COALESCE(jsonb_object_agg(hablante, cnt), '{}'::jsonb) AS j
  FROM (SELECT hablante, count(*)::int AS cnt FROM base WHERE tipo = 'voz' GROUP BY hablante) t
),
por_hora AS (
  SELECT COALESCE(jsonb_object_agg(hora_local, cnt), '{}'::jsonb) AS j
  FROM (SELECT hora_local, count(*)::int AS cnt FROM base GROUP BY hora_local ORDER BY hora_local) t
),
emociones AS (
  SELECT COALESCE(jsonb_object_agg(emocion, cnt), '{}'::jsonb) AS j
  FROM (
    SELECT etiquetas->>'emocion' AS emocion, count(*)::int AS cnt
    FROM base
    WHERE etiquetas IS NOT NULL AND COALESCE(etiquetas->>'calidad', '') <> 'ruido' AND COALESCE(etiquetas->>'emocion', '') <> ''
    GROUP BY 1
  ) t
),
temas AS (
  SELECT COALESCE(jsonb_agg(lbl), '[]'::jsonb) AS j
  FROM (
    SELECT lower(etiquetas->>'tema') || ' (' || count(*) || ')' AS lbl
    FROM base
    WHERE etiquetas IS NOT NULL AND COALESCE(etiquetas->>'calidad', '') <> 'ruido' AND COALESCE(etiquetas->>'tema', '') <> ''
    GROUP BY lower(etiquetas->>'tema')
    ORDER BY count(*) DESC
    LIMIT 12
  ) t
),
entidades AS (
  SELECT COALESCE(jsonb_agg(lbl), '[]'::jsonb) AS j
  FROM (
    SELECT ent || ' (' || count(*) || ')' AS lbl
    FROM base, jsonb_array_elements_text(COALESCE(etiquetas->'entidades', '[]'::jsonb)) AS ent
    WHERE etiquetas IS NOT NULL AND COALESCE(etiquetas->>'calidad', '') <> 'ruido'
    GROUP BY ent
    ORDER BY count(*) DESC
    LIMIT 12
  ) t
),
sonidos_top AS (
  SELECT COALESCE(jsonb_agg(lbl), '[]'::jsonb) AS j
  FROM (
    SELECT s || ' (' || count(*) || ')' AS lbl
    FROM base, jsonb_array_elements_text(COALESCE(sonidos, '[]'::jsonb)) AS s
    WHERE tipo = 'sonido'
    GROUP BY s
    ORDER BY count(*) DESC
    LIMIT 10
  ) t
),
importantes AS (
  SELECT COALESCE(jsonb_agg(txt), '[]'::jsonb) AS j
  FROM (
    SELECT to_char(creado_en AT TIME ZONE 'America/Santo_Domingo', 'HH24:MI') || ' ' || left(COALESCE(texto, ''), 120) AS txt
    FROM base
    WHERE etiquetas->>'importante' = 'true' AND COALESCE(etiquetas->>'calidad', '') <> 'ruido'
    ORDER BY creado_en ASC
    LIMIT 15
  ) t
),
tareas AS (
  SELECT COALESCE(jsonb_agg(txt), '[]'::jsonb) AS j
  FROM (
    SELECT to_char(creado_en AT TIME ZONE 'America/Santo_Domingo', 'HH24:MI') || ' ' || (etiquetas->>'tarea') AS txt
    FROM base
    WHERE COALESCE(etiquetas->>'tarea', '') <> '' AND COALESCE(etiquetas->>'calidad', '') <> 'ruido'
    ORDER BY creado_en ASC
    LIMIT 15
  ) t
)
SELECT jsonb_build_object(
  'total', totales.total,
  'truncado', false,
  'voz_util_etiquetada', totales.voz_util_etiquetada,
  'por_tipo', por_tipo.j,
  'por_hablante', por_hablante.j,
  'actividad_por_hora_local', por_hora.j,
  'emociones_estimadas', emociones.j,
  'temas_top', temas.j,
  'entidades_top', entidades.j,
  'sonidos_top', sonidos_top.j,
  'importantes', importantes.j,
  'tareas', tareas.j
)
FROM totales, por_tipo, por_hablante, por_hora, emociones, temas, entidades, sonidos_top, importantes, tareas;
$$;

REVOKE ALL ON FUNCTION public.estadisticas_rango_sql(timestamptz, timestamptz) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.estadisticas_rango_sql(timestamptz, timestamptz) TO service_role;

-- 4. Deterministic nightly summary RPC (zero LLM quota cost)
CREATE OR REPLACE FUNCTION public.generar_resumen_diario(p_fecha date DEFAULT ((now() AT TIME ZONE 'America/Santo_Domingo')::date - 1))
RETURNS void
LANGUAGE plpgsql
SECURITY INVOKER
SET search_path = public, pg_temp
AS $$
DECLARE
  v_desde timestamptz := (p_fecha::timestamp AT TIME ZONE 'America/Santo_Domingo');
  v_hasta timestamptz := ((p_fecha + 1)::timestamp AT TIME ZONE 'America/Santo_Domingo') - interval '1 millisecond';
  v_stats jsonb;
  v_total int;
  v_resumen text;
BEGIN
  v_stats := public.estadisticas_rango_sql(v_desde, v_hasta);
  v_total := COALESCE((v_stats->>'total')::int, 0);
  IF v_total = 0 THEN
    RETURN;
  END IF;

  v_resumen := format(
    'Resumen automático %s (UTC-4): %s eventos totales (%s de voz, %s de sonido; %s turnos útiles etiquetados). Hablantes: %s. Emociones estimadas (solo texto): %s. Temas principales: %s. Sonidos principales: %s.',
    to_char(p_fecha, 'YYYY-MM-DD'),
    v_total,
    COALESCE(v_stats->'por_tipo'->>'voz', '0'),
    COALESCE(v_stats->'por_tipo'->>'sonido', '0'),
    COALESCE(v_stats->>'voz_util_etiquetada', '0'),
    COALESCE(v_stats->>'por_hablante', '{}'),
    COALESCE(v_stats->>'emociones_estimadas', '{}'),
    COALESCE((SELECT string_agg(x, ', ') FROM jsonb_array_elements_text(COALESCE(v_stats->'temas_top', '[]'::jsonb)) x), 'ninguno'),
    COALESCE((SELECT string_agg(x, ', ') FROM jsonb_array_elements_text(COALESCE(v_stats->'sonidos_top', '[]'::jsonb)) x), 'ninguno')
  );

  INSERT INTO public.resumenes_diarios (fecha, resumen, tareas, eventos_clave, actualizado_en)
  VALUES (
    p_fecha,
    v_resumen,
    COALESCE(v_stats->'tareas', '[]'::jsonb),
    COALESCE(v_stats->'importantes', '[]'::jsonb),
    now()
  )
  ON CONFLICT (fecha) DO UPDATE SET
    resumen = EXCLUDED.resumen,
    tareas = EXCLUDED.tareas,
    eventos_clave = EXCLUDED.eventos_clave,
    actualizado_en = now();
END;
$$;

REVOKE ALL ON FUNCTION public.generar_resumen_diario(date) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.generar_resumen_diario(date) TO service_role;

-- 5. Schedule nightly summary job (04:30 UTC = 00:30 UTC-4) idempotently
DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM cron.job WHERE jobname = 'resumen-diario') THEN
    PERFORM cron.unschedule('resumen-diario');
  END IF;
  PERFORM cron.schedule(
    'resumen-diario',
    '30 4 * * *',
    $cron$SELECT public.generar_resumen_diario((now() AT TIME ZONE 'America/Santo_Domingo')::date - 1);$cron$
  );
END;
$$;
