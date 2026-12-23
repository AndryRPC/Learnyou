const env = (k: string) => Deno.env.get(k) ?? "";
const cut = (s: unknown, n = 400) => String(s ?? "").slice(0, n);
const json = (o: unknown, s = 200) => new Response(JSON.stringify(o), { status: s, headers: { "Content-Type": "application/json" } });

function safeEq(a: string, b: string): boolean {
  if (!a || !b || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

const BASE = `Eres los oídos de una persona. Escucha este audio como lo haría un humano atento y cuéntaselo en español, claro, objetivo y con detalle:
1) Qué está pasando: escena y lugar probable (marca incertidumbre si no es claro).
2) Quién habla y qué dicen, textual si se entiende (usa [inaudible] si no); tono y emoción estimada.
3) Sonidos que no son voz (puertas, aplausos, sirenas, animales, silbidos, objetos, tráfico) y cuándo ocurren.
4) Si hay música o alguien cantando, silbando o tarareando:
   - Describe lo que SÍ oyes (ritmo, instrumentos claros, idioma, letra legible).
   - Apóyate en las mediciones acústicas locales si fueron provistas (notas, frecuencias Hz, acordes, progresión, BPM) — son mediciones reales del audio sin amplificar.
   - NO inventes títulos, artistas ni géneros. Si no tienes evidencia clara, di explícitamente "no identificable" o "probable (baja certeza)". Nunca des la razón a una suposición del usuario sin evidencia audible.
5) Lo importante o accionable: tareas, citas, preguntas, peligros.
Omite los puntos que no apliquen. Si el usuario hizo una pregunta concreta, respóndela primero indicando tu nivel de certeza (confirmado / probable / dudoso).`;

function formatearAnalisisMusical(am: any): string {
  if (!am || typeof am !== "object") return "";
  const partes: string[] = [];
  if (am.nota_dominante) {
    const hz = Number.isFinite(Number(am.frecuencia_hz)) ? `${Number(am.frecuencia_hz).toFixed(1)} Hz` : "";
    const cents = Number.isFinite(Number(am.desviacion_cents)) ? ` (${Number(am.desviacion_cents) >= 0 ? "+" : ""}${Math.round(Number(am.desviacion_cents))} cents)` : "";
    partes.push(`Nota dominante: ${am.nota_dominante}${hz ? " " + hz : ""}${cents}`);
  }
  if (Array.isArray(am.notas_principales) && am.notas_principales.length) {
    partes.push(`Notas frecuentes: ${am.notas_principales.slice(0, 8).map((x: unknown) => cut(x, 20)).join(", ")}`);
  }
  if (am.acorde_dominante) partes.push(`Acorde dominante: ${cut(am.acorde_dominante, 24)}`);
  if (Array.isArray(am.progresion) && am.progresion.length) {
    partes.push(`Progresión detectada: ${am.progresion.slice(0, 12).map((x: unknown) => cut(x, 20)).join(" → ")}`);
  }
  if (Number.isFinite(Number(am.bpm)) && Number(am.bpm) > 0) partes.push(`Tempo estimado: ${Math.round(Number(am.bpm))} BPM`);
  if (Number.isFinite(Number(am.rms_db))) partes.push(`Energía RMS: ${Number(am.rms_db).toFixed(1)} dB`);
  if (am.tonalidad_estimada) partes.push(`Tonalidad estimada: ${cut(am.tonalidad_estimada, 30)}`);
  return partes.length ? `\n\n[MEDICIONES ACÚSTICAS LOCALES — audio crudo sin AGC]\n${partes.join("\n")}` : "";
}

async function gemini(texto: string, audio: { mime: string; b64: string } | null, web: boolean) {
  const key = env("GEMINI_API_KEY") || env("GOOGLE_API_KEY");
  if (!key) throw new Error("falta GEMINI_API_KEY");
  const pref = env("GEMINI_AUDIO_MODEL");
  const modelos = [...new Set([pref, "gemini-helium", "gemini-3.5-flash-lite", "gemini-3.1-flash-lite"].filter(Boolean))];
  const fallos: string[] = [];
  for (const m of modelos) {
    for (const buscar of web ? [true, false] : [false]) {
      const parts: any[] = [{ text: texto }];
      if (audio) parts.push({ inline_data: { mime_type: audio.mime, data: audio.b64 } });
      const body: any = { contents: [{ role: "user", parts }] };
      if (buscar) body.tools = [{ google_search: {} }];
      try {
        const r = await fetch(`https://generativelanguage.googleapis.com/v1beta/models/${m}:generateContent`, {
          method: "POST",
          headers: { "Content-Type": "application/json", "x-goog-api-key": key },
          body: JSON.stringify(body),
          signal: AbortSignal.timeout(45000),
        });
        const tx = await r.text();
        if (!r.ok) { fallos.push(`${m}${buscar ? "+web" : ""} ${r.status}: ${cut(tx, 250)}`); continue; }
        const j = JSON.parse(tx);
        const resp = (j.candidates?.[0]?.content?.parts ?? []).map((p: any) => p.text ?? "").join("").trim();
        if (resp) return { respuesta: resp, proveedor: `gemini/${m}${buscar ? " + búsqueda web" : ""}` };
        fallos.push(`${m} sin texto`);
      } catch (e) { fallos.push(`${m}: ${cut((e as Error).message, 80)}`); }
    }
  }
  throw new Error(fallos.join(" | "));
}

Deno.serve(async (req) => {
  const t = env("LEARNYOU_TOKEN");
  if (!t) return json({ error: "falta LEARNYOU_TOKEN" }, 500);
  if (!safeEq(req.headers.get("x-token") ?? "", t)) return json({ error: "no autorizado" }, 401);
  try {
    const b = await req.json();
    const pregunta = String(b.pregunta || "").slice(0, 1000);
    const bloqueMusica = formatearAnalisisMusical(b.analisis_musical);

    if (b.sintetizar) {
      const partes: string[] = Array.isArray(b.partes) ? b.partes.map((x: unknown) => cut(x, 6000)) : [];
      if (!partes.length) return json({ error: "faltan partes" }, 400);
      const cuerpo = partes.map((p, i) => `--- Parte ${i + 1} (≈${i * 30}–${(i + 1) * 30} s) ---\n${p}`).join("\n\n");
      const texto = `Estos son los análisis consecutivos (cada parte ≈ 30 s) de un mismo audio continuo. Intégralos en un solo informe cronológico en español: escena general, qué se dijo (textual), sonidos y música (notas, acordes, tempo y canción/artista SOLO si hay certeza; si no, di "no identificable"), emociones estimadas y lo accionable. Evita repeticiones y no inventes. ${pregunta ? "Pregunta del usuario: " + pregunta : ""}${bloqueMusica}\n\n${cuerpo}`;
      return json({ ...(await gemini(texto, null, false)), herramientas: ["escuchar_audio"] });
    }

    if (!b.audio_b64) return json({ error: "falta audio_b64" }, 400);
    const parte = parseInt(String(b.parte)) || 0;
    const web = b.buscar === true || /canci[oó]n|song|letra|melod[ií]|t[ií]tulo|artista/i.test(pregunta);
    let texto = pregunta ? `${BASE}\n\nPregunta del usuario: ${pregunta}` : `${BASE}\n\nEl usuario no hizo pregunta: describe todo lo que oyes.`;
    texto += bloqueMusica;
    if (parte > 0) texto += `\n\nEsta es la parte ${parte} (≈ 30 s) de un audio continuo más largo: describe solo lo que ocurre en esta parte, con marcas de tiempo aproximadas dentro de ella.`;
    return json({ ...(await gemini(texto, { mime: String(b.mime || "audio/wav"), b64: b.audio_b64 }, web)), herramientas: ["escuchar_audio"] });
  } catch (e) { return json({ error: (e as Error).message }, 502); }
});
