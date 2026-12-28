import { createClient } from "npm:@supabase/supabase-js@2.49.4";

const env = (k: string) => Deno.env.get(k) ?? "";
const sbKey = env("SUPABASE_SERVICE_ROLE_KEY") || (() => {
  try { return JSON.parse(env("SUPABASE_SECRET_KEYS"))["default"] ?? ""; } catch { return ""; }
})();
const sb = createClient(env("SUPABASE_URL"), sbKey);
const CORS_HEADERS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, x-client-info, apikey, content-type, x-token, x-mi-token",
  "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
};
const json = (o: unknown, s = 200) => new Response(JSON.stringify(o), { status: s, headers: { ...CORS_HEADERS, "Content-Type": "application/json" } });
const cut = (s: unknown, n = 100) => String(s ?? "").slice(0, n);

function safeEq(a: string, b: string): boolean {
  if (!a || !b || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

const U = {
  groq: "https://api.groq.com/openai/v1/chat/completions",
  gemini: "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions",
  openrouter: "https://openrouter.ai/api/v1/chat/completions",
  nvidia: "https://integrate.api.nvidia.com/v1/chat/completions",
};

const intentos = () => {
  const k = {
    groq: env("GROQ_API_KEY"),
    gemini: env("GEMINI_API_KEY") || env("GOOGLE_API_KEY"),
    openrouter: env("OPENROUTER_API_KEY"),
    nvidia: env("NVIDIA_API_KEY") || env("NVIDIA_NIM_API_KEY"),
  };
  const e = (n: keyof typeof U, model: string) => ({ n, url: U[n], key: k[n], model });
  return [
    e("gemini", "gemini-3.5-flash-lite"),
    e("nvidia", "nvidia/nemotron-3-ultra-550b-a55b"),
    e("groq", "openai/gpt-oss-20b"),
    e("nvidia", "qwen/qwen4-35b-a3b"),
    e("openrouter", "openrouter/free"),
    e("groq", "openai/gpt-oss-120b"),
  ].filter((p) => p.key);
};

async function estaBloqueado(modelo: string): Promise<boolean> {
  const { data } = await sb.from("cuota_modelos").select("bloqueado_hasta").eq("modelo", modelo).maybeSingle();
  return Boolean(data?.bloqueado_hasta && Date.parse(data.bloqueado_hasta) > Date.now());
}

async function registrarCuota(modelo: string, ok: boolean, status = 0, retryAfterMs = 0, err = "") {
  try {
    await sb.rpc("registrar_cuota_modelo", {
      p_modelo: modelo,
      p_ok: ok,
      p_status: status,
      p_retry_after_ms: Math.round(retryAfterMs || 0),
      p_error: ok ? null : cut(err, 1200),
      p_cooldown_min_ms: 5 * 60_000,
    });
  } catch { /* no bloquear etiquetado */ }
}

function parseRetryAfter(r: Response): number {
  const ra = r.headers.get("retry-after");
  if (!ra) return 0;
  const secs = Number(ra);
  if (Number.isFinite(secs) && secs > 0) return Math.min(secs * 1000, 6 * 3600_000);
  const dt = Date.parse(ra);
  return Number.isFinite(dt) ? Math.max(0, Math.min(dt - Date.now(), 6 * 3600_000)) : 0;
}

const SISTEMA = `Eres un analista de conversaciones. Recibes transcripciones automáticas (con errores) de voz captada por un micrófono durante el día, en orden cronológico, de uno o varios hablantes. Para CADA línea devuelve un objeto JSON. Responde SOLO con un arreglo JSON, sin texto extra ni markdown. Campos: n (número de la línea), calidad ("clara" si tiene sentido, "dudosa" si parece mal transcrita pero rescatable, "ruido" si es basura, muletilla o no significa nada), emocion (una de: neutral, alegria, entusiasmo, sorpresa, tristeza, enojo, frustracion, miedo, estres, cansancio, burla), intensidad (1 baja, 2 media, 3 alta), tema (2 a 4 palabras en español), intencion (una de: informar, preguntar, ordenar, pedir, quejarse, planear, bromear, opinar, saludar, otra), importante (true si hay una decisión, tarea, cita, dato personal relevante, problema o algo que convenga recordar), tarea (texto corto de la tarea o compromiso, o null), entidades (lista de personas, apps, lugares o marcas mencionadas; puede ser vacía). Usa el contexto de las líneas vecinas. No inventes: si la calidad es "ruido", pon emocion "neutral", tema "" e importante false. La emoción se infiere solo del texto; si no hay indicios, neutral.`;

const EMOCIONES = ["neutral", "alegria", "entusiasmo", "sorpresa", "tristeza", "enojo", "frustracion", "miedo", "estres", "cansancio", "burla"];
const INTENCIONES = ["informar", "preguntar", "ordenar", "pedir", "quejarse", "planear", "bromear", "opinar", "saludar", "otra"];
const CALIDADES = ["clara", "dudosa", "ruido"];

const limpia = (o: any, modelo: string) => ({
  calidad: CALIDADES.includes(o?.calidad) ? o.calidad : "dudosa",
  emocion: EMOCIONES.includes(o?.emocion) ? o.emocion : "neutral",
  intensidad: [1, 2, 3].includes(Number(o?.intensidad)) ? Number(o.intensidad) : 1,
  tema: cut(o?.tema, 60),
  intencion: INTENCIONES.includes(o?.intencion) ? o.intencion : "otra",
  importante: o?.importante === true,
  tarea: o?.tarea ? cut(o.tarea, 160) : null,
  entidades: Array.isArray(o?.entidades) ? o.entidades.slice(0, 8).map((x: unknown) => cut(x, 40)) : [],
  modelo,
});

const parse = (t: string) => {
  const a = t.indexOf("["), b = t.lastIndexOf("]");
  if (a < 0 || b <= a) throw new Error("sin JSON");
  return JSON.parse(t.slice(a, b + 1));
};

async function etiquetarLote(filas: any[]) {
  const hora = (ts: string) => new Date(new Date(ts).getTime() - 4 * 3600e3).toISOString().slice(11, 16);
  const lineas = filas.map((r, i) => `${i + 1}. [${hora(r.creado_en)} ${r.hablante}] ${cut(r.texto, 220)}`).join("\n");
  const fallos: string[] = [];
  for (const p of intentos()) {
    const id = `${p.n}/${p.model}`;
    if (await estaBloqueado(id)) { fallos.push(`${id} en espera`); continue; }
    try {
      const r = await fetch(p.url, {
        method: "POST",
        headers: { "Content-Type": "application/json", Authorization: `Bearer ${p.key}` },
        body: JSON.stringify({ model: p.model, temperature: 0.1, max_tokens: 3500, messages: [{ role: "system", content: SISTEMA }, { role: "user", content: lineas }] }),
        signal: AbortSignal.timeout(25000),
      });
      if (!r.ok) {
        const body = await r.text();
        await registrarCuota(id, false, r.status, parseRetryAfter(r), body);
        fallos.push(`${id} ${r.status}`);
        continue;
      }
      const msg = (await r.json()).choices[0].message;
      await registrarCuota(id, true);
      return { arr: parse(String(msg.content ?? "")), modelo: id };
    } catch (e) {
      await registrarCuota(id, false, 0, 0, (e as Error).message);
      fallos.push(`${id}: ${cut((e as Error).message, 60)}`);
    }
  }
  throw new Error(fallos.join(" | ") || "no hay proveedores");
}

async function autorizarDual(req: Request, sbClient: any, legacyHeader: string, legacySecret: string): Promise<{ ok: boolean; via?: string; status?: number; msg?: string }> {
  const auth = req.headers.get("authorization") ?? "";
  if (auth.toLowerCase().startsWith("bearer ")) {
    const jwt = auth.slice(7).trim();
    if (jwt) {
      try {
        const { data: uData, error: uErr } = await sbClient.auth.getUser(jwt);
        if (!uErr && uData?.user?.id) {
          const { data: owner } = await sbClient.from("app_owners").select("user_id").eq("user_id", uData.user.id).maybeSingle();
          if (owner?.user_id) return { ok: true, via: "supabase_auth" };
          return { ok: false, status: 403, msg: "Usuario autenticado pero no autorizado en app_owners" };
        }
      } catch { /* fallback a legacy si falla */ }
    }
  }
  const recibido = req.headers.get(legacyHeader) ?? "";
  if (legacySecret && recibido && safeEq(recibido, legacySecret)) {
    return { ok: true, via: "legacy_token" };
  }
  return { ok: false, status: 401, msg: "No autorizado" };
}

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: CORS_HEADERS });
  const authRes = await autorizarDual(req, sb, "x-token", env("LEARNYOU_TOKEN"));
  if (!authRes.ok) return json({ error: authRes.msg ?? "no autorizado" }, authRes.status ?? 401);

  const t0 = Date.now();
  let procesados = 0, modelo = "";
  const ahora = () => new Date().toISOString();
  for (let i = 0; i < 2 && Date.now() - t0 < 40000; i++) {
    const { data: filas, error } = await sb.from("memoria_eventos").select("id,creado_en,hablante,texto")
      .eq("tipo", "voz").is("etiquetas", null).order("creado_en", { ascending: false }).limit(25);
    if (error) return json({ error: error.message }, 500);
    if (!filas?.length) break;
    filas.reverse();
    const cortas = filas.filter((r) => (r.texto ?? "").trim().length < 8);
    const largas = filas.filter((r) => (r.texto ?? "").trim().length >= 8);
    if (cortas.length) {
      await sb.from("memoria_eventos").update({ etiquetas: { calidad: "ruido", auto: true }, etiquetado_en: ahora() }).in("id", cortas.map((r) => r.id));
      procesados += cortas.length;
    }
    if (!largas.length) continue;
    try {
      const { arr, modelo: m } = await etiquetarLote(largas);
      modelo = m;
      const porN = new Map<number, any>(arr.map((o: any) => [Number(o?.n), o]));
      await Promise.all(largas.map((r, idx) => {
        const o = porN.get(idx + 1);
        const etiquetas = o ? limpia(o, m) : { calidad: "dudosa", auto: true, sin_respuesta: true };
        return sb.from("memoria_eventos").update({ etiquetas, etiquetado_en: ahora() }).eq("id", r.id);
      }));
      procesados += largas.length;
    } catch (e) {
      return json({ procesados, error: (e as Error).message }, 502);
    }
  }
  const { count } = await sb.from("memoria_eventos").select("*", { count: "exact", head: true }).eq("tipo", "voz").is("etiquetas", null);
  return json({ procesados, pendientes: count, modelo });
});