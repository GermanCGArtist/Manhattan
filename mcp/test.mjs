#!/usr/bin/env node
/**
 * End-to-end stdio JSON-RPC test suite for Manhattan Local MCP Bridge (server.mjs).
 */

import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import readline from "node:readline";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const SERVER_PATH = path.join(__dirname, "server.mjs");

const SAMPLE_RECORD_MD = [
  "# Failure record: Canal Dig (job_7)",
  "",
  "Generated 12-10 22:42 · 1 failed, 2 handed back at least once",
  "",
  "## SUPPLIES (2)",
  "",
  "### canal/0,0 · DONE · 2 tries · near 8, 8",
  "- 12-07 22:44 bot_a DEFERRED [SUPPLIES] The chest at 3460, 64, 1068 has no dirt. · 4 s · at 3248, 69, 1278 · step: Canal - fill water",
  "    10:33:19 4x [Queue] Chest: take up to 512 dirt from at 3460, 64, 1068.",
  "    10:33:20 [Queue] Chest: take up to 512 dirt from at 3460, 64, 1068.",
  "    10:33:21 [SurvivalKit] Session report:",
  "- 12-07 23:10 bot_a DONE · 2 min",
  "",
  "### canal/16,0 · FAILED · 3 tries · near 24, 8",
  "Reason: The chest at 3460, 64, 1068 has no dirt. (max retries 3)",
  "- 12-08 01:00 bot_b FAILED [SUPPLIES] The chest at 100, 64, 200 has no dirt. · 1 h 2 min · at 1, 2, 3 · step: Canal - fill water",
  "    01:00:00 [SurvivalKit] Session report:",
  "",
  "## LEASE_LOST (1)",
  "",
  "### canal/32,0 · DONE · 1 try · near 40, 8",
  "- 12-08 02:00 bot_b EXPIRED [LEASE_LOST] lease expired: bot_b went offline and did not come back in time",
  "",
].join("\n");

function createTempProfile() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "manhattan-mcp-test-"));
  fs.mkdirSync(path.join(dir, "config", "manhattan-projects", "smp_world"), { recursive: true });
  fs.mkdirSync(path.join(dir, "config", "manhattan-jobs"), { recursive: true });
  fs.mkdirSync(path.join(dir, "manhattan-context"), { recursive: true });
  fs.mkdirSync(path.join(dir, "manhattan-telemetry"), { recursive: true });
  fs.mkdirSync(path.join(dir, "manhattan-incidents"), { recursive: true });

  fs.writeFileSync(
    path.join(dir, "manhattan-context", "smp_world_default.txt"),
    "let bed = pos(10, 64, 20)\nlet dump_chest = pos(14, 64, 20)\n",
    "utf8",
  );
  fs.writeFileSync(
    path.join(dir, "config", "manhattan-jobs", "smp_world_project_canal.json"),
    JSON.stringify({
      entries: {
        "t1/0,0": { state: "DONE", tries: 1 },
        "t1/1,0": { state: "FAILED", tries: 3, reason: "water leak" },
      },
    }),
    "utf8",
  );
  fs.writeFileSync(
    path.join(dir, "manhattan-telemetry", "project-canal-1.jsonl"),
    [
      JSON.stringify({ seq: 1, ts: 1000, type: "RUN_START", category: "SYSTEM", message: "Started" }),
      JSON.stringify({ seq: 2, ts: 2000, type: "STUCK", category: "STUCK", pos: [100, 64, -50], message: "edge blocked" }),
      JSON.stringify({ seq: 3, ts: 3000, type: "STUCK", category: "STUCK", pos: [101, 64, -49], message: "edge blocked again" }),
    ].join("\n") + "\n",
    "utf8",
  );
  fs.writeFileSync(
    path.join(dir, "manhattan-incidents", "incident-20261120-230000-000.json"),
    JSON.stringify({
      version: 1,
      world: "smp_world",
      triggerReason: "queue_failed",
      detail: "chunk failed",
      mode: "project",
    }),
    "utf8",
  );
  fs.mkdirSync(path.join(dir, "manhattan-failures"), { recursive: true });
  fs.writeFileSync(path.join(dir, "manhattan-failures", "job_7-20261210-224200.md"), SAMPLE_RECORD_MD, "utf8");
  fs.mkdirSync(path.join(dir, "manhattan-fleet"), { recursive: true });
  fs.writeFileSync(path.join(dir, "manhattan-fleet", "status.json"), JSON.stringify({
    schema: 1,
    writtenAtMs: Date.now(),
    client: { manhattanVersion: "2.36.0", connected: true, mode: "EDITOR_WORKER", editor: true },
    snapshot: {
      jobs: [{ jobId: "job_7", projectName: "Canal Dig", status: "RUNNING", queueIndex: 1, totalChunks: 3,
        doneChunks: 2, failedChunks: 1, failReasons: ["1x no dirt"] }],
      bots: [{ name: "bot_a", online: true, activeJobId: "job_7", x: 1, y: 2, z: 3, health: 20, food: 20 }],
    },
  }), "utf8");
  return dir;
}

