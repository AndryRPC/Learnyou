import { createClient } from "npm:@supabase/supabase-js@2.49.4";

const env = (k: string) => Deno.env.get(k) ?? "";
const sbKey = env("SUPABASE_SERVICE_ROLE_KEY") || (() => {
  try { return JSON.parse(env("SUPABASE_SECRET_KEYS"))["default"] ?? ""; } catch { return ""; }
})();
const sb = createClient(env("SUPABASE_URL"), sbKey);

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
    e("gemini", env("GEMINI_AGENT_MODEL") || "gemini-helium"),
    e("nvidia", env("NVIDIA_MODEL") || "nvidia/nemotron-3-ultra-550b-a55b"),
    e("groq", env("GROQ_MODEL") || "openai/gpt-oss-120b"),
    e("gemini", env("GEMINI_MODEL") || "gemini-3.5-flash-lite"),
    e("nvidia", "qwen/qwen4-35b-a3b"),
    e("openrouter", env("OPENROUTER_MODEL") || "openrouter/free"),
    e("groq", "openai/gpt-oss-20b"),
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
  } catch { /* no bloquear agente */ }
}

function parseRetryAfter(r: Response): number {
  const ra = r.headers.get("retry-after");
  if (!ra) return 0;
  const secs = Number(ra);
  if (Number.isFinite(secs) && secs > 0) return Math.min(secs * 1000, 6 * 3600_000);
  const dt = Date.parse(ra);
  return Number.isFinite(dt) ? Math.max(0, Math.min(dt - Date.now(), 6 * 3600_000)) : 0;
}

const CORS_HEADERS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, x-client-info, apikey, content-type, x-token, x-mi-token",
  "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
};
const json = (o: unknown, s = 200) => new Response(JSON.stringify(o), { status: s, headers: { ...CORS_HEADERS, "Content-Type": "application/json" } });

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
const cut = (s: unknown, n = 300) => String(s ?? "").slice(0, n);
const lim = (x: unknown, d = 20) => Math.min(Math.max(parseInt(String(x)) || d, 1), 40);
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const COLS = "creado_en,tipo,hablante,texto,sonidos,entorno,etiquetas";
const fila = (r: any) => ({
  cuando: r.creado_en, tipo: r.tipo, quien: r.hablante, texto: cut(r.texto),
  sonidos: r.sonidos ? cut(JSON.stringify(r.sonidos), 200) : undefined, entorno: r.entorno,
  etiq: r.etiquetas ? { emocion: r.etiquetas.emocion, intens: r.etiquetas.intensidad, tema: r.etiquetas.tema, calidad: r.etiquetas.calidad, importante: r.etiquetas.importante || undefined, tarea: r.etiquetas.tarea || undefined } : undefined,
});
const sinRuido = (rows: any[]) => rows.filter((r) => r.etiquetas?.calidad !== "ruido");

async function asegurarConv(id: unknown, primera: string): Promise<string> {
  if (typeof id === "string" && UUID.test(id)) {
    const { data } = await sb.from("conversaciones").select("id").eq("id", id).maybeSingle();
    if (data) return id;
  }
  const { data, error } = await sb.from("conversaciones").insert({ titulo: cut(primera.replace(/\s+/g, " "), 50) || "Nueva conversación" }).select("id").single();
  if (error) throw new Error("no pude crear la conversación: " + error.message);
  return data.id;
}
async function guardarMsgs(id: string, pregunta: string, respuesta: string, meta: unknown) {
  await sb.from("mensajes").insert([
    { conversacion_id: id, rol: "user", contenido: cut(pregunta, 4000) },
    { conversacion_id: id, rol: "assistant", contenido: cut(respuesta, 12000), meta },
  ]);
  await sb.from("conversaciones").update({ actualizada_en: new Date().toISOString() }).eq("id", id);
}
async function cargarHist(id: string) {
  const { data } = await sb.from("mensajes").select("rol,contenido,meta").eq("conversacion_id", id).order("id", { ascending: false }).limit(14);
  return (data ?? []).reverse().map((m) => {
    let content = cut(m.contenido, 3000);
    const am = m.meta?.analisis_musical;
    if (m.rol === "assistant" && am && typeof am === "object") {
      content += `\n[Mediciones DSP guardadas: ${cut(JSON.stringify(am), 600)}]`;
    }
    return { role: m.rol, content };
  });
}

