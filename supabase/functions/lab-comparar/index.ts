import { createClient } from "npm:@supabase/supabase-js@2.49.4";

const env = (k: string) => Deno.env.get(k) ?? "";
const serviceKey = env("SUPABASE_SERVICE_ROLE_KEY") || (() => {
  try { return JSON.parse(env("SUPABASE_SECRET_KEYS"))["default"] ?? ""; } catch { return ""; }
})();
const sb = createClient(env("SUPABASE_URL"), serviceKey);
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
const cut = (s: unknown, n = 120) => String(s ?? "").replace(/\s+/g, " ").slice(0, n);

function safeEq(a: string, b: string): boolean {
  if (!a || !b || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

const norm = (t: string) => t.toLowerCase().normalize("NFD").replace(/[\u0300-\u036f]/g, "").replace(/[^a-z0-9\s]/g, " ").replace(/\s+/g, " ").trim();
function wer(ref: string, hip: string): number | null {
  const r = norm(ref).split(" ").filter(Boolean), h = norm(hip).split(" ").filter(Boolean);
  if (!r.length && !h.length) return null;
  if (!r.length) return 1;
  let prev = Array.from({ length: h.length + 1 }, (_, j) => j);
  for (let i = 1; i <= r.length; i++) {
    const cur = [i];
    for (let j = 1; j <= h.length; j++) cur[j] = Math.min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (r[i - 1] === h[j - 1] ? 0 : 1));
    prev = cur;
  }
  return Math.min(1, prev[h.length] / r.length);
}
function b64(b: Uint8Array) { let s = ""; for (let i = 0; i < b.length; i += 0x8000) s += String.fromCharCode(...b.subarray(i, i + 0x8000)); return btoa(s); }
function rmsDb(b: Uint8Array): number | null {
  if (b.length < 100) return null;
  const dv = new DataView(b.buffer, b.byteOffset + 44, b.length - 44), n = Math.floor(dv.byteLength / 2);
  let acc = 0; for (let i = 0; i < n; i++) { const v = dv.getInt16(i * 2, true) / 32768; acc += v * v; }
  return 20 * Math.log10(Math.sqrt(acc / n) + 1e-9);
}

type Res = { motor: string; texto: string | null; ms: number; error: string | null; status?: number; percepcion?: any };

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
      p_cooldown_min_ms: 10 * 60_000,
    });
  } catch { /* no bloquear comparación */ }
}

function parseRetryAfter(r: Response): number {
  const ra = r.headers.get("retry-after");
  if (!ra) return 0;
  const secs = Number(ra);
  if (Number.isFinite(secs) && secs > 0) return Math.min(secs * 1000, 12 * 3600_000);
  const dt = Date.parse(ra);
  return Number.isFinite(dt) ? Math.max(0, Math.min(dt - Date.now(), 12 * 3600_000)) : 0;
}

async function groqWhisper(model: string, bytes: Uint8Array): Promise<Res> {
  const motor = `groq/${model}`, t0 = Date.now();
  if (await estaBloqueado(motor)) return { motor, texto: null, ms: 0, status: 429, error: "en espera por cuota (cuota_modelos)" };
  try {
    const fd = new FormData();
    fd.append("file", new Blob([bytes], { type: "audio/wav" }), "audio.wav");
    fd.append("model", model); fd.append("language", "es"); fd.append("response_format", "verbose_json"); fd.append("temperature", "0");
    const r = await fetch("https://api.groq.com/openai/v1/audio/transcriptions", { method: "POST", headers: { Authorization: `Bearer ${env("GROQ_API_KEY")}` }, body: fd, signal: AbortSignal.timeout(40000) });
    const t = await r.text();
    if (!r.ok) {
      await registrarCuota(motor, false, r.status, parseRetryAfter(r), t);
      return { motor, texto: null, ms: Date.now() - t0, status: r.status, error: `${r.status} ${cut(t, 1200)}` };
    }
    await registrarCuota(motor, true);
    const d = JSON.parse(t);
    const texto = d.segments ? d.segments.filter((s: any) => !((s.no_speech_prob ?? 0) > 0.5 || (s.avg_logprob ?? 0) < -1)).map((s: any) => s.text).join("").trim() : String(d.text ?? "").trim();
    return { motor, texto, ms: Date.now() - t0, error: null };
  } catch (e) {
    const msg = cut((e as Error).message, 400);
    await registrarCuota(motor, false, 0, 0, msg);
    return { motor, texto: null, ms: Date.now() - t0, error: msg };
  }
}

