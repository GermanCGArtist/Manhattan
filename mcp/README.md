# Manhattan Local MCP Bridge

Zero-dependency Node.js MCP server (`stdio` JSON-RPC 2.0) that connects AI assistants (Antigravity, Claude Code, Cursor, etc.) directly to a local Minecraft/Modrinth profile running **Manhattan**.

## Capabilities

| Tool | Purpose |
|---|---|
| `list_worlds` | Discover worlds with Projects or Capture sheets |
| `get_world_context` | Read Capture (`K`) context sheets and list script tabs |
| `list_projects` / `get_project` | Inspect saved `Project` JSONs and active project |
| `validate_project` | Schema + preflight check against `Project.java` / `ProjectTask.java` |
| `save_project` | Validate & atomically write a `Project` JSON (supports `safe_tuning_only` guardrail) |
| `get_ledger` | Inspect DONE / FAILED / DEFERRED chunk and task state |
| `get_telemetry` | Summarize `manhattan-telemetry/*.jsonl` runs and spatial stuck/death hotspots |
| `list_incidents` / `get_latest_incident` | Inspect `manhattan-incidents/incident-*.json` diagnostic bundles |
| `fleet_status` | The fleet job queue and every bot (job, chunk, step, health, alerts), as the client sees it |
| `request_failure_record` | Ask the running client to fetch a job's failure record from the fleet server |
| `list_failure_records` | Saved failure records: JSON from the client and Markdown from "Copy report" |
| `failure_summary` | A job's failures grouped by signature with counts, bots, steps and typical messages |
| `get_chunk_history` | Every attempt on one chunk, with its messages (repeats folded) |
| `search_events` | Search a job's reasons and bot messages for text or a `/regex/` |

## Fleet diagnostics

The fleet server runs on another machine, so the fleet tools go through the Manhattan client (2.38.0+) on this
PC. It writes `<profile>/manhattan-fleet/`:

- `status.json`: the latest fleet snapshot plus the client's version and connection, every 15 s;
- `failures/<jobId>.json`: each failure record the server sends;
- `requests/` and `responses/`: `request_failure_record` drops a request here and the client answers within 2 s.
  Only read requests exist; fetching failure records needs the client to be a fleet editor.

A typical session in Claude Code, in this repository:

1. `fleet_status` to see which jobs have failures.
2. `request_failure_record` with the job id (or `all: true`).
3. `failure_summary` for the job: the largest signatures are what to fix first.
4. `get_chunk_history` on a signature's example chunk, and `search_events` for a message across the job.

Set `MANHATTAN_FLEET_DIR` to read a `manhattan-fleet` folder somewhere else (another bot's profile, a copy).

## Client Configuration

Point `MANHATTAN_PROFILE_DIR` to your Minecraft or Modrinth profile folder:

```json
{
  "mcpServers": {
    "manhattan": {
      "command": "node",
      "args": ["f:/workflow/Manhattan/mcp/server.mjs"],
      "env": {
        "MANHATTAN_PROFILE_DIR": "C:/Users/<you>/AppData/Roaming/ModrinthApp/profiles/26.1.1 AFK"
      }
    }
  }
}
```

## Self-Test

```bash
node mcp/test.mjs
```
