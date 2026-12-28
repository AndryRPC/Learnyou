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
const cut = (s: unknown, n: number) => String(s ?? "").replace(/\s+/g, " ").slice(0, n);
const media = (a: number[]) => a.length ? a.reduce((x, y) => x + y, 0) / a.length : NaN;
const mediana = (a: number[]) => { if (!a.length) return NaN; const s = [...a].sort((x, y) => x - y); const m = Math.floor(s.length / 2); return s.length % 2 ? s[m] : (s[m - 1] + s[m]) / 2; };
const dec = (x: number, d = 1) => Number.isNaN(x) ? "s/d" : x.toFixed(d).replace(".", ",");
const pc = (x: number) => Number.isNaN(x) ? "s/d" : `${dec(x * 100)} %`;
const frec = (k: number, n: number) => n ? `${k} de ${n} (${dec(100 * k / n)} %)` : `0 de 0`;

function safeEq(a: string, b: string): boolean {
  if (!a || !b || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

const norm = (t: string) => t.toLowerCase().normalize("NFD").replace(/[\u0300-\u036f]/g, "").replace(/[^a-z0-9\s]/g, " ").replace(/\s+/g, " ").trim();
function wer(ref: string, hip: string): number {
  const r = norm(ref).split(" ").filter(Boolean), h = norm(hip).split(" ").filter(Boolean);
  if (!r.length) return h.length ? 1 : 0;
  let prev = Array.from({ length: h.length + 1 }, (_, j) => j);
  for (let i = 1; i <= r.length; i++) {
    const cur = [i];
    for (let j = 1; j <= h.length; j++) cur[j] = Math.min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (r[i - 1] === h[j - 1] ? 0 : 1));
    prev = cur;
  }
  return Math.min(1, prev[h.length] / r.length);
}
const ALUCINA = /suscribe|gracias por (ver|vernos|su atencion)|subtitulos|amara|^gracias$|hasta la proxima|nos vemos en el proximo|no olvides|dale like/;
const esAlucinacion = (t: string) => ALUCINA.test(norm(t));

function grupo(titulo: string, filas: any[], clave: (m: any) => string, orden: string[]) {
  const g: Record<string, number[]> = {};
  for (const m of filas) {
    if (typeof m.wer_local_ref !== "number" || !Number.isFinite(m.wer_local_ref)) continue;
    (g[clave(m)] ??= []).push(m.wer_local_ref);
  }
  const l = orden.filter((k) => g[k]?.length).map((k) => `  ${k}: ${g[k].length} turnos | error medio ${pc(media(g[k]))} | con error > 30 %: ${frec(g[k].filter((x) => x > 0.3).length, g[k].length)}`);
  return l.length ? `${titulo}\n${l.join("\n")}` : "";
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
  const { data: ms, error } = await sb.from("lab_muestras")
    .select("id,hablante,dur_s,rms_db,texto_local,texto_ref,motor_ref,wer_local_ref,estado,percepcion,error")
    .order("id", { ascending: false }).limit(1500);
  if (error) return json({ error: error.message }, 500);
  const todas = ms ?? [];
  const proc = todas.filter((m) => m.estado === "procesada");
  const procVoz = proc.filter((m) => m.hablante !== "ambiente");
  const procAmb = proc.filter((m) => m.hablante === "ambiente");

  const L: string[] = ["== LABORATORIO: voz local vs online, sonidos y cuotas =="];
  L.push(`Muestras totales: ${todas.length} | comparadas: ${proc.length} (${procVoz.length} voz, ${procAmb.length} ambiente) | pendientes: ${todas.filter((m) => m.estado === "pendiente").length} | con error: ${todas.filter((m) => m.estado === "error").length}`);

  const { data: cuotas } = await sb.from("cuota_modelos").select("modelo,llamadas_hoy,dia,bloqueado_hasta,ultimo_error").order("modelo");
  if (cuotas?.length) {
    L.push("\nCuotas / estado de modelos:");
    const ahora = Date.now();
    for (const c of cuotas) {
      const blq = c.bloqueado_hasta && Date.parse(c.bloqueado_hasta) > ahora
        ? `BLOQUEADO hasta ${new Date(Date.parse(c.bloqueado_hasta) - 4 * 3600e3).toISOString().slice(11, 16)} (UTC-4)`
        : "activo";
      L.push(`  ${c.modelo}: ${blq} | hoy (${c.dia}): ${c.llamadas_hoy} llamadas`);
    }
  }

  if (!proc.length) {
    L.push("\nAún no hay turnos comparados. Activa el muestreo, deja la escucha andando y vuelve en unos minutos.");
    return json({ texto: L.join("\n") });
  }

  const ids = proc.map((m) => m.id);
  const { data: rs } = await sb.from("lab_resultados").select("muestra_id,motor,texto,ms,wer_vs_ref,error").in("muestra_id", ids.slice(0, 600)).limit(4000);
  const porMuestra = new Map<number, any[]>();
  for (const r of rs ?? []) {
    if (!porMuestra.has(r.muestra_id)) porMuestra.set(r.muestra_id, []);
    porMuestra.get(r.muestra_id)!.push(r);
  }

  const fiables: any[] = [];
  let nAluc = 0, nDesacuerdo = 0, nPocos = 0;
  for (const m of procVoz) {
    const textos = (porMuestra.get(m.id) ?? []).filter((r) => r.texto && norm(r.texto)).map((r) => r.texto as string);
    const ref = String(m.texto_ref ?? "");
    if (esAlucinacion(ref)) { nAluc++; continue; }
    if (textos.length < 2 || norm(ref).split(" ").filter(Boolean).length < 2) { nPocos++; continue; }
    let mejor = 1;
    for (let i = 0; i < textos.length; i++) for (let j = i + 1; j < textos.length; j++) mejor = Math.min(mejor, wer(textos[i], textos[j]));
    if (mejor > 0.5) { nDesacuerdo++; continue; }
    fiables.push(m);
  }

  L.push(`\n-- VOZ (excluye ${procAmb.length} clips de ambiente) --`);
  L.push(`Referencia online fiable: ${frec(fiables.length, procVoz.length)}`);
  L.push(`  descartados: ${nAluc} frase inventada, ${nDesacuerdo} desacuerdo entre motores, ${nPocos} < 2 motores con texto o < 2 palabras`);

  if (fiables.length) {
    const w = fiables.map((m) => m.wer_local_ref as number);
    const bins = [[0, 0.1, "0 a 10 %"], [0.1, 0.3, "10 a 30 %"], [0.3, 0.6, "30 a 60 %"], [0.6, 1.01, "60 a 100 %"]] as const;
    L.push(`\nError del local (WER) en voz, ${fiables.length} turnos:`);
    L.push(`  medio ${pc(media(w))} | mediano ${pc(mediana(w))}`);
    for (const [a, b, n] of bins) L.push(`    error de ${n}: ${frec(w.filter((x) => x >= a && x < b).length, w.length)}`);
    L.push(`  El local no escribió nada y online sí: ${frec(fiables.filter((m) => !(m.texto_local ?? "").trim()).length, fiables.length)}`);

    L.push(...[
      grupo("\nPor hablante:", fiables, (m) => m.hablante || "?", ["yo", "otro", "sin_huella"]),
      grupo("\nPor duración del turno:", fiables, (m) => m.dur_s < 2 ? "menos de 2 s" : m.dur_s < 6 ? "2 a 6 s" : m.dur_s < 15 ? "6 a 15 s" : "más de 15 s", ["menos de 2 s", "2 a 6 s", "6 a 15 s", "más de 15 s"]),
      grupo("\nPor nivel de señal (voz lejana = más bajo):", fiables.filter((m) => m.rms_db !== null), (m) => m.rms_db < -38 ? "muy bajo (< -38 dB)" : m.rms_db < -30 ? "medio (-38 a -30 dB)" : "fuerte (> -30 dB)", ["muy bajo (< -38 dB)", "medio (-38 a -30 dB)", "fuerte (> -30 dB)"]),
    ].filter(Boolean));
  } else {
    L.push("\nTodavía no hay turnos de voz con referencia fiable para medir al local.");
  }

  L.push(`\n-- SONIDOS / AMBIENTE (${procAmb.length} clips) --`);
  const conPercep = procAmb.filter((m) => m.percepcion?.gemini && Array.isArray(m.percepcion.gemini.sonidos));
  const conteoSonidos: Record<string, number> = {};
  let conMusica = 0;
  for (const m of conPercep) {
    for (const s of m.percepcion.gemini.sonidos) {
      const k = cut(s, 40).toLowerCase().trim();
      if (k) conteoSonidos[k] = (conteoSonidos[k] ?? 0) + 1;
    }
    if (String(m.percepcion.gemini.musica ?? "").trim().length > 2) conMusica++;
  }
  L.push(`Con percepción Gemini: ${frec(conPercep.length, procAmb.length)} | con música reportada: ${conMusica}`);
  const topS = Object.entries(conteoSonidos).sort((a, b) => b[1] - a[1]).slice(0, 8).map(([k, v]) => `${k} (${v})`);
  if (topS.length) L.push(`  Top sonidos: ${topS.join(", ")}`);
  const nvOk = procAmb.filter((m) => m.percepcion?.nvidia && !m.percepcion.nvidia.error).length;
  const nvErr = procAmb.filter((m) => m.percepcion?.nvidia?.error).length;
  L.push(`  NVIDIA Omni en ambiente: ${nvOk} válidas, ${nvErr} con error/ilegibles`);

  const idsF = new Set(fiables.map((m) => m.id));
  const motores: Record<string, any[]> = {};
  for (const m of proc) for (const r of porMuestra.get(m.id) ?? []) (motores[r.motor] ??= []).push({ ...r, fiable: idsF.has(m.id) });
  L.push("\nMotores online:");
  for (const [motor, f] of Object.entries(motores)) {
    const ok = f.filter((r) => !r.error);
    const e429 = f.filter((r) => r.error && String(r.error).includes("429")).length;
    const vacios = ok.filter((r) => !norm(r.texto ?? "")).length;
    const aluc = ok.filter((r) => r.texto && esAlucinacion(r.texto)).length;
    const wr = ok.filter((r) => r.fiable && r.wer_vs_ref !== null).map((r) => r.wer_vs_ref as number);
    L.push(`  ${motor}: ok ${frec(ok.length, f.length)} | 429: ${e429} | vacíos ${vacios} | inventadas ${aluc} | ${Math.round(mediana(ok.map((r) => r.ms)))} ms | WER vs consenso ${pc(media(wr))}`);
  }

  if (fiables.length) {
    L.push("\nCinco peores casos fiables de voz (local -> referencia):");
    for (const m of [...fiables].sort((a, b) => b.wer_local_ref - a.wer_local_ref).slice(0, 5)) {
      L.push(`  [${pc(m.wer_local_ref)}] ${cut(m.texto_local, 80) || "(vacío)"}\n     -> ${cut(m.texto_ref, 80)}`);
    }
    const med = media(fiables.map((m) => m.wer_local_ref as number));
    L.push("\nLectura rápida:");
    L.push(med > 0.4 ? "  El local falla mucho en voz: conviene re-transcribir en la nube los turnos dudosos o probar canary-180m-flash con audios de oro."
      : med > 0.2 ? "  El local es aceptable pero mejorable: mira en qué grupo se concentra el error."
      : "  El local se parece mucho a los modelos grandes en voz.");
  }
  L.push("Nota: el consenso online no es la verdad absoluta; construye audios de oro etiquetados a mano para medir cambios reales.");
  return json({ texto: L.join("\n") });
});