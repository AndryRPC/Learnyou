import { createClient } from "npm:@supabase/supabase-js@2.49.4";

const env = (k: string) => Deno.env.get(k) ?? "";
const key = env("SUPABASE_SERVICE_ROLE_KEY") || (() => { try { return JSON.parse(env("SUPABASE_SECRET_KEYS"))["default"] ?? ""; } catch { return ""; } })();
const sb = createClient(env("SUPABASE_URL"), key);
const CORS = { "Access-Control-Allow-Origin": "*", "Access-Control-Allow-Headers": "x-token, content-type", "Access-Control-Allow-Methods": "POST, OPTIONS" };
const json = (o: unknown, s = 200) => new Response(JSON.stringify(o), { status: s, headers: { ...CORS, "Content-Type": "application/json" } });
const MODELOS = ["gemini-live-1", "gemini-4-live", "gemini-3.8-live"];

function safeEq(a: string, b: string): boolean {
  if (!a || !b || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

async function token() {
  const r = await fetch("https://generativelanguage.googleapis.com/v1beta/auth_tokens", {
    method: "POST",
    headers: { "x-goog-api-key": env("GEMINI_API_KEY"), "Content-Type": "application/json" },
    body: JSON.stringify({
      uses: 3,
      expireTime: new Date(Date.now() + 60 * 60e3).toISOString(),
      newSessionExpireTime: new Date(Date.now() + 5 * 60e3).toISOString(),
    }),
  });
  const d = await r.json();
  if (!r.ok) throw new Error(r.status + " " + (d.error?.message ?? ""));
  return d.name as string;
}

async function probar(model: string) {
  const t = await token();
  return await new Promise<string>((ok) => {
    const ws = new WebSocket("wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContentConstrained?access_token=" + t);
    const fin = (s: string) => { ok(s.slice(0, 220)); try { ws.close(); } catch { /**/ } };
    setTimeout(() => fin("sin respuesta"), 12000);
    ws.onopen = () => ws.send(JSON.stringify({ setup: { model: "models/" + model, generationConfig: { responseModalities: ["AUDIO"] }, inputAudioTranscription: {}, outputAudioTranscription: {} } }));
    ws.onmessage = async (e) => fin(typeof e.data === "string" ? e.data : await new Response(e.data).text());
    ws.onclose = (e) => fin("cerrado " + e.code + " " + e.reason);
  });
}

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: CORS });
  const t = env("LEARNYOU_TOKEN");
  if (!t || !safeEq(req.headers.get("x-token") ?? "", t)) return json({ error: "no autorizado" }, 401);
  const b = await req.json().catch(() => ({}));
  try {
    if (b.accion === "probar") return json(Object.fromEntries(await Promise.all(MODELOS.map(async (m) => [m, await probar(m)]))));
    if (b.accion === "token") return json({ token: await token(), modelos: MODELOS });
    if (b.accion === "memoria") {
      const desde = new Date(Date.now() - (Number(b.horas) || 24) * 3600e3).toISOString();
      let q = sb.from("memoria_eventos").select("creado_en,tipo,hablante,texto,sonidos,entorno", { count: "exact" })
        .gte("creado_en", desde).order("creado_en", { ascending: false }).limit(60);
      if (b.texto) q = q.ilike("texto", "%" + String(b.texto).replace(/[%_]/g, "") + "%");
      const { data, count, error } = await q;
      if (error) throw new Error(error.message);
      return json({ total_en_rango: count, mostrados: data?.length, hora_actual_utc: new Date().toISOString(), eventos: data });
    }
    if (b.accion === "estadisticas_dia") {
      const horas = Math.min(Math.max(Number(b.horas) || 24, 1), 168);
      const hasta = new Date().toISOString();
      const desde = new Date(Date.now() - horas * 3600e3).toISOString();
      const { data, error } = await sb.rpc("estadisticas_rango_sql", { p_desde: desde, p_hasta: hasta });
      if (error) throw new Error(error.message);
      return json({ horas, ...data });
    }
    if (b.accion === "guardar" && Array.isArray(b.turnos) && b.turnos.length) {
      const { data: c, error } = await sb.from("conversaciones").insert({ titulo: "En vivo: " + String(b.turnos[0].contenido).slice(0, 40) }).select("id").single();
      if (error) throw new Error(error.message);
      await sb.from("mensajes").insert(b.turnos.slice(0, 200).map((x: any) => ({ conversacion_id: c.id, rol: x.rol === "user" ? "user" : "assistant", contenido: String(x.contenido).slice(0, 4000), meta: { origen: "live" } })));
      return json({ ok: true });
    }
    return json({ error: "accion desconocida" }, 400);
  } catch (e) { return json({ error: String((e as Error).message).slice(0, 220) }, 500); }
});