const PROMPT_PERC = 'Escucha este audio como una persona atenta. Responde SOLO un objeto JSON válido, sin markdown ni texto adicional. Si un campo no aplica, usa cadena vacía "" o lista vacía []. Nunca copies los nombres de ejemplo.\nEsquema: {"transcripcion":"","inteligible":"si|parcial|no","voces":0,"sonidos":[],"musica":"","emocion":"","escena":"","certeza":"alta|media|baja"}';
const PROMPT_ASR = 'Transcribe literalmente en español lo que dicen las voces humanas en este audio. Si no hay voz inteligible o solo hay ruido/música, devuelve cadena vacía "". No inventes ni agregues comentarios.';
const parse = (t: string) => { try { return JSON.parse(t.slice(t.indexOf("{"), t.lastIndexOf("}") + 1)); } catch { return null; } };
const PLACEHOLDERS = /^(una frase|estimada|vacio|vacío|descripci[oó]n o vac[ií]o|literal en espa[nñ]ol.*)$/i;

function limpiarOmni(p: any) {
  if (!p || typeof p !== "object") return { error: "respuesta ilegible" };
  for (const k of ["escena", "emocion", "musica", "transcripcion"]) {
    if (typeof p[k] === "string" && PLACEHOLDERS.test(p[k].trim())) p[k] = "";
  }
  if (!Array.isArray(p.sonidos)) p.sonidos = [];
  if (!p.escena && !p.musica && p.sonidos.length === 0) return { error: "solo placeholders o vacío" };
  return p;
}

async function geminiAudio(data: string, esAmbiente: boolean): Promise<Res> {
  const key = env("GEMINI_API_KEY") || env("GOOGLE_API_KEY");
  const modelos = esAmbiente
    ? ["gemini-helium", "gemini-3.5-flash-lite"]
    : ["gemini-transcribe-1", "gemini-helium", "gemini-3.5-flash-lite", "gemini-4-hydrogen"];
  let ultimo: Res = { motor: "gemini", texto: null, ms: 0, error: "sin intento" };

  for (const model of modelos) {
    const motor = `gemini/${model}`, t0 = Date.now();
    if (await estaBloqueado(motor)) { ultimo = { motor, texto: null, ms: 0, status: 429, error: "en espera por cuota" }; continue; }
    try {
      const esTranscribe = model.includes("transcribe");
      const prompt = esTranscribe ? PROMPT_ASR : PROMPT_PERC;
      const genCfg: Record<string, unknown> = esTranscribe ? {} : { responseMimeType: "application/json" };
      const r = await fetch(`https://generativelanguage.googleapis.com/v1beta/models/${model}:generateContent`, {
        method: "POST",
        headers: { "Content-Type": "application/json", "x-goog-api-key": key },
        signal: AbortSignal.timeout(40000),
        body: JSON.stringify({ contents: [{ parts: [{ text: prompt }, { inline_data: { mime_type: "audio/wav", data } }] }], generationConfig: genCfg }),
      });
      const t = await r.text();
      if (!r.ok) {
        await registrarCuota(motor, false, r.status, parseRetryAfter(r), t);
        ultimo = { motor, texto: null, ms: Date.now() - t0, status: r.status, error: `${r.status} ${cut(t, 1200)}` };
        continue;
      }
      await registrarCuota(motor, true);
      const raw = (JSON.parse(t).candidates?.[0]?.content?.parts ?? []).map((x: any) => x.text ?? "").join("").trim();
      if (esTranscribe) return { motor, texto: raw, ms: Date.now() - t0, error: null };
      const p = parse(raw);
      if (!p) { ultimo = { motor, texto: null, ms: Date.now() - t0, error: `respuesta ilegible: ${cut(raw, 400)}` }; continue; }
      return { motor, texto: String(p.transcripcion ?? "").trim(), ms: Date.now() - t0, error: null, percepcion: p };
    } catch (e) {
      const msg = cut((e as Error).message, 400);
      await registrarCuota(motor, false, 0, 0, msg);
      ultimo = { motor, texto: null, ms: Date.now() - t0, error: msg };
    }
  }
  return ultimo;
}