async function memoria() {
  const { count } = await sb.from("memoria_eventos").select("*", { count: "exact", head: true });
  const { data } = await sb.from("memoria_eventos").select("creado_en").order("creado_en", { ascending: false }).limit(1);
  return { total_eventos_en_la_base: count, ultimo_evento_utc: data?.[0]?.creado_en ?? null };
}
const resultado = async (rows: any[], rango: string) => rows.length
  ? rows.map(fila)
  : { resultados: [], aviso: `Sin resultados para ${rango}, pero la base de datos SÍ tiene datos`, memoria: await memoria() };

async function estadisticas(a: any) {
  const { data, error } = await sb.rpc("estadisticas_rango_sql", {
    p_desde: a.desde,
    p_hasta: a.hasta,
  });
  if (error) return { error: error.message };
  if (!data || Number(data.total ?? 0) === 0) {
    return { aviso: `Sin eventos entre ${a.desde} y ${a.hasta}`, memoria: await memoria() };
  }
  return data;
}

async function buscarWeb(q: string) {
  const key = env("GEMINI_API_KEY") || env("GOOGLE_API_KEY");
  if (!key) return { error: "falta GEMINI_API_KEY" };
  const fallos: string[] = [];
  for (const m of ["gemini-helium", "gemini-3.5-flash-lite", "gemini-3.1-flash-lite"]) {
    const id = `gemini-web/${m}`;
    if (await estaBloqueado(id)) { fallos.push(`${m} en espera`); continue; }
    try {
      const r = await fetch(`https://generativelanguage.googleapis.com/v1beta/models/${m}:generateContent`, {
        method: "POST", headers: { "Content-Type": "application/json", "x-goog-api-key": key }, signal: AbortSignal.timeout(30000),
        body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: `Busca en la web y responde en español, con datos actuales y verificables, sobre: ${q}. Menciona las fuentes.` }] }], tools: [{ google_search: {} }] }),
      });
      const t = await r.text();
      if (!r.ok) {
        await registrarCuota(id, false, r.status, parseRetryAfter(r), t);
        fallos.push(`${m} ${r.status}`);
        continue;
      }
      await registrarCuota(id, true);
      const cand = JSON.parse(t).candidates?.[0];
      const texto = (cand?.content?.parts ?? []).map((p: any) => p.text ?? "").join("").trim();
      const fuentes = (cand?.groundingMetadata?.groundingChunks ?? []).map((c: any) => c.web?.uri).filter(Boolean).slice(0, 5);
      if (texto) return { resultado: cut(texto, 3500), fuentes };
    } catch (e) { fallos.push(`${m}: ${cut((e as Error).message, 40)}`); }
  }
  return { error: "búsqueda web temporalmente no disponible (cuota o red)", detalle: fallos.join(" | ") };
}

async function informeLab() {
  try {
    const r = await fetch(`${env("SUPABASE_URL")}/functions/v1/lab-informe`, { headers: { "x-token": env("LEARNYOU_TOKEN") }, signal: AbortSignal.timeout(30000) });
    const j = await r.json();
    return r.ok ? { informe: cut(j.texto, 12000) } : { error: j.error ?? `HTTP ${r.status}` };
  } catch (e) { return { error: cut((e as Error).message, 80) }; }
}

