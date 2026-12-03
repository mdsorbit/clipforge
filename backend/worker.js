const cors = {
  "Access-Control-Allow-Origin": "https://mdsorbit.github.io",
  "Access-Control-Allow-Methods": "POST, OPTIONS, GET",
  "Access-Control-Allow-Headers": "Content-Type",
  "Vary": "Origin"
};

function json(data, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { ...cors, "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store" }
  });
}

export default {
  async fetch(request, env) {
    const origin = request.headers.get("Origin") || "";
    if (origin && origin !== "https://mdsorbit.github.io") {
      return new Response("Origin not allowed", { status: 403 });
    }
    if (request.method === "OPTIONS") return new Response(null, { headers: cors });
    const url = new URL(request.url);
    if (request.method === "GET" && url.pathname === "/health") {
      return json({ ok: true, service: "MDS Moment AI API", mode: "gemini-proxy" });
    }
    if (request.method !== "POST" || url.pathname !== "/gemini") {
      return json({ error: "Not found" }, 404);
    }
    if (!env.GEMINI_API_KEY) return json({ error: "Server Gemini key is not configured." }, 503);
    let payload;
    try { payload = await request.json(); }
    catch { return json({ error: "Expected a JSON request body." }, 400); }
    const model = String(payload.model || "gemini-3.5-flash-lite");
    if (!/^[a-zA-Z0-9.-]{1,80}$/.test(model) || !model.startsWith("gemini-")) {
      return json({ error: "Invalid Gemini model." }, 400);
    }
    if (!payload.contents || !Array.isArray(payload.contents)) {
      return json({ error: "Gemini contents are required." }, 400);
    }
    const endpoint = "https://generativelanguage.googleapis.com/v1beta/models/" +
      encodeURIComponent(model) + ":generateContent?key=" + encodeURIComponent(env.GEMINI_API_KEY);
    try {
      const upstream = await fetch(endpoint, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ contents: payload.contents, generationConfig: payload.generationConfig })
      });
      const body = await upstream.text();
      return new Response(body, {
        status: upstream.status,
        headers: { ...cors, "Content-Type": "application/json; charset=utf-8",
          "Cache-Control": "no-store" }
      });
    } catch {
      return json({ error: "Gemini service is temporarily unreachable." }, 502);
    }
  }
};
