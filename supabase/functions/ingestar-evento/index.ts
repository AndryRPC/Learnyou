import { createClient } from "npm:@supabase/supabase-js@2.49.4";

const cors = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, x-client-info, apikey, content-type, x-mi-token",
};

const json = (cuerpo: unknown, status = 200) =>
  new Response(JSON.stringify(cuerpo), {
    status,
    headers: { ...cors, "Content-Type": "application/json" },
  });

function safeEq(a: string, b: string): boolean {
  if (!a || !b || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

const HABLANTES = new Set(["yo", "otro", "sin_huella", "entorno"]);
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const MAX_EVENTOS = 50;

type Fila = Record<string, unknown>;
type Rechazo = { id: string; error: string };

function validar(e: any): { id: string; fila?: Fila; error?: string } {
  const id = typeof e?.id === "string" && UUID_RE.test(e.id) ? e.id.toLowerCase() : crypto.randomUUID();
  if (!e || typeof e !== "object" || Array.isArray(e)) return { id, error: "evento invalido" };
  if (e.tipo !== "voz" && e.tipo !== "sonido") {
    return { id, error: "El campo 'tipo' debe ser 'voz' o 'sonido'" };
  }
  const tipo: string = e.tipo;

  let hablante = typeof e.hablante === "string" ? e.hablante : "";
  if (!HABLANTES.has(hablante)) hablante = tipo === "sonido" ? "entorno" : "sin_huella";

  let texto: string | null = null;
  if (typeof e.texto === "string") {
    const limpio = e.texto.replace(/\u0000/g, "").trim();
    texto = limpio.length > 0 ? limpio.slice(0, 4000) : null;
  }
  if (tipo === "voz" && texto === null) return { id, error: "texto vacio en evento de voz" };

  const sonidos = Array.isArray(e.sonidos)
    ? e.sonidos.filter((s: unknown) => typeof s === "string").map((s: string) => s.slice(0, 80)).slice(0, 10)
    : [];

  let confianza: number | null = null;
  if (typeof e.confianza_hablante === "number" && Number.isFinite(e.confianza_hablante)) {
    confianza = Math.max(-1, Math.min(1, e.confianza_hablante));
  }

  let metricas: Record<string, unknown> = {};
  if (e.metricas && typeof e.metricas === "object" && !Array.isArray(e.metricas)) {
    if (JSON.stringify(e.metricas).length <= 4000) metricas = e.metricas;
  }

  let creado = new Date().toISOString();
  if (typeof e.creado_en === "string") {
    const t = Date.parse(e.creado_en);
    if (Number.isFinite(t)) creado = new Date(t).toISOString();
  }

  return {
    id,
    fila: {
      id,
      tipo,
      hablante,
      confianza_hablante: confianza,
      texto,
      sonidos,
      entorno: typeof e.entorno === "string" && e.entorno.length > 0 ? e.entorno.slice(0, 120) : null,
      metricas,
      creado_en: creado,
    },
  };
}

async function insertar(supabase: any, filas: Fila[]) {
  return await supabase.from("memoria_eventos").upsert(filas, { onConflict: "id", ignoreDuplicates: true });
}

function esErrorDeDatos(code: unknown): boolean {
  return typeof code === "string" && (code.startsWith("22") || code.startsWith("23"));
}

async function guardar(
  supabase: any,
  filas: Fila[],
): Promise<{ aceptados: string[]; rechazados: Rechazo[]; reintentable?: string }> {
  const { error } = await insertar(supabase, filas);
  if (!error) return { aceptados: filas.map((f) => f.id as string), rechazados: [] };

  const aceptados: string[] = [];
  const rechazados: Rechazo[] = [];
  for (const fila of filas) {
    const r = await insertar(supabase, [fila]);
    if (!r.error) {
      aceptados.push(fila.id as string);
    } else if (esErrorDeDatos(r.error.code)) {
      rechazados.push({ id: fila.id as string, error: `${r.error.code}: ${r.error.message}`.slice(0, 200) });
    } else {
      return { aceptados, rechazados, reintentable: String(r.error.message ?? "error de base de datos") };
    }
  }
  return { aceptados, rechazados };
}

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: cors });
  if (req.method !== "POST") return json({ error: "Metodo no permitido" }, 405);

  const esperado = Deno.env.get("Clave") ?? Deno.env.get("CLAVE") ?? "";
  const recibido = req.headers.get("x-mi-token") ?? "";
  if (!esperado || !safeEq(recibido, esperado)) return json({ error: "No autorizado" }, 401);

  let cuerpo: any;
  try {
    cuerpo = await req.json();
  } catch {
    return json({ error: "JSON invalido" }, 400);
  }

  const lista: unknown[] = Array.isArray(cuerpo?.eventos) ? cuerpo.eventos : [cuerpo];
  if (lista.length === 0 || lista.length > MAX_EVENTOS) {
    return json({ error: `Se esperan entre 1 y ${MAX_EVENTOS} eventos` }, 400);
  }

  const filas: Fila[] = [];
  const rechazados: Rechazo[] = [];
  for (const e of lista) {
    const r = validar(e);
    if (r.fila) filas.push(r.fila);
    else rechazados.push({ id: r.id, error: r.error ?? "evento invalido" });
  }

  if (filas.length === 0) return json({ ok: false, aceptados: [], rechazados }, 400);

  const serviceKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY") || (() => {
    try { return JSON.parse(Deno.env.get("SUPABASE_SECRET_KEYS") ?? "{}")["default"] ?? ""; } catch { return ""; }
  })();
  const supabase = createClient(Deno.env.get("SUPABASE_URL")!, serviceKey);

  try {
    const r = await guardar(supabase, filas);
    if (r.reintentable) return json({ ok: false, error: r.reintentable }, 503);
    const todosRechazados = [...rechazados, ...r.rechazados];
    if (r.aceptados.length === 0 && todosRechazados.length > 0) {
      return json({ ok: false, aceptados: [], rechazados: todosRechazados }, 400);
    }
    return json({ ok: true, aceptados: r.aceptados, rechazados: todosRechazados }, 200);
  } catch (err) {
    return json({ ok: false, error: String(err) }, 500);
  }
});