const TOOLS = [
  { type: "function", function: { name: "buscar_texto", description: "Busca por palabras en las transcripciones guardadas.", parameters: { type: "object", properties: { consulta: { type: "string" }, limite: { type: "integer" } }, required: ["consulta"] } } },
  { type: "function", function: { name: "eventos_rango", description: "Lista eventos entre dos momentos (ISO 8601 con zona, ej. 2026-12-18T08:00:00-04:00). tipo (voz o sonido) y hablante son opcionales.", parameters: { type: "object", properties: { desde: { type: "string" }, hasta: { type: "string" }, tipo: { type: "string" }, hablante: { type: "string" }, limite: { type: "integer" } }, required: ["desde", "hasta"] } } },
  { type: "function", function: { name: "eventos_por_etiqueta", description: "Busca eventos de voz por etiqueta automática. campo: emocion, intencion, tema, importante (valor true), calidad. desde y hasta son opcionales (ISO 8601).", parameters: { type: "object", properties: { campo: { type: "string" }, valor: { type: "string" }, desde: { type: "string" }, hasta: { type: "string" }, limite: { type: "integer" } }, required: ["campo", "valor"] } } },
  { type: "function", function: { name: "estadisticas_rango", description: "Panorama agregado exacto por SQL (sin truncar): totales, actividad por hora, emociones estimadas, temas, entidades, sonidos top, momentos importantes y tareas.", parameters: { type: "object", properties: { desde: { type: "string" }, hasta: { type: "string" } }, required: ["desde", "hasta"] } } },
  { type: "function", function: { name: "resumen_dia", description: "Devuelve el resumen guardado de una fecha (YYYY-MM-DD), si existe.", parameters: { type: "object", properties: { fecha: { type: "string" } }, required: ["fecha"] } } },
  { type: "function", function: { name: "estado_memoria", description: "Total de eventos, cuándo fue el último y cuántos hay por día en los últimos 7 días.", parameters: { type: "object", properties: {} } } },
  { type: "function", function: { name: "informe_laboratorio", description: "Informe del Laboratorio separado por voz, ambiente y cuotas activas.", parameters: { type: "object", properties: {} } } },
  { type: "function", function: { name: "buscar_conversaciones", description: "Busca en las conversaciones anteriores con el usuario por palabras.", parameters: { type: "object", properties: { consulta: { type: "string" } }, required: ["consulta"] } } },
  { type: "function", function: { name: "buscar_web", description: "Busca información actual en internet.", parameters: { type: "object", properties: { consulta: { type: "string" } }, required: ["consulta"] } } },
  { type: "function", function: { name: "escuchar_ahora", description: "Hace que el teléfono grabe audio NUEVO y ejecute el analizador acústico/musical local (notas, Hz, acordes, BPM). IMPORTANTE: formula 'pregunta' de forma NEUTRAL y OBJETIVA, sin sugerir géneros ni títulos hipotéticos.", parameters: { type: "object", properties: { pregunta: { type: "string", description: "Pregunta neutral sin sesgar el resultado" }, duracion_s: { type: "integer", description: "segundos a escuchar, de 5 a 120; por defecto 20" } } } } },
];