async function nvidiaAmbiente(data: string) {
  const model = "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning";
  const motor = `nvidia/${model}`;
  if (await estaBloqueado(motor)) return { error: "en espera por cuota" };
  try {
    const call = (part: unknown) => fetch("https://integrate.api.nvidia.com/v1/chat/completions", {
      method: "POST",
      signal: AbortSignal.timeout(35000),
      headers: { Authorization: `Bearer ${env("NVIDIA_API_KEY")}`, "Content-Type": "application/json" },
      body: JSON.stringify({
        model,
        max_tokens: 800,
        chat_template_kwargs: { enable_thinking: false },
        messages: [{ role: "user", content: [{ type: "text", text: PROMPT_PERC }, part] }],
      }),
    });
    let r = await call({ type: "input_audio", input_audio: { data, format: "wav" } });
    if (r.status === 400 || r.status === 422) r = await call({ type: "audio_url", audio_url: { url: "data:audio/wav;base64," + data } });
    if (!r.ok) {
      const body = await r.text();
      await registrarCuota(motor, false, r.status, parseRetryAfter(r), body);
      return { error: `${r.status} ${cut(body, 600)}` };
    }
    await registrarCuota(motor, true);
    const content = (await r.json()).choices?.[0]?.message?.content ?? "";
    const parsed = parse(content);
    return parsed ? limpiarOmni(parsed) : { error: "respuesta ilegible" };
  } catch (e) {
    return { error: cut((e as Error).message, 200) };
  }
}

async function corregir(m: any, res: Res[]): Promise<string | null> {
  if (m.hablante === "ambiente") return null;
  const local = String(m.texto_local ?? "").trim();
  if (local.length < 8) return null;
  const g = res.find((r) => r.motor.startsWith("gemini") && r.texto);
  if (!g) return null;
  const acuerdo = res.some((r) => r !== g && r.texto && (wer(g.texto!, r.texto) ?? 1) <= 0.35);
  if (!acuerdo || (wer(g.texto!, local) ?? 0) < 0.3) return null;

  let ev: any = null;
  if (m.evento_uuid) {
    const { data } = await sb.from("memoria_eventos").select("id,metricas").eq("id", m.evento_uuid).maybeSingle();
    ev = data;
  } else {
    const fin = new Date(m.creado_en).getTime();
    const { data } = await sb.from("memoria_eventos").select("id,metricas").eq("texto", m.texto_local)
      .gte("creado_en", new Date(fin - 48 * 3600e3).toISOString()).lte("creado_en", new Date(fin + 600e3).toISOString())
      .order("creado_en", { ascending: false }).limit(1);
    ev = data?.[0] ?? null;
  }
  if (!ev) return null;
  const { error } = await sb.from("memoria_eventos").update({
    texto: g.texto,
    metricas: { ...(ev.metricas ?? {}), texto_local: m.texto_local, corregido_por: g.motor, percepcion: g.percepcion ?? null },
    etiquetas: null, etiquetado_en: null,
  }).eq("id", ev.id);
  return error ? null : ev.id;
}

