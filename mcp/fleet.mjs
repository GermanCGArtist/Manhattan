/**
 * Fleet tools for the Manhattan MCP bridge.
 *
 * The fleet server usually runs on another machine, so these tools read what the local Manhattan client mirrors
 * into <profile>/manhattan-fleet/ (see FleetMirror.java):
 *   status.json              latest fleet snapshot (jobs, bots) + this client's version and connection
 *   failures/<jobId>.json    each failure record the server sent, as JSON
 *   requests/<id>.json       written here to ask the client for something (failures, failures_all, status)
 *   responses/<id>.json      the client's answer
 * They also read the Markdown failure records the Fleet panel saves under <profile>/manhattan-failures/*.md, so
 * records saved by older Manhattan versions work too.
 *
 * The aim is small, grouped answers: a 780 KB failure record becomes a few KB of signatures with counts.
 */

import fs from "node:fs";
import path from "node:path";

// ------------------------------------------------------------------ paths

export function fleetDir(profileDir) {
  const override = (process.env.MANHATTAN_FLEET_DIR || "").trim();
  return override ? path.resolve(override) : path.join(profileDir, "manhattan-fleet");
}

function failuresMdDir(profileDir) {
  return path.join(profileDir, "manhattan-failures");
}

function readJson(file) {
  try {
    return JSON.parse(fs.readFileSync(file, "utf8"));
  } catch {
    return null;
  }
}

function listFiles(dir, predicate) {
  if (!fs.existsSync(dir)) return [];
  return fs.readdirSync(dir, { withFileTypes: true })
    .filter((d) => d.isFile() && predicate(d.name))
    .map((d) => {
      const full = path.join(dir, d.name);
      const st = fs.statSync(full);
      return { name: d.name, path: full, mtimeMs: st.mtimeMs, size: st.size };
    })
    .sort((a, b) => b.mtimeMs - a.mtimeMs);
}

// ------------------------------------------------------------------ text normalisation

const POS_RE = /BlockPos\{x=-?\d+, y=-?\d+, z=-?\d+\}|-?\d+(?:[.,]\d+)?,\s*-?\d+(?:[.,]\d+)?,\s*-?\d+(?:[.,]\d+)?|\(-?\d+(?:[.,]\d+)? -?\d+(?:[.,]\d+)? -?\d+(?:[.,]\d+)?\)/g;

/** A sentence with its positions and numbers taken out, so the same problem reads the same everywhere. */
export function normalizeText(s) {
  if (!s) return "";
  return String(s)
    .replace(POS_RE, "<pos>")
    .replace(/\[<pos>(?:, <pos>)*(?:, \.\.\.|\.\.\.)?\]?/g, "[<pos>...]")
    .replace(/\b\d+(?:[.,]\d+)?\b/g, "N")
    .replace(/\s+/g, " ")
    .trim();
}

/** "10:33:19 4x [Queue] Base trip ..." -> { time, count, text }. */
export function splitEvent(line) {
  const m = /^\s*(\d\d:\d\d:\d\d)?\s*(?:(\d+)x\s+)?(.*)$/.exec(line || "");
  return { time: m?.[1] || null, count: m?.[2] ? Number(m[2]) : 1, text: (m?.[3] || "").trim() };
}

function eventKey(line) {
  const t = normalizeText(splitEvent(line).text);
  return t.length > 160 ? t.slice(0, 157) + "..." : t;
}

// ------------------------------------------------------------------ Markdown failure record parser

function parseDuration(s) {
  let ms = 0;
  let m;
  if ((m = /^(\d+) s$/.exec(s))) ms = Number(m[1]) * 1000;
  else if ((m = /^(\d+) min$/.exec(s))) ms = Number(m[1]) * 60000;
  else if ((m = /^(\d+) h (\d+) min$/.exec(s))) ms = Number(m[1]) * 3600000 + Number(m[2]) * 60000;
  else return null;
  return ms;
}

