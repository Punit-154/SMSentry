// SMSentry privacy proxy (Cloudflare Worker).
// Recovered on 2026-12-11 from the live deployment (version 10bfa671, deployed 2026-07-31), whose
// source had never been committed. It is esbuild output; edit it here and deploy with `wrangler deploy`.
// Endpoints: GET /privacy, GET /health, GET /whois?domain=, POST /search (Firecrawl RAG),
// POST /web-risk (Google Web Risk), POST /fetch-page. All but /privacy need the X-API-Key header.
var __defProp = Object.defineProperty;
var __name = (target, value) => __defProp(target, "name", { value, configurable: true });

// src/utils/htmlToText.js
function htmlToText(html) {
  let text = html;
  text = text.replace(/<script[\s\S]*?<\/script>/gi, "");
  text = text.replace(/<style[\s\S]*?<\/style>/gi, "");
  text = text.replace(/<nav[\s\S]*?<\/nav>/gi, "");
  text = text.replace(/<footer[\s\S]*?<\/footer>/gi, "");
  text = text.replace(/<header[\s\S]*?<\/header>/gi, "");
  text = text.replace(/<[^>]+>/g, " ");
  text = text.replace(/&nbsp;/g, " ");
  text = text.replace(/&amp;/g, "&");
  text = text.replace(/&lt;/g, "<");
  text = text.replace(/&gt;/g, ">");
  text = text.replace(/&quot;/g, '"');
  text = text.replace(/&#39;/g, "'");
  text = text.replace(/\s+/g, " ");
  text = text.trim();
  return text;
}
__name(htmlToText, "htmlToText");

// src/utils/cache.js
var DEFAULT_TTL = 3600;
async function getCachedResponse(url) {
  const cache = caches.default;
  const cacheKey2 = new Request(url, { method: "GET" });
  const response = await cache.match(cacheKey2);
  if (!response) return null;
  const body = await response.text();
  return { body, status: response.status };
}
__name(getCachedResponse, "getCachedResponse");
async function putCachedResponse(url, body, ttl = DEFAULT_TTL) {
  const cache = caches.default;
  const cacheKey2 = new Request(url, { method: "GET" });
  const response = new Response(body, {
    headers: {
      "Content-Type": "application/json",
      "Cache-Control": `max-age=${ttl}`
    }
  });
  await cache.put(cacheKey2, response);
}
__name(putCachedResponse, "putCachedResponse");

// src/index.js
var CORS_HEADERS = {};
var RATE_LIMIT = 100;
var RATE_WINDOW = 60;
var MAX_REDIRECTS = 3;
var MAX_FETCH_BYTES = 1e6;
var MAX_JSON_BYTES = 4096;
var MAX_FIRECRAWL_CONTEXT_ITEMS = 3;
var MAX_FIRECRAWL_CONTEXT_BYTES = 3e4;
var MAX_FIRECRAWL_ITEM_BYTES = 6e3;
var FIRECRAWL_TIMEOUT_MS = 1e4;
var WEB_RISK_TIMEOUT_MS = 5e3;
var DEFAULT_FIRECRAWL_DAILY_LIMIT = 900;
var DOMAIN = /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+$/;
var SENDER_HEADER = /^[A-Z]{2}-[A-Z0-9]{6}$/;
var LOCALE = /^[a-z]{2}(?:-[A-Z]{2})?$/;
var CONTROL = /[\u0000-\u001f\u007f-\u009f]/;
var API_VERSION = 2;
var PRIVACY_POLICY = `<!doctype html>
<html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>SMSentry Privacy Policy</title>
<main style="max-width:48rem;margin:2rem auto;padding:0 1rem;font:16px/1.5 system-ui">
<h1>SMSentry Privacy Policy</h1><p>Effective 11 December 2026.</p>
<p>SMSentry accesses SMS and MMS data when selected as the default SMS app so it can display, receive, send, and classify messages. The release version performs message classification on the device. SMS content, sender identifiers, one-time passwords, account numbers, and message URLs are not sent to SMSentry servers.</p>
<p>Analysis history, evidence, feedback, and learned sender preferences are stored locally in an encrypted app database. App backup is disabled. Local data remains until the user deletes it, clears app data, or uninstalls SMSentry.</p>
<p>The app may connect to the internet to download an on-device AI model. The download request does not contain SMS content.</p>
<p>When you run Deep Check or Quick check on a message, SMSentry sends only these items to the SMSentry proxy (a Cloudflare Worker): the domain name of a link in the message, the brand name the message mentions, and the business sender ID (for example VD-HDFCBN). The proxy looks up the domain&#39;s public registration record (RDAP) and, when the on-device AI model is used, runs a web search through Firecrawl with those items. Message text, phone numbers, one-time passwords and account numbers are never sent. The proxy does not store these lookups beyond short-lived caching of public registration records.</p>
<p>SMSentry does not sell personal data or share SMS content with the developer, advertisers, analytics providers, or external AI services. A user can deliberately share message text through Android's share interface.</p>
<p>Questions: <a href="https://github.com/Joel01010">project owner</a>.</p>
</main></html>`;
function hasOnlyParams(params, allowed) {
  return [...params.keys()].every((key) => allowed.has(key));
}
__name(hasOnlyParams, "hasOnlyParams");
function hasOnlyKeys(value, allowed) {
  return value && typeof value === "object" && !Array.isArray(value) && Object.keys(value).every((key) => allowed.has(key));
}
__name(hasOnlyKeys, "hasOnlyKeys");
async function readJsonBody(request) {
  const contentType = request.headers.get("content-type")?.split(";", 1)[0].trim().toLowerCase() || "";
  const declaredLength = Number(request.headers.get("content-length") || 0);
  if (contentType !== "application/json" || !Number.isFinite(declaredLength) || declaredLength > MAX_JSON_BYTES) return null;
  const text = await request.text();
  if (!text || new TextEncoder().encode(text).byteLength > MAX_JSON_BYTES) return null;
  try {
    const parsed = JSON.parse(text);
    return parsed && typeof parsed === "object" && !Array.isArray(parsed) ? parsed : null;
  } catch {
    return null;
  }
}
__name(readJsonBody, "readJsonBody");
function parseSearchBody(body) {
  if (!hasOnlyKeys(body, /* @__PURE__ */ new Set([
    "schemaVersion",
    "domain",
    "brand",
    "phone",
    "senderHeader",
    "offerKeywords",
    "locale",
    "confidence"
  ]))) return null;
  if (body.schemaVersion !== 1) return null;
  for (const key of ["domain", "brand", "senderHeader", "locale"]) {
    if (body[key] != null && typeof body[key] !== "string") return null;
  }
  if (body.phone != null) return null;
  if (body.offerKeywords != null && !Array.isArray(body.offerKeywords)) return null;
  if (body.confidence != null && (typeof body.confidence !== "number" || !Number.isFinite(body.confidence) || body.confidence < 0 || body.confidence > 1)) return null;
  const domain = body.domain?.trim().toLowerCase();
  const brand = body.brand?.trim().replace(/\s+/g, " ");
  const senderHeader = body.senderHeader?.trim().toUpperCase();
  const offer = Array.isArray(body.offerKeywords) ? body.offerKeywords.map((value) => typeof value === "string" ? value.trim().replace(/\s+/g, " ") : null) : [];
  const locale = body.locale?.trim();
  const confidence = body.confidence;
  if (domain && !DOMAIN.test(domain)) return null;
  if (brand && (brand.length > 80 || brand.includes("://") || CONTROL.test(brand))) return null;
  if (senderHeader && !SENDER_HEADER.test(senderHeader)) return null;
  if (offer.some((value) => !value || value.length > 32 || value.includes("://") || CONTROL.test(value)) || offer.length > 5) return null;
  if (locale && !LOCALE.test(locale)) return null;
  return domain || brand || senderHeader || offer.length ? { domain, brand, senderHeader, offer, locale, confidence } : null;
}
__name(parseSearchBody, "parseSearchBody");
function buildFirecrawlQuery({ domain, brand, senderHeader, offer }) {
  return [brand, domain, senderHeader, ...offer].filter(Boolean).join(" ");
}
__name(buildFirecrawlQuery, "buildFirecrawlQuery");
function isPublicHttpsUrl(value) {
  return isUrlSafe(value);
}
__name(isPublicHttpsUrl, "isPublicHttpsUrl");
function normalizeFirecrawlContext(payload) {
  const candidates = payload?.success === true && Array.isArray(payload?.data?.web) ? payload.data.web : null;
  if (!candidates) return null;
  const context = [];
  const urls = /* @__PURE__ */ new Set();
  let bytes = 0;
  for (const candidate of candidates) {
    if (!candidate || typeof candidate !== "object" || context.length >= MAX_FIRECRAWL_CONTEXT_ITEMS) continue;
    const url = typeof candidate.url === "string" ? candidate.url : null;
    const text = typeof candidate.markdown === "string" ? candidate.markdown : typeof candidate.description === "string" ? candidate.description : typeof candidate.title === "string" ? candidate.title : null;
    if (!url || !text || !isPublicHttpsUrl(url) || urls.has(url)) continue;
    const normalizedText = text.replace(CONTROL, " ").replace(/\s+/g, " ").trim();
    const itemBytes = new TextEncoder().encode(normalizedText).byteLength;
    if (!normalizedText || itemBytes > MAX_FIRECRAWL_ITEM_BYTES || bytes + itemBytes > MAX_FIRECRAWL_CONTEXT_BYTES) continue;
    urls.add(url);
    bytes += itemBytes;
    context.push({ url, text: normalizedText, relationshipScore: 0.5 });
  }
  return context;
}
__name(normalizeFirecrawlContext, "normalizeFirecrawlContext");
async function fetchFirecrawlContext(query, locale, env) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), FIRECRAWL_TIMEOUT_MS);
  try {
    const response = await fetch("https://api.firecrawl.dev/v2/search", {
      method: "POST",
      headers: { Accept: "application/json", "Content-Type": "application/json", Authorization: `Bearer ${env.FIRECRAWL_API_KEY}` },
      body: JSON.stringify({ query, limit: MAX_FIRECRAWL_CONTEXT_ITEMS, sources: ["web"], country: "IN", timeout: FIRECRAWL_TIMEOUT_MS, ignoreInvalidURLs: true }),
      signal: controller.signal
    });
    if (!response.ok) return null;
    const length = Number(response.headers.get("content-length") || 0);
    if (length > MAX_FIRECRAWL_CONTEXT_BYTES * 2) return null;
    const text = await readBoundedText(response, MAX_FIRECRAWL_CONTEXT_BYTES * 2);
    const payload = JSON.parse(text);
    return normalizeFirecrawlContext(payload);
  } catch {
    return null;
  } finally {
    clearTimeout(timer);
  }
}
__name(fetchFirecrawlContext, "fetchFirecrawlContext");
async function checkGoogleWebRisk(targetUrl, env) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), WEB_RISK_TIMEOUT_MS);
  try {
    const params = new URLSearchParams({
      uri: targetUrl,
      key: env.GOOGLE_WEB_RISK_API_KEY,
      threatTypes: "MALWARE"
    });
    params.append("threatTypes", "SOCIAL_ENGINEERING");
    params.append("threatTypes", "UNWANTED_SOFTWARE");
    const response = await fetch(`https://webrisk.googleapis.com/v1/uris:search?${params}`, {
      headers: { Accept: "application/json" },
      signal: controller.signal
    });
    if (!response.ok) return null;
    const payload = JSON.parse(await readBoundedText(response, MAX_JSON_BYTES));
    const threatTypes = Array.isArray(payload?.threat?.threatTypes) ? payload.threat.threatTypes.filter((type) => typeof type === "string").slice(0, 3) : [];
    return { malicious: threatTypes.length > 0, threatTypes };
  } catch {
    return null;
  } finally {
    clearTimeout(timer);
  }
}
__name(checkGoogleWebRisk, "checkGoogleWebRisk");
var RateLimiter = class {
  static {
    __name(this, "RateLimiter");
  }
  constructor(state) {
    this.state = state;
  }
  async fetch(request) {
    const url = new URL(request.url);
    if (url.pathname === "/firecrawl-daily/consume") {
      const limit = Number(url.searchParams.get("limit"));
      if (!Number.isSafeInteger(limit) || limit < 1) {
        return new Response(null, { status: 500 });
      }
      const entry2 = await this.state.storage.get("entry");
      if (!entry2) {
        await this.state.storage.put("entry", { count: 1 });
        return new Response(null, { status: 204 });
      }
      if (entry2.count >= limit) {
        return new Response(null, { status: 429 });
      }
      entry2.count++;
      await this.state.storage.put("entry", entry2);
      return new Response(null, { status: 204 });
    }
    const now = Math.floor(Date.now() / 1e3);
    const entry = await this.state.storage.get("entry");
    if (!entry || now - entry.start >= RATE_WINDOW) {
      await this.state.storage.put("entry", { start: now, count: 1 });
      return new Response(null, { status: 204 });
    }
    if (entry.count >= RATE_LIMIT) {
      return new Response(null, { status: 429 });
    }
    entry.count++;
    await this.state.storage.put("entry", entry);
    return new Response(null, { status: 204 });
  }
};
async function checkRateLimit(ip, env) {
  if (!env.RATE_LIMITER) return false;
  const id = env.RATE_LIMITER.idFromName(ip);
  const response = await env.RATE_LIMITER.get(id).fetch("https://rate-limit/check");
  return response.ok;
}
__name(checkRateLimit, "checkRateLimit");
function firecrawlDailyLimit(env) {
  const configured = Number(env.FIRECRAWL_DAILY_LIMIT);
  return Number.isSafeInteger(configured) && configured > 0 ? configured : DEFAULT_FIRECRAWL_DAILY_LIMIT;
}
__name(firecrawlDailyLimit, "firecrawlDailyLimit");
async function consumeFirecrawlDailyQuota(env) {
  if (!env.RATE_LIMITER) return false;
  const utcDay = (/* @__PURE__ */ new Date()).toISOString().slice(0, 10);
  const id = env.RATE_LIMITER.idFromName(`firecrawl-daily:${utcDay}`);
  const response = await env.RATE_LIMITER.get(id).fetch(
    `https://rate-limit/firecrawl-daily/consume?limit=${firecrawlDailyLimit(env)}`
  );
  return response.ok;
}
__name(consumeFirecrawlDailyQuota, "consumeFirecrawlDailyQuota");
function validateApiKey(request, env) {
  const apiKey = request.headers.get("X-API-Key");
  if (!env.API_KEY) return { valid: false, misconfigured: true };
  if (!apiKey) return { valid: false, misconfigured: false };
  const encoder = new TextEncoder();
  const a = encoder.encode(apiKey);
  const b = encoder.encode(env.API_KEY);
  if (a.byteLength !== b.byteLength) return { valid: false, misconfigured: false };
  let result = 0;
  for (let i = 0; i < a.byteLength; i++) {
    result |= a[i] ^ b[i];
  }
  return { valid: result === 0, misconfigured: false };
}
__name(validateApiKey, "validateApiKey");
function isUrlSafe(targetUrl) {
  try {
    const parsed = new URL(targetUrl);
    if (parsed.protocol !== "https:" || parsed.search || parsed.hash) return false;
    const hostname = parsed.hostname.toLowerCase();
    if (parsed.username || parsed.password) return false;
    if (parsed.port && parsed.port !== "443") return false;
    if (hostname === "localhost" || hostname === "127.0.0.1" || hostname === "::1" || hostname === "0.0.0.0" || hostname === "[::1]") {
      return false;
    }
    if (hostname.startsWith("[") || hostname.includes(":")) {
      return false;
    }
    if (/^\d+$/.test(hostname)) {
      return false;
    }
    if (/^0\d/.test(hostname) || /\.0\d/.test(hostname)) {
      return false;
    }
    const ipMatch = hostname.match(/^(\d+)\.(\d+)\.(\d+)\.(\d+)$/);
    if (ipMatch) {
      const [, a, b] = ipMatch.map(Number);
      if (a === 10) return false;
      if (a === 172 && b >= 16 && b <= 31) return false;
      if (a === 192 && b === 168) return false;
      if (a === 169 && b === 254) return false;
      if (a === 100 && b >= 64 && b <= 127) return false;
      if (a >= 224) return false;
      if (a === 127) return false;
      if (a === 0) return false;
    }
    if (hostname === "metadata.google.internal" || hostname === "metadata.google.com" || hostname === "instance-data") {
      return false;
    }
    return true;
  } catch {
    return false;
  }
}
__name(isUrlSafe, "isUrlSafe");
var RDAP_BOOTSTRAP_URL = "https://data.iana.org/rdap/dns.json";
var RDAP_HEADERS = { Accept: "application/rdap+json", "User-Agent": "SMSentry-proxy/2 (+https://github.com/Joel01010)" };
async function rdapBaseFor(domain) {
  // Bootstrap file maps TLDs to registry RDAP base URLs; Cloudflare caches it for a day.
  const resp = await fetch(RDAP_BOOTSTRAP_URL, { headers: RDAP_HEADERS, cf: { cacheTtl: 86400, cacheEverything: true } });
  if (!resp.ok) return null;
  const services = (await resp.json())?.services;
  if (!Array.isArray(services)) return null;
  const tld = domain.split(".").pop();
  for (const [tlds, urls] of services) {
    if (Array.isArray(tlds) && tlds.includes(tld)) {
      const base = urls.find((u) => u.startsWith("https://")) || urls[0];
      return base ? (base.endsWith("/") ? base : base + "/") : null;
    }
  }
  return null;
}
__name(rdapBaseFor, "rdapBaseFor");
async function cacheKey(route, value) {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value));
  const hash = [...new Uint8Array(digest)].map((byte) => byte.toString(16).padStart(2, "0")).join("");
  return `https://cache.internal/${route}/${hash}`;
}
__name(cacheKey, "cacheKey");
async function readBoundedText(response, maxBytes = MAX_FETCH_BYTES) {
  const length = Number(response.headers.get("content-length") || 0);
  if (length > maxBytes) throw new Error("Upstream body is too large");
  const reader = response.body?.getReader();
  if (!reader) return "";
  const chunks = [];
  let received = 0;
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      received += value.byteLength;
      if (received > maxBytes) throw new Error("Upstream body is too large");
      chunks.push(value);
    }
  } finally {
    reader.cancel().catch(() => {
    });
  }
  const bytes = new Uint8Array(received);
  let offset = 0;
  for (const chunk of chunks) {
    bytes.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return new TextDecoder().decode(bytes);
}
__name(readBoundedText, "readBoundedText");
async function fetchPageSafely(targetUrl) {
  let current = targetUrl;
  for (let hop = 0; hop <= MAX_REDIRECTS; hop++) {
    if (!isUrlSafe(current)) throw new Error("Blocked unsafe redirect target");
    const response = await fetch(current, { redirect: "manual" });
    if ([301, 302, 303, 307, 308].includes(response.status)) {
      const location = response.headers.get("location");
      if (!location || hop === MAX_REDIRECTS) throw new Error("Redirect limit reached");
      current = new URL(location, current).toString();
      continue;
    }
    if (!response.ok) throw new Error(`Upstream returned ${response.status}`);
    const contentType = response.headers.get("content-type")?.toLowerCase() || "";
    if (!contentType.startsWith("text/html") && !contentType.startsWith("text/plain")) {
      throw new Error("Unsupported upstream content type");
    }
    return readBoundedText(response);
  }
  throw new Error("Redirect limit reached");
}
__name(fetchPageSafely, "fetchPageSafely");
var index_default = {
  async fetch(request, env, ctx) {
    const url = new URL(request.url);
    const clientIP = request.headers.get("CF-Connecting-IP") || "unknown";
    const expectedMethod = ["/search", "/fetch-page", "/web-risk"].includes(url.pathname) ? "POST" : "GET";
    if (request.method !== expectedMethod) {
      return new Response(JSON.stringify({ error: "Method not allowed" }), {
        status: 405,
        headers: {
          ...CORS_HEADERS,
          "Content-Type": "application/json",
          "Cache-Control": "no-store",
          "Allow": expectedMethod
        }
      });
    }
    if (url.pathname === "/privacy") {
      if ([...url.searchParams].length) {
        return new Response("Unexpected query parameter", { status: 400 });
      }
      return new Response(PRIVACY_POLICY, {
        headers: {
          "Content-Type": "text/html; charset=utf-8",
          "Cache-Control": "public, max-age=3600",
          "X-Content-Type-Options": "nosniff"
        }
      });
    }
    const authResult = validateApiKey(request, env);
    if (authResult.misconfigured) {
      return new Response(JSON.stringify({ error: "Server misconfiguration" }), {
        status: 500,
        headers: { ...CORS_HEADERS, "Content-Type": "application/json" }
      });
    }
    if (!authResult.valid) {
      return new Response(JSON.stringify({ error: "Unauthorized" }), {
        status: 401,
        headers: { ...CORS_HEADERS, "Content-Type": "application/json" }
      });
    }
    if (!await checkRateLimit(clientIP, env)) {
      return new Response(JSON.stringify({ error: "Rate limit exceeded" }), {
        status: 429,
        headers: { ...CORS_HEADERS, "Content-Type": "application/json" }
      });
    }
    try {
      if (url.pathname === "/health") {
        if ([...url.searchParams].length) {
          return new Response(JSON.stringify({ error: "Unexpected query parameter" }), {
            status: 400,
            headers: { ...CORS_HEADERS, "Content-Type": "application/json" }
          });
        }
        return new Response(JSON.stringify({ status: "ok", apiVersion: API_VERSION }), {
          status: 200,
          headers: { ...CORS_HEADERS, "Content-Type": "application/json" }
        });
      }
      if (url.pathname === "/whois") {
        if (!hasOnlyParams(url.searchParams, /* @__PURE__ */ new Set(["domain"])) || url.searchParams.getAll("domain").length !== 1) {
          return new Response(JSON.stringify({ error: "Invalid query parameters" }), {
            status: 400,
            headers: { ...CORS_HEADERS, "Content-Type": "application/json" }
          });
        }
        const domain = url.searchParams.get("domain");
        if (!domain) {
          return new Response(JSON.stringify({ error: "Missing domain parameter" }), {
            status: 400,
            headers: { ...CORS_HEADERS, "Content-Type": "application/json" }
          });
        }
        const normalizedDomain = domain.trim().toLowerCase();
        if (!DOMAIN.test(normalizedDomain)) {
          return new Response(JSON.stringify({ error: "Invalid domain" }), {
            status: 422,
            headers: { ...CORS_HEADERS, "Content-Type": "application/json" }
          });
        }
        const cacheKeyValue = await cacheKey("whois", normalizedDomain);
        const cached = await getCachedResponse(cacheKeyValue);
        if (cached) {
          return new Response(cached.body, {
            status: 200,
            headers: { ...CORS_HEADERS, "Content-Type": "application/json", "X-Cache": "HIT" }
          });
        }
        // Ask the TLD's own registry, found via IANA's RDAP bootstrap (NIXI for .in/.bank.in/.co.in,
        // Verisign for .com/.net, CentralNic for .xyz ...). Verisign alone only covered .com/.net and
        // rejected most Indian scam domains; the rdap.org relay answers 403 to Cloudflare Workers.
        const rdapBase = await rdapBaseFor(normalizedDomain);
        if (!rdapBase) {
          const result = JSON.stringify({ creationDate: null, registrar: null, found: false, reason: "no_rdap_for_tld" });
          return new Response(result, {
            status: 200,
            headers: { ...CORS_HEADERS, "Content-Type": "application/json" }
          });
        }
        const rdapUrl = `${rdapBase}domain/${encodeURIComponent(normalizedDomain)}`;
        const resp = await fetch(rdapUrl, { redirect: "follow", headers: RDAP_HEADERS });
        if (resp.status === 404) {
          const result = JSON.stringify({ creationDate: null, registrar: null, found: false });
          await putCachedResponse(cacheKeyValue, result);
          return new Response(result, {
            status: 200,
            headers: { ...CORS_HEADERS, "Content-Type": "application/json", "X-Cache": "MISS" }
          });
        }
        if (!resp.ok) {
          return new Response(JSON.stringify({ error: "Upstream RDAP request failed", upstreamStatus: resp.status, upstream: new URL(resp.url).hostname }), {
            status: 502,
            headers: { ...CORS_HEADERS, "Content-Type": "application/json" }
          });
        }
        const data = await resp.json();
        const creationDate = data.events?.find((e) => e.eventAction === "registration")?.eventDate || null;
        const registrarEntity = data.entities?.find((e) => e.roles?.includes("registrar"));
        const registrar = registrarEntity?.vcardArray?.[1]?.find((v) => v[0] === "fn")?.[3] || null;
        const result = JSON.stringify({ creationDate, registrar, found: true });
        await putCachedResponse(cacheKeyValue, result);
        return new Response(result, {
          status: 200,
          headers: { ...CORS_HEADERS, "Content-Type": "application/json", "X-Cache": "MISS" }
        });
      }
      if (url.pathname === "/search") {
        const body = parseSearchBody(await readJsonBody(request));
        if ([...url.searchParams].length || !body) {
          return new Response(JSON.stringify({ error: { code: "invalid_query", message: "Use normalized entity fields only." } }), {
            status: 400,
            headers: { ...CORS_HEADERS, "Content-Type": "application/json", "Cache-Control": "no-store" }
          });
        }
        if (env.FIRECRAWL_TRANSIENT_RAG_ENABLED !== "true" || !env.FIRECRAWL_API_KEY) {
          return new Response(JSON.stringify({ error: { code: "provider_unavailable", message: "Web search is not configured." } }), {
            status: 503,
            headers: { ...CORS_HEADERS, "Content-Type": "application/json", "Cache-Control": "no-store" }
          });
        }
        if (!await consumeFirecrawlDailyQuota(env)) {
          return new Response(JSON.stringify({ error: { code: "firecrawl_daily_quota_exhausted", message: "Web search daily quota is exhausted." } }), {
            status: 429,
            headers: { ...CORS_HEADERS, "Content-Type": "application/json", "Cache-Control": "no-store" }
          });
        }
        const context = await fetchFirecrawlContext(buildFirecrawlQuery(body), body.locale, env);
        if (context === null) {
          return new Response(JSON.stringify({ error: { code: "provider_unavailable", message: "Web search is unavailable." } }), {
            status: 503,
            headers: { ...CORS_HEADERS, "Content-Type": "application/json", "Cache-Control": "no-store" }
          });
        }
        return new Response(JSON.stringify({ schemaVersion: 1, retention: "TRANSIENT", provider: "firecrawl", context }), {
          status: 200,
          headers: { ...CORS_HEADERS, "Content-Type": "application/json", "Cache-Control": "no-store" }
        });
      }
      if (url.pathname === "/web-risk") {
        const body = await readJsonBody(request);
        if ([...url.searchParams].length || !hasOnlyKeys(body, /* @__PURE__ */ new Set(["url"])) || typeof body.url !== "string" || !isUrlSafe(body.url)) {
          return new Response(JSON.stringify({ error: { code: "invalid_url", message: "Use a normalized public HTTPS URL." } }), {
            status: 400,
            headers: { ...CORS_HEADERS, "Content-Type": "application/json", "Cache-Control": "no-store" }
          });
        }
        if (env.GOOGLE_WEB_RISK_ENABLED !== "true" || !env.GOOGLE_WEB_RISK_API_KEY) {
          return new Response(JSON.stringify({ error: { code: "provider_unavailable", message: "Web Risk is not configured." } }), {
            status: 503,
            headers: { ...CORS_HEADERS, "Content-Type": "application/json", "Cache-Control": "no-store" }
          });
        }
        const result = await checkGoogleWebRisk(body.url, env);
        if (result === null) {
          return new Response(JSON.stringify({ error: { code: "provider_unavailable", message: "Web Risk is unavailable." } }), {
            status: 503,
            headers: { ...CORS_HEADERS, "Content-Type": "application/json", "Cache-Control": "no-store" }
          });
        }
        return new Response(JSON.stringify(result), {
          status: 200,
          headers: { ...CORS_HEADERS, "Content-Type": "application/json", "Cache-Control": "no-store" }
        });
      }
      if (url.pathname === "/fetch-page") {
        const body = await readJsonBody(request);
        if ([...url.searchParams].length || !hasOnlyKeys(body, /* @__PURE__ */ new Set(["url"])) || typeof body.url !== "string") {
          return new Response(JSON.stringify({ error: "Invalid request body" }), {
            status: 400,
            headers: { ...CORS_HEADERS, "Content-Type": "application/json", "Cache-Control": "no-store" }
          });
        }
        const targetUrl = body.url;
        if (!targetUrl) {
          return new Response(JSON.stringify({ error: "Missing url parameter" }), {
            status: 400,
            headers: { ...CORS_HEADERS, "Content-Type": "application/json", "Cache-Control": "no-store" }
          });
        }
        if (!isUrlSafe(targetUrl)) {
          return new Response(JSON.stringify({ error: "Blocked: URL targets a private or internal address" }), {
            status: 403,
            headers: { ...CORS_HEADERS, "Content-Type": "application/json", "Cache-Control": "no-store" }
          });
        }
        const cacheKeyValue = await cacheKey("fetch-page", targetUrl);
        const cached = await getCachedResponse(cacheKeyValue);
        if (cached) {
          return new Response(cached.body, {
            status: 200,
            headers: {
              ...CORS_HEADERS,
              "Content-Type": "text/plain",
              "Cache-Control": "no-store",
              "X-Cache": "HIT"
            }
          });
        }
        const html = await fetchPageSafely(targetUrl);
        const text = htmlToText(html).slice(0, 5e4);
        await putCachedResponse(cacheKeyValue, text);
        return new Response(text, {
          status: 200,
          headers: {
            ...CORS_HEADERS,
            "Content-Type": "text/plain",
            "Cache-Control": "no-store",
            "X-Cache": "MISS"
          }
        });
      }
      return new Response(JSON.stringify({ error: "Not found" }), {
        status: 404,
        headers: { ...CORS_HEADERS, "Content-Type": "application/json" }
      });
    } catch (err) {
      return new Response(JSON.stringify({ error: "Internal server error" }), {
        status: 500,
        headers: { ...CORS_HEADERS, "Content-Type": "application/json", "Cache-Control": "no-store" }
      });
    }
  }
};
export {
  RateLimiter,
  index_default as default
};