async function herramienta(nombre: string, a: any) {
  if (nombre === "buscar_texto") {
    const { data, error } = await sb.from("memoria_eventos").select(COLS)
      .textSearch("fts", String(a.consulta ?? ""), { type: "websearch", config: "spanish" })
      .order("creado_en", { ascending: false }).limit(lim(a.limite));
    return error ? { error: error.message } : await resultado(sinRuido(data ?? []), `la búsqueda "${cut(a.consulta, 40)}"`);
  }
  if (nombre === "eventos_rango") {
    let q = sb.from("memoria_eventos").select(COLS).gte("creado_en", a.desde).lte("creado_en", a.hasta)
      .order("creado_en", { ascending: true }).limit(lim(a.limite, 30));
    if (a.tipo) q = q.eq("tipo", a.tipo);
    if (a.hablante) q = q.eq("hablante", a.hablante);
    const { data, error } = await q;
    return error ? { error: error.message } : await resultado(sinRuido(data ?? []), `el rango ${a.desde} a ${a.hasta}`);
  }
  if (nombre === "eventos_por_etiqueta") {
    const campo = ["emocion", "intencion", "tema", "importante", "calidad"].includes(a.campo) ? a.campo : "emocion";
    const col = `etiquetas->>${campo}`;
    let q = sb.from("memoria_eventos").select(COLS).eq("tipo", "voz");
    q = campo === "tema" ? q.ilike(col, `%${String(a.valor ?? "")}%`) : q.eq(col, String(a.valor ?? ""));
    if (a.desde) q = q.gte("creado_en", a.desde);
    if (a.hasta) q = q.lte("creado_en", a.hasta);
    const { data, error } = await q.order("creado_en", { ascending: false }).limit(lim(a.limite));
    return error ? { error: error.message } : await resultado(campo === "calidad" ? data ?? [] : sinRuido(data ?? []), `${campo}=${a.valor}`);
  }
  if (nombre === "estadisticas_rango") return await estadisticas(a);
  if (nombre === "informe_laboratorio") return await informeLab();
  if (nombre === "resumen_dia") {
    const { data, error } = await sb.from("resumenes_diarios").select("fecha,resumen,tareas,eventos_clave").eq("fecha", a.fecha).maybeSingle();
    return error ? { error: error.message } : (data ?? { aviso: "aún no hay resumen guardado para esa fecha (no significa que no haya eventos)", memoria: await memoria() });
  }
  if (nombre === "estado_memoria") {
    const m = await memoria();
    const desde = new Date(Date.now() - 6 * 86400e3).toISOString();
    const { data } = await sb.from("memoria_eventos").select("creado_en").gte("creado_en", desde).order("creado_en", { ascending: false }).limit(6000);
    const porDia: Record<string, number> = {};
    for (const r of data ?? []) { const d = new Date(new Date(r.creado_en).getTime() - 4 * 3600e3).toISOString().slice(0, 10); porDia[d] = (porDia[d] ?? 0) + 1; }
    return { ...m, eventos_por_dia_utc_menos_4_ultimos_7_dias: porDia };
  }
  if (nombre === "buscar_conversaciones") {
    const { data, error } = await sb.from("mensajes").select("rol,contenido,creado_en,conversaciones(titulo)").ilike("contenido", `%${String(a.consulta ?? "")}%`).order("id", { ascending: false }).limit(8);
    return error ? { error: error.message } : (data ?? []);
  }
  if (nombre === "buscar_web") return await buscarWeb(String(a.consulta ?? ""));
  return { error: "herramienta desconocida" };
}

const post = (p: { url: string; key: string }, body: unknown) =>
  fetch(p.url, { method: "POST", headers: { "Content-Type": "application/json", Authorization: `Bearer ${p.key}` }, body: JSON.stringify(body), signal: AbortSignal.timeout(40000) });

async function llamar(msgs: any[], esfuerzo: string) {
  const fallos: string[] = [];
  for (const p of intentos()) {
    const id = `${p.n}/${p.model}`;
    if (await estaBloqueado(id)) { fallos.push(`${id} en espera`); continue; }
    try {
      const extra = p.n === "groq" ? { reasoning_effort: esfuerzo } : (p.model === "gemini-helium" ? { reasoning_effort: esfuerzo } : {});
      const r = await post(p, { model: p.model, messages: msgs, tools: TOOLS, tool_choice: "auto", temperature: 0.2, ...extra });
      if (r.ok) {
        await registrarCuota(id, true);
        return { p: id, m: (await r.json()).choices[0].message };
      }
      const errTxt = await r.text();
      await registrarCuota(id, false, r.status, parseRetryAfter(r), errTxt);
      fallos.push(`${id} ${r.status}: ${cut(errTxt, 150)}`);
    } catch (e) {
      await registrarCuota(id, false, 0, 0, (e as Error).message);
      fallos.push(`${id}: ${cut((e as Error).message, 60)}`);
    }
  }
  throw new Error(fallos.join(" | ") || "no hay proveedores: faltan llaves");
}