async function procesar(m: any) {
  const dl = await sb.storage.from("lab-audio").download(m.ruta);
  if (dl.error || !dl.data) {
    await sb.from("lab_muestras").update({ estado: "error", error: "audio ausente en storage: " + cut(dl.error?.message, 300) }).eq("id", m.id);
    return "sin audio";
  }
  const bytes = new Uint8Array(await dl.data.arrayBuffer()), data = b64(bytes), rms = rmsDb(bytes);
  const esAmbiente = m.hablante === "ambiente";

  if (esAmbiente) {
    const [g, nv] = await Promise.all([geminiAudio(data, true), nvidiaAmbiente(data)]);
    if (g.texto === null) {
      const es429 = g.status === 429;
      const intentos = es429 ? (m.intentos ?? 0) : (m.intentos ?? 0) + 1;
      await sb.from("lab_muestras").update({
        intentos, rms_db: rms,
        error: `${g.motor}: ${cut(g.error, 1000)}`,
        estado: !es429 && intentos >= 5 ? "error" : "pendiente",
      }).eq("id", m.id);
      return es429 ? "en espera (429, audio conservado)" : "fallo temporal (audio conservado)";
    }
    await sb.from("lab_resultados").upsert([{
      muestra_id: m.id, motor: g.motor, texto: g.texto, ms: g.ms, error: g.error, wer_vs_local: null, wer_vs_ref: null,
    }], { onConflict: "muestra_id,motor" });
    await sb.from("lab_muestras").update({
      rms_db: rms, percepcion: { gemini: g.percepcion ?? null, nvidia: nv },
      estado: "procesada", procesada_en: new Date().toISOString(), error: null,
    }).eq("id", m.id);
    await sb.storage.from("lab-audio").remove([m.ruta]);
    return "ambiente ok";
  }

  const [g, wTurbo] = await Promise.all([geminiAudio(data, false), groqWhisper("whisper-large-v3-turbo", bytes)]);
  const res: Res[] = [g, wTurbo];

  const necesitaV3 = (wTurbo.texto === null && wTurbo.status !== 429) ||
    (g.texto !== null && wTurbo.texto !== null && (wer(g.texto, wTurbo.texto) ?? 0) > 0.35);
  if (necesitaV3) {
    res.push(await groqWhisper("whisper-large-v3", bytes));
  }

  const ok = res.filter((r) => r.texto !== null);
  if (!ok.length) {
    const soloCuota = res.every((r) => r.status === 429);
    const intentos = soloCuota ? (m.intentos ?? 0) : (m.intentos ?? 0) + 1;
    await sb.from("lab_muestras").update({
      intentos, rms_db: rms,
      error: res.map((r) => `${r.motor}: ${r.error}`).join(" | ").slice(0, 1500),
      estado: !soloCuota && intentos >= 5 ? "error" : "pendiente",
    }).eq("id", m.id);
    return soloCuota ? "en espera por cuota (audio conservado)" : "sin respuesta (audio conservado)";
  }

  const edadHoras = (Date.now() - Date.parse(m.creado_en)) / 3600e3;
  const groqBloqueado = wTurbo.status === 429 && ok.length < 2;
  const local = m.texto_local ?? "";
  await sb.from("lab_resultados").upsert(res.map((r) => ({
    muestra_id: m.id, motor: r.motor, texto: r.texto, ms: r.ms, error: r.error,
    wer_vs_local: r.texto === null ? null : wer(r.texto, local),
    wer_vs_ref: null,
  })), { onConflict: "muestra_id,motor" });

  // No borrar el audio ni dar la muestra por procesada si solo respondio 1 motor por 429 de Groq (< 24 h).
  if (groqBloqueado && edadHoras < 24) {
    await sb.from("lab_muestras").update({
      rms_db: rms,
      percepcion: { gemini: g.percepcion ?? null },
      error: "esperando segundo motor (Groq 429, audio conservado)",
      estado: "pendiente",
    }).eq("id", m.id);
    return "parcial: esperando Groq (audio conservado)";
  }

  let ref = ok[0], mejor = Infinity;
  if (ok.length > 1) for (const x of ok) {
    const prom = ok.filter((y) => y !== x).reduce((s, y) => s + (wer(y.texto!, x.texto!) ?? 0), 0) / (ok.length - 1);
    if (prom < mejor) { mejor = prom; ref = x; }
  }
  await sb.from("lab_resultados").upsert(res.map((r) => ({
    muestra_id: m.id, motor: r.motor, texto: r.texto, ms: r.ms, error: r.error,
    wer_vs_local: r.texto === null ? null : wer(r.texto, local),
    wer_vs_ref: r.texto === null || r === ref ? null : wer(ref.texto!, r.texto),
  })), { onConflict: "muestra_id,motor" });
  const corregido = await corregir(m, res);
  await sb.from("lab_muestras").update({
    texto_ref: ref.texto, motor_ref: ref.motor, wer_local_ref: wer(ref.texto!, local),
    rms_db: rms, percepcion: { gemini: g.percepcion ?? null },
    evento_corregido: corregido, estado: "procesada", procesada_en: new Date().toISOString(), error: null,
  }).eq("id", m.id);
  await sb.storage.from("lab-audio").remove([m.ruta]);
  return corregido ? "ok, corregido" : "ok";
}

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: CORS_HEADERS });
  const authRes = await autorizarDual(req, sb, "x-token", env("LEARNYOU_TOKEN"));
  if (!authRes.ok) return json({ error: authRes.msg ?? "no autorizado" }, authRes.status ?? 401);
  const { data, error } = await sb.from("lab_muestras")
    .select("id,ruta,hablante,texto_local,intentos,creado_en,evento_uuid")
    .eq("estado", "pendiente")
    .order("id")
    .limit(2);
  if (error) return json({ error: error.message }, 500);
  const salida: string[] = [];
  for (const m of data ?? []) {
    try { salida.push(`${m.id}: ${await procesar(m)}`); } catch (e) { salida.push(`${m.id}: error ${cut((e as Error).message, 200)}`); }
  }
  return json({ procesadas: salida });
});