/** Stands in for the Manhattan client: answers requests in manhattan-fleet/requests like FleetMirror does. */
function fakeClient(profileDir) {
  const dir = path.join(profileDir, "manhattan-fleet");
  const timer = setInterval(() => {
    const reqDir = path.join(dir, "requests");
    if (!fs.existsSync(reqDir)) return;
    for (const name of fs.readdirSync(reqDir).filter((n) => n.endsWith(".json"))) {
      const req = JSON.parse(fs.readFileSync(path.join(reqDir, name), "utf8"));
      fs.unlinkSync(path.join(reqDir, name));
      const id = name.slice(0, -5);
      fs.mkdirSync(path.join(dir, "responses"), { recursive: true });
      fs.mkdirSync(path.join(dir, "failures"), { recursive: true });
      fs.writeFileSync(path.join(dir, "failures", `${req.jobId}.json`), JSON.stringify({
        schema: 1, receivedAtMs: Date.now(), jobId: req.jobId, projectName: "Canal Dig", generatedAtMs: Date.now(),
        failedChunks: 0, retryingChunks: 1,
        chunks: [{ chunkKey: "canal/48,0", state: "PENDING", tries: 1, category: "UNREACHED", centerX: 56, centerZ: 8,
          attempts: [{ bot: "bot_a", startMs: 1000, endMs: 61000, outcome: "DEFERRED", category: "UNREACHED",
            reason: "could not reach the chunk: stuck 40 blocks away at 1, 2, 3", events: ["10:00:00 a", "10:00:01 a"] }] }],
      }), "utf8");
      fs.writeFileSync(path.join(dir, "responses", `${id}.json`), JSON.stringify({ id, ok: true, message: "asked" }), "utf8");
    }
  }, 100);
  return () => clearInterval(timer);
}

