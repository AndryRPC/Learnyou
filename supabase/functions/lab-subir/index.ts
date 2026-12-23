import { createClient } from "npm:@supabase/supabase-js@2.49.4";

const env = (k: string) => Deno.env.get(k) ?? "";
const serviceKey = env("SUPABASE_SERVICE_ROLE_KEY") || (() => {
  try { return JSON.parse(env("SUPABASE_SECRET_KEYS"))["default"] ?? ""; } catch { return ""; }
})();
const sb = createClient(env("SUPABASE_URL"), serviceKey);
const json = (o: unknown, s = 200) => new Response(JSON.stringify(o), { status: s, headers: { "Content-Type": "application/json" } });
const num = (x: unknown) => { const n = Number(x); return Number.isFinite(n) ? n : null; };
const limpio = (s: string | null) => String(s ?? "").replace(/[^A-Za-z0-9_.-]/g, "").slice(0, 80);
const deco = (s: string | null) => { try { return decodeURIComponent(String(s ?? "").replace(/\+/g, " ")); } catch { return ""; } };
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

function safeEq(a: string, b: string): boolean {
  if (!a || !b || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

Deno.serve(async (req) => {
  if (req.method !== "POST") return json({ error: "Método no permitido" }, 405);
  const esperado = env("Clave") || env("CLAVE");
  if (!esperado || !safeEq(req.headers.get("x-mi-token") ?? "", esperado)) return json({ error: "No autorizado" }, 401);
  try {
    let archivo = "", bytes: Uint8Array, hablante = "", dur: number | null = null, dec: number | null = null, rtf: number | null = null, texto = "", eventoUuid: string | null = null;
    if ((req.headers.get("content-type") ?? "").includes("audio/wav")) {
      const h = (k: string) => req.headers.get(k);
      archivo = limpio(h("x-archivo")); bytes = new Uint8Array(await req.arrayBuffer());
      hablante = String(h("x-hablante") ?? ""); dur = num(h("x-dur")); dec = num(h("x-decode")); rtf = num(h("x-rtf")); texto = deco(h("x-texto"));
      const rawUuid = String(h("x-evento-id") ?? "").trim();
      if (UUID_RE.test(rawUuid)) eventoUuid = rawUuid.toLowerCase();
    } else {
      const b = await req.json();
      archivo = limpio(String(b.archivo ?? ""));
      if (typeof b.audio_b64 !== "string") return json({ error: "faltan datos" }, 400);
      bytes = Uint8Array.from(atob(b.audio_b64), (c) => c.charCodeAt(0));
      hablante = String(b.hablante ?? ""); dur = num(b.dur_s); dec = num(b.decode_ms); rtf = num(b.rtf); texto = String(b.texto_local ?? "");
      const rawUuid = String(b.evento_uuid ?? "").trim();
      if (UUID_RE.test(rawUuid)) eventoUuid = rawUuid.toLowerCase();
    }
    if (!archivo || !bytes.length) return json({ error: "faltan datos" }, 400);
    if (bytes.length > 2_000_000) return json({ error: "audio demasiado grande" }, 413);
    const { error: e1 } = await sb.storage.from("lab-audio").upload(archivo, bytes, { contentType: "audio/wav", upsert: true });
    if (e1) return json({ error: e1.message }, 500);
    const row: Record<string, unknown> = {
      archivo, ruta: archivo, hablante: hablante.slice(0, 20), dur_s: dur, decode_ms: dec, rtf,
      texto_local: texto.slice(0, 4000), estado: "pendiente", intentos: 0,
    };
    if (eventoUuid) row.evento_uuid = eventoUuid;
    const { error: e2 } = await sb.from("lab_muestras").upsert(row, { onConflict: "archivo" });
    if (e2) return json({ error: e2.message }, 500);
    return json({ ok: true });
  } catch (e) { return json({ error: (e as Error).message }, 500); }
});