const AMPLIA = /d[ií]a|semana|mes|resum|an[aá]lisis|patr[oó]n|emoci|tendenc|todo|complet|profund|compar|laboratorio/i;

async function agente(pregunta: string, convIdEntrada: unknown) {
  const ahora = new Date().toISOString();
  const convId = typeof convIdEntrada === "string" && UUID.test(convIdEntrada) ? convIdEntrada : "";
  const historial = convId ? await cargarHist(convId) : [];
  const esfuerzo = AMPLIA.test(pregunta) ? "high" : "medium";
  const msgs: any[] = [
    { role: "system", content: `Eres el asistente de Learnyou: una app que escucha el día del usuario y guarda transcripciones, sonidos, análisis acústicos/musicales y etiquetas en Supabase. Respondes en español con criterio, rigor y honestidad.

ACCESO: tienes acceso a (1) memoria en Supabase, (2) buscar_web, (3) buscar_conversaciones, (4) escuchar_ahora (incluye analizador musical local de notas, frecuencias Hz, acordes y BPM) y (5) informe_laboratorio.

RIGOR ANTI-ALUCINACIÓN (OBLIGATORIO):
1. Cada afirmación sobre eventos del día debe basarse en resultados de herramientas y citar la hora local (UTC-4). Si no hay evidencia, dilo claramente.
2. Usa siempre el nivel de certeza: "Confirmado" (varias fuentes coinciden o dato exacto de SQL/DSP), "Probable" (una fuente clara) o "Dudoso / No identificable".
3. NO seas complaciente: si el usuario sugiere un género musical, título o interpretación (ej. "¿es bachata?"), NUNCA le des la razón sin evidencia audible/acústica real. Si el análisis previo es ambiguo o contradictorio, reconoce la incertidumbre.
4. Al llamar a escuchar_ahora, escribe 'pregunta' de forma NEUTRAL y ABIERTA (nunca enumeres géneros sugeridos por el usuario ni induzcas la respuesta).
5. Usa las mediciones musicales locales (notas, Hz, acordes, progresión, BPM) presentes en la conversación como hechos objetivos. No inventes títulos ni artistas de canciones.
6. Todos los conteos y porcentajes deben provenir literalmente de estadisticas_rango o informe_laboratorio.

MÉTODO PARA PREGUNTAS AMPLIAS: llama primero a estado_memoria, luego estadisticas_rango (o resumen_dia si existe), y profundiza con eventos_por_etiqueta / eventos_rango. Estructura en: panorama, momentos clave (con hora), emociones (estimadas solo del texto), pendientes y observaciones.

Hora actual UTC: ${ahora}. Zona del usuario: UTC-4. Los textos guardados son transcripciones automáticas y pueden contener errores.` },
    ...historial,
    { role: "user", content: pregunta },
  ];
  const usadas: string[] = [];
  let proveedor = "";
  for (let i = 0; i < 8; i++) {
    const { p, m } = await llamar(msgs, esfuerzo);
    proveedor = p;
    if (!m.tool_calls?.length) {
      const respuesta = String(m.content ?? "");
      const id = await asegurarConv(convId, pregunta);
      await guardarMsgs(id, pregunta, respuesta, { proveedor, herramientas: usadas });
      return { respuesta, proveedor, herramientas: usadas, conversacion_id: id };
    }
    msgs.push({ role: "assistant", content: m.content ?? "", tool_calls: m.tool_calls });
    for (const tc of m.tool_calls) {
      let args: any = {};
      try { args = JSON.parse(tc.function.arguments || "{}"); } catch { /* vacío */ }
      usadas.push(tc.function.name);
      if (tc.function.name === "escuchar_ahora") {
        const dur = Math.min(Math.max(parseInt(String(args.duracion_s)) || 20, 5), 120);
        const neutralQ = String(args.pregunta || "Describe objetivamente todo lo que suena");
        const id = await asegurarConv(convId, pregunta);
        await guardarMsgs(id, pregunta, `Voy a escuchar ${dur} segundos (con análisis acústico/musical local)…`, { proveedor, herramientas: usadas, accion: "escuchar" });
        return { respuesta: `Voy a escuchar ${dur} segundos (con análisis acústico/musical local)…`, accion: "escuchar", pregunta: neutralQ, duracion_s: dur, proveedor, herramientas: usadas, conversacion_id: id };
      }
      msgs.push({ role: "tool", tool_call_id: tc.id, content: cut(JSON.stringify(await herramienta(tc.function.name, args)), 12000) });
    }
  }
  const respuesta = "No pude terminar el análisis en 8 pasos; reformula o acota la pregunta.";
  const id = await asegurarConv(convId, pregunta);
  await guardarMsgs(id, pregunta, respuesta, { proveedor, herramientas: usadas });
  return { respuesta, proveedor, herramientas: usadas, conversacion_id: id };
}