/** One "- 12-07 22:44 manhat_03 DEFERRED [EMERGENCY] 100 left · 4 s · at 3248, 69, 1278 · step: ..." line. */
export function parseAttemptLine(line) {
  const m = /^- (\S+ \S+|\?) (\S+) (\S+)(?: \[([A-Z_]+)\])?(.*)$/.exec(line);
  if (!m) return null;
  const a = { when: m[1] === "?" ? null : m[1], bot: m[2], outcome: m[3], category: m[4] || "", reason: "",
    durationMs: null, pos: null, dimension: null, step: "", events: [] };
  const parts = m[5].replace(/^ /, "").split(" · ");
  let first = true;
  for (const raw of parts) {
    const p = raw.trim();
    let mm;
    if (p.startsWith("step: ")) a.step = p.slice(6);
    else if ((mm = /^at (-?\d+), (-?\d+), (-?\d+)(?: \((.+)\))?$/.exec(p))) {
      a.pos = [Number(mm[1]), Number(mm[2]), Number(mm[3])];
      if (mm[4]) a.dimension = mm[4];
    } else if (parseDuration(p) !== null) a.durationMs = parseDuration(p);
    else if (first) a.reason = p;
    else a.reason += " · " + p;
    first = false;
  }
  return a;
}

/** Every "# Failure record" in a Markdown text (the Fleet panel's export; a file may hold several). */
export function parseFailureMarkdown(text) {
  const logs = [];
  let log = null;
  let category = "";
  let chunk = null;
  let attempt = null;
  for (const line of String(text).split(/\r?\n/)) {
    let m;
    if ((m = /^# Failure record: (.*) \(([^()]+)\)\s*$/.exec(line))) {
      log = { jobId: m[2], projectName: m[1], generated: null, failedChunks: 0, retryingChunks: 0, chunks: [] };
      logs.push(log);
      category = "";
      chunk = null;
      attempt = null;
      continue;
    }
    if (!log) continue;
    if ((m = /^Generated (\S+ \S+) · (\d+) failed, (\d+) handed back/.exec(line))) {
      log.generated = m[1];
      log.failedChunks = Number(m[2]);
      log.retryingChunks = Number(m[3]);
    } else if ((m = /^## ([A-Z_]+) \(\d+\)/.exec(line))) {
      category = m[1];
      chunk = null;
      attempt = null;
    } else if ((m = /^### (.+?) · (\S+) · (\d+) tr(?:y|ies) · near (-?\d+), (-?\d+)/.exec(line))) {
      chunk = { chunkKey: m[1], state: m[2], tries: Number(m[3]), category, reason: "",
        centerX: Number(m[4]), centerZ: Number(m[5]), attempts: [] };
      log.chunks.push(chunk);
      attempt = null;
    } else if (chunk && line.startsWith("Reason: ")) {
      chunk.reason = line.slice(8);
    } else if (chunk && line.startsWith("- ")) {
      attempt = parseAttemptLine(line);
      if (attempt) chunk.attempts.push(attempt);
    } else if (attempt && /^ {4}\S/.test(line)) {
      attempt.events.push(line.slice(4));
    }
  }
  return logs;
}

/** A JSON failure record (FleetMirror) in the same shape as a parsed Markdown one. */
function fromJsonLog(o) {
  return {
    jobId: o.jobId,
    projectName: o.projectName || "",
    generated: o.generatedAtMs ? new Date(o.generatedAtMs).toISOString() : null,
    failedChunks: o.failedChunks || 0,
    retryingChunks: o.retryingChunks || 0,
    chunks: (o.chunks || []).map((c) => ({
      chunkKey: c.chunkKey,
      state: c.state,
      tries: c.tries,
      category: c.category || "OTHER",
      reason: c.reason || "",
      centerX: c.centerX,
      centerZ: c.centerZ,
      attempts: (c.attempts || []).map((a) => ({
        when: a.endMs ? new Date(a.endMs).toISOString() : null,
        bot: a.bot || "?",
        outcome: a.outcome || "",
        category: a.category || "",
        reason: a.reason || "",
        durationMs: a.startMs > 0 && a.endMs >= a.startMs ? a.endMs - a.startMs : null,
        pos: Array.isArray(a.pos) && a.pos.length === 3 ? a.pos : null,
        dimension: a.dimension || null,
        step: a.step || "",
        events: a.events || [],
      })),
    })),
  };
}

// ------------------------------------------------------------------ finding records

/** Every failure record on disk: JSON from the mirror, then Markdown exports, newest first. */
export function listRecords(profileDir) {
  const out = [];
  for (const f of listFiles(path.join(fleetDir(profileDir), "failures"), (n) => n.endsWith(".json"))) {
    const o = readJson(f.path);
    if (!o || !o.jobId) continue;
    out.push({ jobId: o.jobId, projectName: o.projectName || "", format: "json", file: f.path,
      savedAtMs: o.receivedAtMs || f.mtimeMs, sizeBytes: f.size,
      failedChunks: o.failedChunks || 0, retryingChunks: o.retryingChunks || 0 });
  }
  for (const f of listFiles(failuresMdDir(profileDir), (n) => n.endsWith(".md"))) {
    let logs = [];
    try {
      logs = parseFailureMarkdown(fs.readFileSync(f.path, "utf8"));
    } catch {
      continue;
    }
    for (const l of logs) {
      out.push({ jobId: l.jobId, projectName: l.projectName, format: "markdown", file: f.path,
        savedAtMs: f.mtimeMs, sizeBytes: f.size, failedChunks: l.failedChunks, retryingChunks: l.retryingChunks });
    }
  }
  return out.sort((a, b) => b.savedAtMs - a.savedAtMs);
}

/** The newest record of a job, from a given file, or the newest of all when jobId is empty. */
export function loadRecord(profileDir, jobId, file) {
  if (file) {
    const full = path.resolve(file);
    if (!fs.existsSync(full)) throw new Error(`No such file: ${full}`);
    const text = fs.readFileSync(full, "utf8");
    const logs = full.endsWith(".json") ? [fromJsonLog(JSON.parse(text))] : parseFailureMarkdown(text);
    const log = jobId ? logs.find((l) => l.jobId === jobId) : logs[0];
    if (!log) throw new Error(`No failure record${jobId ? ` for ${jobId}` : ""} in ${full}`);
    return { log, source: { file: full, format: full.endsWith(".json") ? "json" : "markdown" } };
  }
  const records = listRecords(profileDir).filter((r) => !jobId || r.jobId === jobId);
  if (records.length === 0) {
    throw new Error(`No failure record${jobId ? ` for ${jobId}` : ""} found. Call request_failure_record first `
      + `(needs the game running as an editor), or save one with "Copy report" in the Fleet panel.`);
  }
  const r = records[0];
  return loadRecord(profileDir, r.jobId, r.file);
}

// ------------------------------------------------------------------ analysis

function attemptsOf(log) {
  const out = [];
  for (const c of log.chunks) for (const a of c.attempts) out.push({ chunk: c, a });
  return out;
}

/** The bot names of a record, longest first, so a signature can say <bot> instead of each name. */
function botNames(log) {
  const names = new Set();
  for (const c of log.chunks) for (const a of c.attempts) if (a.bot && a.bot !== "?") names.add(a.bot);
  return [...names].sort((x, y) => y.length - x.length);
}

function escapeRe(s) {
  return s.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

export function signatureOf(a, chunk, bots = []) {
  const cat = a.category || chunk?.category || "OTHER";
  let text = a.reason || chunk?.reason || "(no reason)";
  for (const b of bots) text = text.replace(new RegExp(`\\b${escapeRe(b)}\\b`, "g"), "<bot>");
  const reason = normalizeText(text);
  return `${cat} | ${reason || "(no reason)"}`;
}

function inc(map, key, n = 1) {
  map.set(key, (map.get(key) || 0) + n);
}

function topEntries(map, n) {
  return [...map.entries()].sort((x, y) => y[1] - x[1]).slice(0, n);
}

/** Failures grouped by signature (category + reason with numbers taken out), largest first. */
export function summarize(log, { limit = 15, eventsPerSignature = 6, includeDone = false } = {}) {
  const all = attemptsOf(log);
  const failing = all.filter(({ a }) => includeDone || a.outcome !== "DONE");
  // lines that show up in most attempts say nothing about any one failure
  const eventSpread = new Map();
  for (const { a } of failing) for (const k of new Set(a.events.map(eventKey))) inc(eventSpread, k);
  const common = new Set([...eventSpread.entries()]
    .filter(([, n]) => failing.length >= 10 && n > failing.length * 0.4).map(([k]) => k));

  const bots0 = botNames(log);
  const groups = new Map();
  for (const { chunk, a } of failing) {
    const sig = signatureOf(a, chunk, bots0);
    let g = groups.get(sig);
    if (!g) {
      g = { signature: sig, category: sig.split(" | ")[0], attempts: 0, chunks: new Set(), bots: new Map(),
        outcomes: new Map(), steps: new Map(), events: new Map(), durations: [], first: null, last: null,
        example: null, chunkStates: new Map() };
      groups.set(sig, g);
    }
    g.attempts++;
    if (!g.chunks.has(chunk.chunkKey)) inc(g.chunkStates, chunk.state);
    g.chunks.add(chunk.chunkKey);
    inc(g.bots, a.bot);
    inc(g.outcomes, a.outcome);
    if (a.step) inc(g.steps, normalizeText(a.step));
    if (a.durationMs != null) g.durations.push(a.durationMs);
    if (a.when && (!g.first || a.when < g.first)) g.first = a.when;
    if (a.when && (!g.last || a.when > g.last)) {
      g.last = a.when;
    }
    if (!g.example || (a.events.length > 0 && g.example.a.events.length === 0)) g.example = { chunk, a };
    for (const k of new Set(a.events.map(eventKey))) if (k && !common.has(k)) inc(g.events, k);
  }

  const bots = new Map();
  for (const { a } of failing) inc(bots, a.bot);
  const cats = new Map();
  for (const c of log.chunks) inc(cats, c.category || "OTHER");
  const states = new Map();
  for (const c of log.chunks) inc(states, c.state);

  const sorted = [...groups.values()].sort((x, y) => y.attempts - x.attempts);
  const median = (xs) => {
    if (xs.length === 0) return null;
    const s = [...xs].sort((p, q) => p - q);
    return s[Math.floor(s.length / 2)];
  };
  return {
    jobId: log.jobId,
    projectName: log.projectName,
    generated: log.generated,
    totals: {
      chunks: log.chunks.length,
      chunkStatesNow: Object.fromEntries(states),
      failedChunks: log.failedChunks,
      handedBackChunks: log.retryingChunks,
      attempts: all.length,
      notDoneAttempts: all.filter(({ a }) => a.outcome !== "DONE").length,
      signatures: groups.size,
      attemptsByBot: Object.fromEntries(topEntries(bots, 50)),
      chunksByCategory: Object.fromEntries(topEntries(cats, 50)),
    },
    commonEventsLeftOut: [...common].slice(0, 10),
    signatures: sorted.slice(0, limit).map((g) => ({
      signature: g.signature,
      category: g.category,
      attempts: g.attempts,
      chunks: g.chunks.size,
      chunkStatesNow: Object.fromEntries(g.chunkStates),
      outcomes: Object.fromEntries(g.outcomes),
      bots: Object.fromEntries(topEntries(g.bots, 10)),
      steps: topEntries(g.steps, 3).map(([s, n]) => `${n}x ${s}`),
      medianDurationMs: median(g.durations),
      firstSeen: g.first,
      lastSeen: g.last,
      typicalEvents: topEntries(g.events, eventsPerSignature).map(([line, n]) => ({ line, attempts: n })),
      example: g.example && {
        chunk: g.example.chunk.chunkKey,
        when: g.example.a.when,
        bot: g.example.a.bot,
        reason: g.example.a.reason,
        pos: g.example.a.pos,
      },
    })),
    moreSignatures: Math.max(0, sorted.length - limit),
  };
}

/** Folds runs of the same event (by text without numbers) into one line with a count. */
export function foldEvents(events) {
  const out = [];
  for (const line of events) {
    const { time, count, text } = splitEvent(line);
    const key = normalizeText(text);
    const last = out[out.length - 1];
    if (last && last.key === key) {
      last.count += count;
      last.lastTime = time || last.lastTime;
    } else {
      out.push({ key, firstTime: time, lastTime: time, count, text });
    }
  }
  return out.map((e) => `${e.firstTime || ""}${e.lastTime && e.lastTime !== e.firstTime ? "-" + e.lastTime : ""} `
    + `${e.count > 1 ? e.count + "x " : ""}${e.text}`.trim());
}

// ------------------------------------------------------------------ tools

function profile(args, resolveProfileDir) {
  return resolveProfileDir(args);
}

export function makeFleetTools(resolveProfileDir) {
  const toolFleetStatus = (args) => {
    const profileDir = profile(args, resolveProfileDir);
    const file = path.join(fleetDir(profileDir), "status.json");
    const st = readJson(file);
    if (!st) {
      return { found: false, file, hint: "No status.json yet. It is written by Manhattan 2.36+ every 15 s while the game runs." };
    }
    const ageS = Math.round((Date.now() - (st.writtenAtMs || 0)) / 1000);
    const snap = st.snapshot || {};
    const jobs = (snap.jobs || []).slice().sort((a, b) => (a.queueIndex || 0) - (b.queueIndex || 0));
    return {
      found: true,
      ageSeconds: ageS,
      stale: ageS > 60 ? "status.json is over a minute old: the game is probably closed or stuck." : undefined,
      client: st.client,
      jobs: jobs.map((j) => ({
        queue: j.queueIndex, jobId: j.jobId, project: j.projectName, status: j.status,
        done: j.doneChunks, total: j.totalChunks, failed: j.failedChunks, pending: j.pendingChunks,
        claimed: j.claimedChunks, workers: j.activeWorkers, statusReason: j.statusReason || undefined,
        waiting: j.waitingReason || undefined, failReasons: (j.failReasons || []).slice(0, 5),
      })),
      bots: (snap.bots || []).map((b) => ({
        name: b.name, online: b.online, mode: b.mode, job: b.activeJobId || undefined,
        chunk: b.activeChunkKey || undefined, phase: b.phase || undefined, step: b.step || undefined,
        pos: [b.x, b.y, b.z], dimension: b.dimension, health: b.health, food: b.food, freeSlots: b.freeSlots,
        inDanger: b.inDanger || undefined, held: b.held || undefined, alert: b.alertSummary || undefined,
        idleReason: b.idleReason || undefined, pinnedJob: b.pinnedJobId || undefined,
      })),
    };
  };

  const toolListRecords = (args) => {
    const profileDir = profile(args, resolveProfileDir);
    return {
      records: listRecords(profileDir).slice(0, Math.max(1, Math.min(100, Number(args?.limit) || 30)))
        .map((r) => ({ ...r, savedAt: new Date(r.savedAtMs).toISOString(), savedAtMs: undefined })),
    };
  };

  const toolFailureSummary = (args) => {
    const profileDir = profile(args, resolveProfileDir);
    const { log, source } = loadRecord(profileDir, args?.job_id, args?.file);
    return {
      source,
      ...summarize(log, {
        limit: Math.max(1, Math.min(60, Number(args?.limit) || 15)),
        eventsPerSignature: Math.max(0, Math.min(20, Number(args?.events_per_signature) || 6)),
      }),
      next: "get_chunk_history(job_id, chunk) on a signature's example chunk shows all its attempts and messages.",
    };
  };

  const toolChunkHistory = (args) => {
    if (!args?.chunk) throw new Error("chunk is required (for example \"b2_los2_tunnel_fill/3225,1271\").");
    const profileDir = profile(args, resolveProfileDir);
    const { log, source } = loadRecord(profileDir, args?.job_id, args?.file);
    const c = log.chunks.find((x) => x.chunkKey === args.chunk)
      || log.chunks.find((x) => x.chunkKey.endsWith(args.chunk));
    if (!c) {
      const near = log.chunks.filter((x) => x.chunkKey.includes(String(args.chunk).split("/").pop())).slice(0, 5);
      throw new Error(`No chunk ${args.chunk} in ${log.jobId}.${near.length ? " Close: " + near.map((x) => x.chunkKey).join(", ") : ""}`);
    }
    const raw = args?.raw_events === true;
    const bots = botNames(log);
    return {
      source,
      jobId: log.jobId,
      chunk: c.chunkKey,
      stateNow: c.state,
      tries: c.tries,
      category: c.category,
      reason: c.reason || undefined,
      center: [c.centerX, c.centerZ],
      attempts: c.attempts.map((a) => ({
        when: a.when, bot: a.bot, outcome: a.outcome, category: a.category || undefined,
        signature: a.outcome === "DONE" ? undefined : signatureOf(a, c, bots),
        reason: a.reason || undefined, durationMs: a.durationMs, pos: a.pos, dimension: a.dimension || undefined,
        step: a.step || undefined, events: raw ? a.events : foldEvents(a.events),
      })),
    };
  };

  const toolSearchEvents = (args) => {
    if (!args?.query) throw new Error("query is required (text or /regex/).");
    const profileDir = profile(args, resolveProfileDir);
    const { log, source } = loadRecord(profileDir, args?.job_id, args?.file);
    let test;
    const q = String(args.query);
    const rm = /^\/(.+)\/([a-z]*)$/.exec(q);
    if (rm) {
      const re = new RegExp(rm[1], rm[2].includes("i") ? rm[2] : rm[2] + "i");
      test = (s) => re.test(s);
    } else {
      const needle = q.toLowerCase();
      test = (s) => s.toLowerCase().includes(needle);
    }
    const limit = Math.max(1, Math.min(300, Number(args?.limit) || 50));
    const hits = [];
    const byLine = new Map();
    let total = 0;
    for (const { chunk, a } of attemptsOf(log)) {
      if (args?.bot && a.bot !== args.bot) continue;
      const fields = [a.reason, a.step, ...a.events];
      for (const line of fields) {
        if (!line || !test(line)) continue;
        total++;
        inc(byLine, eventKey(line));
        if (hits.length < limit) {
          hits.push({ chunk: chunk.chunkKey, when: a.when, bot: a.bot, outcome: a.outcome, line });
        }
      }
    }
    return {
      source,
      jobId: log.jobId,
      query: q,
      totalMatches: total,
      distinctLines: topEntries(byLine, 20).map(([line, n]) => ({ line, matches: n })),
      matches: hits,
    };
  };

  const toolRequestRecord = async (args) => {
    const profileDir = profile(args, resolveProfileDir);
    const dir = fleetDir(profileDir);
    const all = args?.all === true;
    const jobId = args?.job_id;
    if (!all && !jobId) throw new Error("Give job_id, or all: true.");
    const id = `mcp-${Date.now()}-${Math.floor(Math.random() * 1e6)}`;
    const reqFile = path.join(dir, "requests", `${id}.json`);
    fs.mkdirSync(path.dirname(reqFile), { recursive: true });
    const askedAt = Date.now();
    const tmp = reqFile + ".tmp";
    fs.writeFileSync(tmp, JSON.stringify(all ? { action: "failures_all" } : { action: "failures", jobId }), "utf8");
    fs.renameSync(tmp, reqFile);

    const timeoutMs = Math.max(2, Math.min(120, Number(args?.timeout_s) || 30)) * 1000;
    const respFile = path.join(dir, "responses", `${id}.json`);
    const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
    let response = null;
    while (Date.now() - askedAt < timeoutMs) {
      response = readJson(respFile);
      if (response) break;
      await sleep(250);
    }
    if (!response) {
      try { fs.unlinkSync(reqFile); } catch { /* the client took it after all */ }
      return { ok: false, message: "The client did not answer. Is Minecraft running with Manhattan 2.36+ and this profile?" };
    }
    try { fs.unlinkSync(respFile); } catch { /* fine */ }
    if (!response.ok || all) return { ok: response.ok, message: response.message };
    const recFile = path.join(dir, "failures", `${jobId.replace(/[^A-Za-z0-9_.-]/g, "_")}.json`);
    while (Date.now() - askedAt < timeoutMs) {
      const rec = readJson(recFile);
      if (rec && (rec.receivedAtMs || 0) >= askedAt - 1000) {
        return { ok: true, message: response.message, file: recFile, failedChunks: rec.failedChunks,
          handedBackChunks: rec.retryingChunks, chunks: (rec.chunks || []).length,
          next: "failure_summary(job_id) groups it." };
      }
      await sleep(250);
    }
    return { ok: false, message: `${response.message} The record did not arrive within ${timeoutMs / 1000} s.` };
  };

  const P = { profile_dir: { type: "string", description: "Optional override for MANHATTAN_PROFILE_DIR" } };
  const REC = {
    ...P,
    job_id: { type: "string", description: "Fleet job id, e.g. job_204. Defaults to the newest record." },
    file: { type: "string", description: "Optional: a specific failure record file (.json or .md)." },
  };
  return [
    {
      name: "fleet_status",
      description: "Live fleet status as the local Manhattan client sees it: job queue with progress, failure counts and why jobs wait; each bot's job, chunk, step, health and alerts.",
      inputSchema: { type: "object", properties: { ...P } },
      handler: toolFleetStatus,
    },
    {
      name: "request_failure_record",
      description: "Ask the running Manhattan client (must be a fleet editor) to fetch a job's failure record from the fleet server; waits until it is saved. Then use failure_summary.",
      inputSchema: {
        type: "object",
        properties: {
          ...P,
          job_id: { type: "string" },
          all: { type: "boolean", description: "Fetch the records of every job in the queue." },
          timeout_s: { type: "integer", description: "Seconds to wait (default 30)." },
        },
      },
      handler: toolRequestRecord,
    },
    {
      name: "list_failure_records",
      description: "List saved fleet failure records (JSON from the client mirror and Markdown exports), newest first.",
      inputSchema: { type: "object", properties: { ...P, limit: { type: "integer" } } },
      handler: toolListRecords,
    },
    {
      name: "failure_summary",
      description: "A job's failures grouped by signature (category + reason with numbers removed): counts, chunks, bots, steps, first/last seen, typical bot messages and an example chunk. Start here when looking for what to fix.",
      inputSchema: {
        type: "object",
        properties: {
          ...REC,
          limit: { type: "integer", description: "Max signatures (default 15)." },
          events_per_signature: { type: "integer", description: "Typical messages per signature (default 6)." },
        },
      },
      handler: toolFailureSummary,
    },
    {
      name: "get_chunk_history",
      description: "Every attempt on one chunk of a job: bot, time, outcome, reason, position, step and its messages (repeats folded).",
      inputSchema: {
        type: "object",
        required: ["chunk"],
        properties: {
          ...REC,
          chunk: { type: "string", description: "Chunk key, e.g. b2_los2_tunnel_fill/3225,1271" },
          raw_events: { type: "boolean", description: "Messages exactly as recorded, not folded." },
        },
      },
      handler: toolChunkHistory,
    },
    {
      name: "search_events",
      description: "Search a job's failure record (reasons, steps, bot messages) for text or a /regex/; returns distinct matching lines with counts and the first matches.",
      inputSchema: {
        type: "object",
        required: ["query"],
        properties: {
          ...REC,
          query: { type: "string" },
          bot: { type: "string", description: "Only this bot's attempts." },
          limit: { type: "integer", description: "Max matches listed (default 50)." },
        },
      },
      handler: toolSearchEvents,
    },
  ];
}