async function run() {
  const profileDir = createTempProfile();
  const child = spawn(process.execPath, [SERVER_PATH], {
    env: { ...process.env, MANHATTAN_PROFILE_DIR: profileDir },
    stdio: ["pipe", "pipe", "inherit"],
  });

  const rl = readline.createInterface({ input: child.stdout });
  const pending = new Map();
  rl.on("line", (line) => {
    const msg = JSON.parse(line);
    const resolve = pending.get(msg.id);
    if (resolve) {
      pending.delete(msg.id);
      resolve(msg);
    }
  });

  let nextId = 1;
  function rpc(method, params) {
    const id = nextId++;
    return new Promise((resolve) => {
      pending.set(id, resolve);
      child.stdin.write(JSON.stringify({ jsonrpc: "2.0", id, method, params }) + "\n");
    });
  }

  async function callTool(name, args = {}) {
    const res = await rpc("tools/call", { name, arguments: args });
    assert.ok(res.result && !res.result.isError, `Tool ${name} failed: ${JSON.stringify(res)}`);
    return JSON.parse(res.result.content[0].text);
  }

  try {
    const init = await rpc("initialize", {});
    assert.equal(init.result.serverInfo.name, "manhattan-mcp");

    const listed = await rpc("tools/list", {});
    assert.ok(listed.result.tools.length >= 10, "expected >= 10 tools");

    const worlds = await callTool("list_worlds");
    assert.deepEqual(worlds.worlds, ["smp_world"]);

    const ctx = await callTool("get_world_context", { world: "smp_world" });
    assert.equal(ctx.contextFiles.length, 1);
    assert.ok(ctx.contextFiles[0].content.includes("dump_chest"));

    const sampleProject = {
      version: 1,
      id: "canal",
      name: "Canal Dig",
      world: "smp_world",
      places: { bed: [10, 64, 20], dumpChest: [14, 64, 20] },
      survival: { treeZoneDiameter: 9, eatFoodBelow: 18, maxDeaths: 3 },
      tasks: [{ id: "t1", kind: "CLEAR_AREA", areaName: "canal_box" }],
    };

    const saved = await callTool("save_project", { project: sampleProject, set_active: true });
    assert.equal(saved.saved, true);

    const projs = await callTool("list_projects", { world: "smp_world" });
    assert.equal(projs.activeId, "canal");
    assert.deepEqual(projs.projects, ["canal"]);

    // Guardrail test: safe_tuning_only allows survival change, blocks coordinate change
    const tuned = structuredClone(sampleProject);
    tuned.survival.eatFoodBelow = 14;
    const tunedRes = await callTool("save_project", { project: tuned, safe_tuning_only: true });
    assert.equal(tunedRes.saved, true);

    const unsafe = structuredClone(tuned);
    unsafe.places.bed = [999, 64, 999];
    const blocked = await callTool("save_project", { project: unsafe, safe_tuning_only: true });
    assert.equal(blocked.saved, false);
    assert.equal(blocked.blockedByGuardrail, true);

    const ledger = await callTool("get_ledger", { world: "smp_world" });
    assert.equal(ledger.ledgers[0].counts.DONE, 1);
    assert.equal(ledger.ledgers[0].counts.FAILED, 1);

    const tel = await callTool("get_telemetry");
    assert.equal(tel.totalEvents, 3);
    assert.equal(tel.hotspots.length, 1);
    assert.equal(tel.hotspots[0].count, 2);

    const incidents = await callTool("list_incidents");
    assert.equal(incidents.incidents.length, 1);

    const latest = await callTool("get_latest_incident");
    assert.equal(latest.found, true);
    assert.equal(latest.incident.triggerReason, "queue_failed");

    // ---- fleet tools
    const status = await callTool("fleet_status");
    assert.equal(status.found, true);
    assert.equal(status.jobs[0].jobId, "job_7");
    assert.equal(status.bots[0].name, "bot_a");

    const records = await callTool("list_failure_records");
    assert.equal(records.records.length, 1);
    assert.equal(records.records[0].format, "markdown");

    const summary = await callTool("failure_summary", { job_id: "job_7" });
    assert.equal(summary.totals.chunks, 3);
    assert.equal(summary.totals.attempts, 4);
    assert.equal(summary.totals.notDoneAttempts, 3);
    const top = summary.signatures[0];
    assert.equal(top.signature, "SUPPLIES | The chest at <pos> has no dirt.", "positions fold into one signature");
    assert.equal(top.attempts, 2);
    assert.equal(top.chunks, 2);
    assert.deepEqual(top.chunkStatesNow, { DONE: 1, FAILED: 1 });
    assert.equal(top.medianDurationMs, 3720000);
    assert.equal(summary.signatures[1].signature,
      "LEASE_LOST | lease expired: <bot> went offline and did not come back in time", "bot names fold");

    const hist = await callTool("get_chunk_history", { job_id: "job_7", chunk: "canal/0,0" });
    assert.equal(hist.attempts.length, 2);
    assert.deepEqual(hist.attempts[0].pos, [3248, 69, 1278]);
    assert.equal(hist.attempts[0].step, "Canal - fill water");
    assert.equal(hist.attempts[0].events[0], "10:33:19-10:33:20 5x [Queue] Chest: take up to 512 dirt from at 3460, 64, 1068.",
      "repeats fold with their count");

    const found = await callTool("search_events", { job_id: "job_7", query: "/no dirt/" });
    assert.equal(found.totalMatches, 2);
    assert.equal(found.distinctLines[0].line, "The chest at <pos> has no dirt.");

    const stop = fakeClient(profileDir);
    try {
      const req = await callTool("request_failure_record", { job_id: "job_9", timeout_s: 10 });
      assert.equal(req.ok, true, JSON.stringify(req));
      assert.equal(req.chunks, 1);
    } finally {
      stop();
    }
    const fromJson = await callTool("failure_summary", { job_id: "job_9" });
    assert.equal(fromJson.source.format, "json");
    assert.equal(fromJson.signatures[0].signature, "UNREACHED | could not reach the chunk: stuck N blocks away at <pos>");
    assert.equal(fromJson.signatures[0].medianDurationMs, 60000);

    console.log("manhattan-mcp test suite: all assertions passed.");
  } finally {
    child.kill();
    fs.rmSync(profileDir, { recursive: true, force: true });
  }
}

run().catch((err) => {
  console.error(err);
  process.exit(1);
});