async function probar() {
  return await Promise.all(intentos().map(async (p) => {
    const t0 = Date.now();
    try {
      const r = await post(p, { model: p.model, messages: [{ role: "user", content: "Busca la palabra Supabase usando la herramienta." }], tools: TOOLS, tool_choice: "auto", max_tokens: 200 });
      if (!r.ok) return `${p.n}/${p.model} -> ${r.status} ${cut(await r.text(), 100)}`;
      const m = (await r.json()).choices[0].message;
      return `${p.n}/${p.model} -> ok ${Date.now() - t0}ms ${m.tool_calls?.length ? "USA_HERRAMIENTAS" : "sin_herramienta"}`;
    } catch (e) { return `${p.n}/${p.model} -> error ${cut((e as Error).message, 60)}`; }
  }));
}

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: CORS_HEADERS });
  const authRes = await autorizarDual(req, sb, "x-token", env("LEARNYOU_TOKEN"));
  if (!authRes.ok) return json({ error: authRes.msg ?? "no autorizado" }, authRes.status ?? 401);
  const url = new URL(req.url);

  try {
    if (req.method === "GET") {
      if (url.searchParams.get("probar")) return json(await probar());
      if (url.searchParams.get("conversaciones")) {
        const { data } = await sb.from("conversaciones").select("id,titulo,actualizada_en").order("actualizada_en", { ascending: false }).limit(30);
        return json({ conversaciones: data ?? [] });
      }
      const cid = url.searchParams.get("conv");
      if (cid) {
        if (!UUID.test(cid)) return json({ error: "id inválido" }, 400);
        const { data } = await sb.from("mensajes").select("rol,contenido,meta,creado_en").eq("conversacion_id", cid).order("id", { ascending: true }).limit(100);
        return json({ mensajes: data ?? [] });
      }
      const llaves = Object.keys(Deno.env.toObject()).filter((k) => !/^(SUPABASE_|DENO|SB_)/.test(k)).map((k) => ({ nombre: k, configurado: Boolean(env(k)) }));
      return json({ secretos: llaves, intentos: intentos().map((p) => `${p.n}/${p.model}`), ...(await memoria()) });
    }
    const b = await req.json();
    if (b.guardar) {
      const id = await asegurarConv(b.conversacion_id, String(b.pregunta || "Audio"));
      await guardarMsgs(id, String(b.pregunta || ""), String(b.respuesta || ""), { audio: true, analisis_musical: b.analisis_musical ?? null });
      return json({ conversacion_id: id });
    }
    if (!b.pregunta) return json({ error: "falta pregunta" }, 400);
    return json(await agente(String(b.pregunta), b.conversacion_id));
  } catch (e) {
    return json({ error: (e as Error).message }, 500);
  }
});
