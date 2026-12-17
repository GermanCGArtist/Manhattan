//! Autonomous Fleet v5 & Suite worker over Minecraft 26.3 (protocol 777).

use crate::inventory::{decode_login_entity_id, Inventory, SlotChoice};
use crate::movement::{self, is_standable, look_at, Stepper};
use crate::protocol::{
    encode_move_pos_rot, encode_player_action, encode_player_input, encode_set_carried_item,
    encode_swap_to_hotbar, encode_use_item, encode_use_item_on, Direction, PlayerActionKind, Pose,
    CB_BLOCK_UPDATE, CB_CHUNK_BATCH_FINISHED, CB_CONTAINER_SET_CONTENT, CB_CONTAINER_SET_SLOT,
    CB_CUSTOM_PAYLOAD, CB_DISCONNECT, CB_FORGET_LEVEL_CHUNK, CB_KEEP_ALIVE,
    CB_LEVEL_CHUNK_WITH_LIGHT, CB_LOGIN, CB_PING, CB_PLAYER_POSITION, CB_REMOVE_MOB_EFFECT,
    CB_RESPAWN, CB_SECTION_BLOCKS_UPDATE, CB_SET_HEALTH, CB_SET_HELD_SLOT,
    CB_SET_PLAYER_INVENTORY, CB_UPDATE_MOB_EFFECT, PROTOCOL, SB_ACCEPT_TELEPORTATION,
    SB_CHUNK_BATCH_RECEIVED, SB_CLIENT_COMMAND, SB_CLIENT_TICK_END, SB_CONTAINER_CLICK,
    SB_CUSTOM_PAYLOAD, SB_KEEP_ALIVE, SB_MOVE_PLAYER_POS_ROT, SB_PLAYER_ACTION, SB_PLAYER_INPUT,
    SB_PLAYER_LOADED, SB_PONG, SB_PUNCH, SB_SET_CARRIED_ITEM, SB_USE_ITEM, SB_USE_ITEM_ON,
};
use crate::registry;
use crate::wire::{
    encode_packet, num, read_bytes, read_f32, read_i16, read_i32, read_packet, read_u64, read_u8,
    string, text, var, Wire,
};
use crate::world::World;
use anyhow::{bail, ensure, Context, Result};
use manhattan_core::fleet::{
    chunk_report_msg, claim_work_msg, heartbeat_msg, hello_msg, phase_ack_msg, PacketReassembler,
    WelcomeBody, WorkGrant, CHANNEL, MSG_WELCOME, PACKET_CHUNK,
};
use manhattan_core::project::{resolve_section_work, Project};
use manhattan_core::protection::Protection;
use manhattan_core::work::{Action, Assignment, Box3, Lock, World as WorkWorld};
use serde::Deserialize;
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet, VecDeque};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::net::TcpStream;
use tokio::sync::mpsc;
use tokio::time::Instant;

pub const SUITE_CHANNEL: &str = "manhattan:suite";

// Match Java UUID.nameUUIDFromBytes for offline profiles.
pub fn offline_id(name: &str) -> Vec<u8> {
    use md5::{Digest, Md5};
    let mut id = Md5::digest(format!("OfflinePlayer:{name}")).to_vec();
    id[6] = (id[6] & 15) | 0x30;
    id[8] = (id[8] & 63) | 0x80;
    id
}

pub fn disconnect_reason(bytes: &[u8]) -> String {
    String::from_utf8_lossy(&bytes[..bytes.len().min(512)])
        .split(char::is_control)
        .filter(|s| !s.is_empty())
        .collect::<Vec<_>>()
        .join(" ")
}

fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

fn skip_nbt_payload(tag_type: u8, b: &mut &[u8]) -> Result<()> {
    match tag_type {
        0 => {}
        1 => {
            let _ = read_u8(b)?;
        }
        2 => {
            let _ = read_i16(b)?;
        }
        3 | 5 => {
            let _ = read_i32(b)?;
        }
        4 | 6 => {
            let _ = read_u64(b)?;
        }
        7 => {
            let len = read_i32(b)?.max(0) as usize;
            let _ = read_bytes(b, len)?;
        }
        8 => {
            let len = u16::from_be_bytes(read_bytes(b, 2)?.try_into()?) as usize;
            let _ = read_bytes(b, len)?;
        }
        9 => {
            let elem = read_u8(b)?;
            let len = read_i32(b)?.max(0) as usize;
            for _ in 0..len {
                skip_nbt_payload(elem, b)?;
            }
        }
        10 => loop {
            let t = read_u8(b)?;
            if t == 0 {
                break;
            }
            let nlen = u16::from_be_bytes(read_bytes(b, 2)?.try_into()?) as usize;
            let _ = read_bytes(b, nlen)?;
            skip_nbt_payload(t, b)?;
        },
        11 => {
            let len = read_i32(b)?.max(0) as usize;
            let _ = read_bytes(b, len * 4)?;
        }
        12 => {
            let len = read_i32(b)?.max(0) as usize;
            let _ = read_bytes(b, len * 8)?;
        }
        other => bail!("unknown NBT tag type {other}"),
    }
    Ok(())
}

fn parse_efficiency_registry_packet(mut b: &[u8]) -> Option<usize> {
    let reg = text(&mut b).ok()?;
    if reg != "minecraft:enchantment" {
        return None;
    }
    let count = num(&mut b).ok()?;
    for idx in 0..count {
        let entry = text(&mut b).ok()?;
        if entry == "minecraft:efficiency" {
            return Some(idx);
        }
        let has_nbt = read_u8(&mut b).ok()?;
        if has_nbt != 0 {
            let t = read_u8(&mut b).ok()?;
            if t != 0 {
                skip_nbt_payload(t, &mut b).ok()?;
            }
        }
    }
    None
}

pub async fn connect_play(
    name: &str,
    port: u16,
    require_fleet: bool,
) -> Result<(Wire, Option<usize>)> {
    let mut attempts = 0;
    let (mut io, first) = loop {
        attempts += 1;
        let mut io = Wire {
            socket: TcpStream::connect((std::net::Ipv4Addr::LOCALHOST, port)).await?,
            compression: None,
        };
        io.socket.set_nodelay(true)?;
        io.send(
            0,
            &[
                var(PROTOCOL),
                string("127.0.0.1"),
                port.to_be_bytes().to_vec(),
                vec![2],
            ]
            .concat(),
        )
        .await?;
        if require_fleet {
            tokio::time::sleep(Duration::from_millis(150)).await;
        }
        let first = async {
            io.send(0, &[string(name), offline_id(name)].concat())
                .await?;
            io.recv().await
        }
        .await;
        match first {
            Ok(packet) => break (io, packet),
            Err(err)
                if attempts < 4
                    && err.downcast_ref::<std::io::Error>().is_some_and(|e| {
                        matches!(
                            e.kind(),
                            std::io::ErrorKind::ConnectionReset
                                | std::io::ErrorKind::ConnectionAborted
                                | std::io::ErrorKind::UnexpectedEof
                                | std::io::ErrorKind::BrokenPipe
                        )
                    }) =>
            {
                eprintln!("{name}: connection closed before login response, retry {attempts}");
                tokio::time::sleep(Duration::from_millis(500 * attempts)).await;
            }
            Err(err) => return Err(err.context("no login response")),
        }
    };

    let mut first = Some(first);
    loop {
        let packet = match first.take() {
            Some(packet) => packet,
            None => io.recv().await.context("login receive")?,
        };
        let mut b = packet.as_slice();
        let id = num(&mut b)?;
        match id {
            0 => bail!("login rejected: {}", text(&mut b)?),
            1 => bail!("online authentication excluded from offline probe"),
            2 => {
                io.send(3, &[]).await?;
                break;
            }
            3 => io.compression = Some(num(&mut b)?),
            4 => io.send(2, &[var(num(&mut b)?), vec![0]].concat()).await?,
            5 => io.send(4, &[b, &[0]].concat()).await?,
            id => bail!("unexpected login packet {id}"),
        }
    }

    let mut efficiency_id = None;
    loop {
        let packet = io.recv().await.context("configuration receive")?;
        let mut b = packet.as_slice();
        match num(&mut b)? {
            0 => io.send(1, &[b, &[0]].concat()).await?,
            2 => bail!("configuration rejected: {}", disconnect_reason(b)),
            3 => {
                io.send(3, &[]).await?;
                break;
            }
            4 => io.send(4, b).await?,
            5 => io.send(5, b).await?,
            7 => {
                if let Some(id) = parse_efficiency_registry_packet(b) {
                    efficiency_id = Some(id);
                }
            }
            15 => io.send(7, &[0]).await?,
            20 => bail!("server requires code of conduct acceptance"),
            _ => {}
        }
    }
    Ok((io, efficiency_id))
}

struct ActiveLease {
    job_id: String,
    project_hash: String,
    chunk_key: String,
    lease_epoch: i64,
    assignment: Assignment,
    boxes: Vec<Box3>,
    skipped: HashSet<(i32, i32, i32)>,
}

struct PendingReport {
    msg_id: String,
    job_id: String,
    chunk_key: String,
    outcome: String,
    reason: String,
    lease_epoch: i64,
    claim_id: Option<String>,
    known_project_hash: Option<String>,
    last_sent: Instant,
}

struct PendingBreak {
    pos: (i32, i32, i32),
    started_tick: u64,
    expected_ticks: u64,
    last_swing_tick: u64,
    stop_sent: bool,
    retries: u8,
    had_falling_above: bool,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
enum SuiteStep {
    ClearArea {
        boxes: Vec<Box3>,
        #[serde(default)]
        excluded: Vec<Box3>,
        #[serde(default)]
        seal: bool,
    },
    FillWater {
        boxes: Vec<Box3>,
        #[serde(default)]
        block: Option<String>,
    },
    MineBlocks {
        boxes: Vec<Box3>,
        names: Vec<String>,
    },
    Goto {
        target: [i32; 3],
        #[serde(default = "default_radius")]
        radius: f64,
        #[serde(default)]
        ignore_y: bool,
        #[serde(default = "default_true")]
        allow_pillar: bool,
        #[serde(default = "default_true")]
        allow_bridge: bool,
    },
    ClimbColumn {
        x: i32,
        z: i32,
        target_y: i32,
    },
    Pickup,
    Wait {
        ticks: u64,
    },
}

fn default_radius() -> f64 {
    1.5
}

fn default_true() -> bool {
    true
}

struct ActiveSuiteRun {
    case_id: String,
    steps: VecDeque<SuiteStep>,
    skipped: HashSet<(i32, i32, i32)>,
    plugged_fluids: HashSet<(i32, i32, i32)>,
    wait_until_tick: u64,
    step_started_tick: u64,
    start_pos: [f64; 3],
    blocks_moved: u64,
    deaths: u32,
    pillar_wait_until: u64,
    last_pillar_y: Option<i32>,
    mined_positions: Vec<(i32, i32, i32)>,
    pickup_wait_until: u64,
    pickup_target_started: u64,
    tried_water: bool,
}

enum PlaceOutcome {
    Placed,
    Cooldown,
    NeedJumpWait,
    TooFar,
    NoSupport,
    NoBlocks,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum DigResult {
    Breaking,
    Done,
    Unbreakable,
    OutOfReach,
}

struct WorkerState {
    name: String,
    entity_id: i32,
    pose: Pose,
    world: World,
    stepper: Stepper,
    inv: Inventory,
    reassembler: PacketReassembler,
    locks: Protection,
    lock_boxes: Vec<Lock>,
    work_world: WorkWorld,
    health: f32,
    food: i32,
    held_slot: i16,
    block_seq: i32,
    tick_num: u64,
    joined: bool,
    positioned: bool,
    chunk_seen: bool,
    loaded: bool,
    welcome: bool,
    loaded_at: Option<Instant>,
    project_cache: HashMap<String, Project>,
    last_project_hash: Option<String>,
    active_lease: Option<ActiveLease>,
    active_suite: Option<ActiveSuiteRun>,
    pending_claim: Option<String>,
    pending_report: Option<PendingReport>,
    pending_break: Option<PendingBreak>,
    path_target: Option<(i32, i32, i32)>,
    repath_cooldown_until: u64,
    place_cooldown_until: u64,
    settle_until_tick: u64,
    sneaking: bool,
    claim_serial: u32,
    completed_chunks: u32,
    seen_active_job: bool,
    server_has_active_jobs: bool,
    idle_streak: u32,
    next_claim: Instant,
    next_heartbeat: Instant,
    last_pos: Option<[f64; 3]>,
    dist_accum: f64,
    done: bool,
}

impl WorkerState {
    fn new(name: String, efficiency_ench_id: Option<usize>) -> Self {
        let now = Instant::now();
        Self {
            name,
            entity_id: 0,
            pose: Pose::default(),
            world: World::default(),
            stepper: Stepper::default(),
            inv: Inventory {
                efficiency_ench_id,
                ..Default::default()
            },
            reassembler: PacketReassembler::default(),
            locks: Protection::empty(),
            lock_boxes: Vec::new(),
            work_world: WorkWorld::new("local", "minecraft:overworld").unwrap(),
            health: 20.0,
            food: 20,
            held_slot: 0,
            block_seq: 0,
            tick_num: 0,
            joined: false,
            positioned: false,
            chunk_seen: false,
            loaded: false,
            welcome: false,
            loaded_at: None,
            project_cache: HashMap::new(),
            last_project_hash: None,
            active_lease: None,
            active_suite: None,
            pending_claim: None,
            pending_report: None,
            pending_break: None,
            path_target: None,
            repath_cooldown_until: 0,
            place_cooldown_until: 0,
            settle_until_tick: 0,
            sneaking: false,
            claim_serial: 0,
            completed_chunks: 0,
            seen_active_job: false,
            server_has_active_jobs: false,
            idle_streak: 0,
            next_claim: now,
            next_heartbeat: now + Duration::from_secs(2),
            last_pos: None,
            dist_accum: 0.0,
            done: false,
        }
    }

    fn update_snapshot_active(&mut self, snapshot: &Value) {
        if let Some(jobs) = snapshot["jobs"].as_array() {
            let any_active = jobs
                .iter()
                .any(|j| matches!(j["status"].as_str(), Some("ACTIVE") | Some("PAUSED")));
            if any_active {
                self.seen_active_job = true;
            }
            self.server_has_active_jobs = any_active;
        }
    }

    fn apply_locks(&mut self, locks: Protection) {
        self.lock_boxes = locks.to_locks(&self.work_world.server);
        self.locks = locks;
        if let (Some(pb), Some(lease)) = (&self.pending_break, &self.active_lease) {
            if !lease.assignment.permits(
                &self.work_world,
                &lease.chunk_key,
                lease.lease_epoch,
                now_ms(),
                Action::Break,
                pb.pos.0,
                pb.pos.1,
                pb.pos.2,
                &self.lock_boxes,
            ) {
                self.pending_break = None;
                self.stepper.clear_path();
            }
        }
    }

    async fn handle_suite_message(&mut self, tx_wire: &mut WireWriter, raw: &str) -> Result<()> {
        let msg: Value = serde_json::from_str(raw)?;
        match msg["type"].as_str().unwrap_or("") {
            "suite_run" => {
                let case_id = msg["caseId"]
                    .as_str()
                    .context("suite_run missing caseId")?
                    .to_owned();
                let steps: Vec<SuiteStep> = serde_json::from_value(msg["steps"].clone())
                    .context("invalid suite_run steps")?;
                self.active_lease = None;
                self.pending_break = None;
                self.path_target = None;
                self.stepper.clear_path();
                self.dist_accum = 0.0;
                self.last_pos = Some(self.pose.xyz);
                self.active_suite = Some(ActiveSuiteRun {
                    case_id: case_id.clone(),
                    steps: steps.into_iter().collect(),
                    skipped: HashSet::new(),
                    plugged_fluids: HashSet::new(),
                    wait_until_tick: 0,
                    step_started_tick: self.tick_num,
                    start_pos: self.pose.xyz,
                    blocks_moved: 0,
                    deaths: 0,
                    pillar_wait_until: 0,
                    last_pillar_y: None,
                    mined_positions: Vec::new(),
                    pickup_wait_until: 0,
                    pickup_target_started: 0,
                    tried_water: false,
                });
                println!(
                    "{}",
                    json!({"event":"suite_run","worker":self.name,"caseId":case_id})
                );
            }
            "suite_abort" => {
                if let Some(pb) = self.pending_break.take() {
                    self.maybe_abort_break(tx_wire, pb.pos).await?;
                }
                self.active_suite = None;
                self.stepper.clear_path();
                self.path_target = None;
                self.set_sneak(tx_wire, false).await?;
            }
            "suite_exit" => {
                println!(
                    "{}",
                    json!({"event":"probe_passed","worker":self.name,"fleet":true,"suite":true})
                );
                self.done = true;
            }
            _ => {}
        }
        Ok(())
    }

    async fn send_suite(&self, tx_wire: &mut WireWriter, msg: &Value) -> Result<()> {
        tx_wire
            .send(
                SB_CUSTOM_PAYLOAD,
                &[string(SUITE_CHANNEL), string(&msg.to_string())].concat(),
            )
            .await
    }

    async fn set_sneak(&mut self, tx_wire: &mut WireWriter, shift: bool) -> Result<()> {
        if self.sneaking != shift {
            self.sneaking = shift;
            tx_wire
                .send(
                    SB_PLAYER_INPUT,
                    &encode_player_input(false, false, false, false, false, shift, false),
                )
                .await?;
        }
        Ok(())
    }

    async fn handle_fleet_envelope(&mut self, tx_wire: &mut WireWriter, msg: Value) -> Result<()> {
        ensure!(msg["v"] == 5, "unexpected Fleet protocol");
        let msg_type = msg["type"].as_str().unwrap_or("");
        let body = &msg["body"];
        match msg_type {
            PACKET_CHUNK => {
                if let Some(full) = self.reassembler.accept_value("server", body)? {
                    let inner: Value = serde_json::from_str(&full)?;
                    return Box::pin(self.handle_fleet_envelope(tx_wire, inner)).await;
                }
            }
            MSG_WELCOME => {
                let welcome: WelcomeBody = serde_json::from_value(body.clone())?;
                ensure!(welcome.is_compatible(), "incompatible Fleet welcome");
                if !welcome.world_id.trim().is_empty() {
                    self.work_world =
                        WorkWorld::new(welcome.world_id.clone(), "minecraft:overworld")?;
                }
                self.apply_locks(welcome.locks);
                self.update_snapshot_active(&welcome.snapshot);
                if welcome.pending {
                    tx_wire
                        .send_fleet(&phase_ack_msg(self.locks.revision))
                        .await?;
                }
                self.welcome = true;
            }
            "phase_sync" => {
                let locks: Protection = serde_json::from_value(body["locks"].clone())?;
                self.apply_locks(locks);
                tx_wire
                    .send_fleet(&phase_ack_msg(self.locks.revision))
                    .await?;
            }
            "fleet_snapshot" => {
                self.update_snapshot_active(body);
            }
            "work_lease" => {
                let grant: WorkGrant = serde_json::from_value(body.clone())?;
                if let Some(cid) = &grant.claim_id {
                    if self.pending_claim.as_deref() == Some(cid.as_str()) {
                        self.pending_claim = None;
                    }
                } else {
                    self.pending_claim = None;
                }
                if grant.idle {
                    self.idle_streak += 1;
                    return Ok(());
                }
                self.idle_streak = 0;
                self.seen_active_job = true;
                self.server_has_active_jobs = true;

                let job_id = grant.job_id.context("work_lease missing jobId")?;
                let chunk_key = grant.chunk_key.context("work_lease missing chunkKey")?;
                let project_hash = grant.project_hash.unwrap_or_default();
                if let Some(pjson) = grant.project_json {
                    let proj: Project = serde_json::from_str(&pjson)
                        .context("failed to parse projectJson from work_lease")?;
                    if !project_hash.is_empty() {
                        self.project_cache.insert(project_hash.clone(), proj);
                    }
                }
                if !project_hash.is_empty() {
                    self.last_project_hash = Some(project_hash.clone());
                }
                let proj = self
                    .project_cache
                    .get(&project_hash)
                    .with_context(|| format!("missing cached project for hash {project_hash}"))?;
                let work = resolve_section_work(proj, &chunk_key)?;
                ensure!(
                    work.kind.eq_ignore_ascii_case("CLEAR_AREA"),
                    "unsupported task kind {} for CLEAR_AREA worker",
                    work.kind
                );
                let assignment = Assignment {
                    world: self.work_world.clone(),
                    id: chunk_key.clone(),
                    revision: grant.lease_epoch,
                    expires_ms: grant.lease_expires_at_ms,
                    actions: [Action::Break].into_iter().collect(),
                    allowed: work.boxes.clone(),
                    excluded: Vec::new(),
                };
                println!(
                    "{}",
                    json!({"event":"lease_claimed","worker":self.name,"jobId":job_id,"chunkKey":chunk_key,"epoch":grant.lease_epoch})
                );
                self.active_lease = Some(ActiveLease {
                    job_id,
                    project_hash,
                    chunk_key,
                    lease_epoch: grant.lease_epoch,
                    assignment,
                    boxes: work.boxes,
                    skipped: HashSet::new(),
                });
                self.pending_break = None;
                self.path_target = None;
                self.stepper.clear_path();
            }
            "lease_renewal" => {
                let job = body["job"].as_str().unwrap_or("");
                let key = body["key"].as_str().unwrap_or("");
                let epoch = body["epoch"].as_i64().unwrap_or(0);
                let expires = body["expires"].as_i64().unwrap_or(0);
                if let Some(lease) = &mut self.active_lease {
                    if lease.job_id == job && lease.chunk_key == key && lease.lease_epoch == epoch {
                        lease.assignment.expires_ms = expires;
                    }
                }
            }
            "report_ack" => {
                let msg_id = body["msgId"].as_str().unwrap_or("");
                if self
                    .pending_report
                    .as_ref()
                    .is_some_and(|r| r.msg_id == msg_id)
                {
                    let accepted = body["accepted"].as_bool().unwrap_or(false);
                    let chunk_key = body["chunkKey"].as_str().unwrap_or("");
                    println!(
                        "{}",
                        json!({"event":"chunk_done","worker":self.name,"chunkKey":chunk_key,"accepted":accepted})
                    );
                    if accepted {
                        self.completed_chunks += 1;
                    }
                    self.pending_report = None;
                }
            }
            "worker_command" => {
                if body["action"].as_str() == Some("stop") {
                    self.active_lease = None;
                    self.pending_break = None;
                    self.path_target = None;
                    self.stepper.clear_path();
                }
            }
            "error" => {
                bail!("Fleet error: {}", body);
            }
            _ => {}
        }
        Ok(())
    }

    async fn handle_server_packet(&mut self, tx_wire: &mut WireWriter, packet: Vec<u8>) -> Result<()> {
        let mut b = packet.as_slice();
        match num(&mut b)? {
            CB_CHUNK_BATCH_FINISHED => {
                tx_wire.send(SB_CHUNK_BATCH_RECEIVED, &8f32.to_be_bytes()).await?;
            }
            CB_BLOCK_UPDATE => {
                let (pos, state) = self.world.apply_block_update(b)?;
                if registry::block_info(state).is_air()
                    && self.pending_break.as_ref().is_some_and(|pb| pb.pos == pos)
                {
                    let had_fall = self.pending_break.as_ref().is_some_and(|pb| pb.had_falling_above);
                    self.pending_break = None;
                    if had_fall {
                        self.settle_until_tick = self.settle_until_tick.max(self.tick_num + 25);
                    }
                    if let Some(s) = &mut self.active_suite {
                        if matches!(s.steps.front(), Some(SuiteStep::MineBlocks { .. }))
                            && !s.mined_positions.contains(&pos)
                        {
                            s.mined_positions.push(pos);
                        }
                    }
                }
            }
            CB_SECTION_BLOCKS_UPDATE => {
                self.world.apply_section_blocks_update(b)?;
                if self
                    .pending_break
                    .as_ref()
                    .is_some_and(|pb| self.world.is_air(pb.pos.0, pb.pos.1, pb.pos.2))
                {
                    let pb_pos = self.pending_break.as_ref().unwrap().pos;
                    let had_fall = self.pending_break.as_ref().is_some_and(|pb| pb.had_falling_above);
                    self.pending_break = None;
                    if had_fall {
                        self.settle_until_tick = self.settle_until_tick.max(self.tick_num + 25);
                    }
                    if let Some(s) = &mut self.active_suite {
                        if matches!(s.steps.front(), Some(SuiteStep::MineBlocks { .. }))
                            && !s.mined_positions.contains(&pb_pos)
                        {
                            s.mined_positions.push(pb_pos);
                        }
                    }
                }
            }
            CB_FORGET_LEVEL_CHUNK => {
                self.world.apply_forget_chunk(b)?;
            }
            CB_CONTAINER_SET_CONTENT => {
                let _ = self.inv.apply_set_content(b);
            }
            CB_CONTAINER_SET_SLOT => {
                let _ = self.inv.apply_set_slot(b);
            }
            CB_SET_PLAYER_INVENTORY => {
                let _ = self.inv.apply_set_player_inventory(b);
            }
            CB_UPDATE_MOB_EFFECT => {
                let _ = self.inv.apply_update_mob_effect(self.entity_id, b);
            }
            CB_REMOVE_MOB_EFFECT => {
                let _ = self.inv.apply_remove_mob_effect(self.entity_id, b);
            }
            CB_CUSTOM_PAYLOAD => {
                let chan = text(&mut b)?;
                if chan == CHANNEL {
                    let msg: Value = serde_json::from_str(text(&mut b)?)?;
                    self.handle_fleet_envelope(tx_wire, msg).await?;
                } else if chan == SUITE_CHANNEL {
                    let payload = text(&mut b)?;
                    self.handle_suite_message(tx_wire, payload).await?;
                }
            }
            CB_DISCONNECT => bail!("play disconnect: {}", disconnect_reason(b)),
            CB_KEEP_ALIVE => {
                ensure!(b.len() == 8, "invalid keepalive");
                tx_wire.send(SB_KEEP_ALIVE, b).await?;
            }
            CB_LEVEL_CHUNK_WITH_LIGHT => {
                ensure!(b.len() > 8, "truncated chunk");
                self.world.apply_chunk_packet(b)?;
                self.chunk_seen = true;
            }
            CB_LOGIN => {
                self.joined = true;
                if let Ok(eid) = decode_login_entity_id(b) {
                    self.entity_id = eid;
                }
                let reg_bytes = [CHANNEL.as_bytes(), &[0u8], SUITE_CHANNEL.as_bytes()].concat();
                tx_wire
                    .send(
                        SB_CUSTOM_PAYLOAD,
                        &[string("minecraft:register"), reg_bytes].concat(),
                    )
                    .await?;
                tx_wire
                    .send_fleet(&hello_msg("WORKER", &["deming"]))
                    .await?;
            }
            CB_PING => tx_wire.send(SB_PONG, b).await?,
            CB_PLAYER_POSITION => {
                tx_wire
                    .send(SB_ACCEPT_TELEPORTATION, &self.pose.teleport(b)?)
                    .await?;
                self.positioned = true;
                self.stepper.reset();
                self.pending_break = None;
                self.path_target = None;
                self.last_pos = Some(self.pose.xyz);
            }
            CB_RESPAWN => {
                self.stepper.reset();
                self.pending_break = None;
                self.path_target = None;
            }
            CB_SET_HEALTH => {
                self.health = read_f32(&mut b)?;
                self.food = num(&mut b)? as i32;
                if self.health <= 0.0 {
                    if let Some(s) = &mut self.active_suite {
                        s.deaths += 1;
                    }
                    tx_wire.send(SB_CLIENT_COMMAND, &var(0)).await?;
                }
            }
            CB_SET_HELD_SLOT => {
                let _ = self.inv.apply_set_held_slot(b);
                self.held_slot = i16::from(self.inv.held_hotbar);
            }
            _ => {}
        }

        if self.positioned && self.chunk_seen && self.joined && !self.loaded {
            tx_wire.send(SB_PLAYER_LOADED, &[]).await?;
            self.loaded = true;
            self.loaded_at = Some(Instant::now());
            println!(
                "{}",
                json!({"event":"ready","worker":self.name,"chunk":true})
            );
        }
        Ok(())
    }

    async fn on_tick(&mut self, tx_wire: &mut WireWriter) -> Result<()> {
        if !self.loaded || !self.welcome {
            return Ok(());
        }
        self.tick_num += 1;
        let now = Instant::now();

        if let Some(prev) = self.last_pos {
            let d = ((self.pose.xyz[0] - prev[0]).powi(2)
                + (self.pose.xyz[1] - prev[1]).powi(2)
                + (self.pose.xyz[2] - prev[2]).powi(2))
            .sqrt();
            if d < 10.0 {
                self.dist_accum += d;
            }
        }
        self.last_pos = Some(self.pose.xyz);

        // Wait 2.5 s after initial PlayerLoaded so server setup (/tp + /give) settles cleanly.
        if self
            .loaded_at
            .is_some_and(|t| now.duration_since(t) < Duration::from_millis(2500))
        {
            return Ok(());
        }

        // Periodic Fleet heartbeat every 5 s
        if now >= self.next_heartbeat {
            let (job_id, chunk_key, epoch, phase, step) = match &self.active_lease {
                Some(l) => (
                    Some(l.job_id.as_str()),
                    Some(l.chunk_key.as_str()),
                    l.lease_epoch,
                    "WORKING",
                    "clear_area",
                ),
                None => (None, None, 0, "IDLE", ""),
            };
            tx_wire
                .send_fleet(&heartbeat_msg(
                    self.health,
                    self.food,
                    34,
                    false,
                    job_id,
                    chunk_key,
                    phase,
                    epoch,
                    step,
                ))
                .await?;
            self.next_heartbeat = now + Duration::from_secs(5);
        }

        if let Some(rep) = &mut self.pending_report {
            if now.duration_since(rep.last_sent) >= Duration::from_secs(3) {
                let msg = chunk_report_msg(
                    &rep.msg_id,
                    &rep.job_id,
                    &rep.chunk_key,
                    &rep.outcome,
                    &rep.reason,
                    rep.lease_epoch,
                    true,
                    rep.claim_id.as_deref(),
                    rep.known_project_hash.as_deref(),
                );
                tx_wire.send_fleet(&msg).await?;
                rep.last_sent = now;
            }
        }

        if self.active_suite.is_some() {
            self.step_suite(tx_wire).await?;
        } else {
            if self.active_lease.is_none()
                && self.pending_report.is_none()
                && self.pending_claim.is_none()
            {
                if (self.completed_chunks > 0 || self.seen_active_job)
                    && !self.server_has_active_jobs
                    && self.idle_streak >= 4
                {
                    println!(
                        "{}",
                        json!({"event":"worker_done","worker":self.name,"chunks":self.completed_chunks})
                    );
                    println!(
                        "{}",
                        json!({"event":"probe_passed","worker":self.name,"fleet":true,"chunks":self.completed_chunks})
                    );
                    self.done = true;
                    return Ok(());
                }
                if now >= self.next_claim {
                    self.claim_serial += 1;
                    let cid = format!("{}-{}", self.name, self.claim_serial);
                    let msg = claim_work_msg(&cid, self.last_project_hash.as_deref());
                    tx_wire.send_fleet(&msg).await?;
                    self.pending_claim = Some(cid);
                    let delay = if self.seen_active_job && !self.server_has_active_jobs {
                        Duration::from_millis(500)
                    } else {
                        Duration::from_secs(1)
                    };
                    self.next_claim = now + delay;
                }
            }

            if self.active_lease.is_some() {
                self.step_active_lease(tx_wire).await?;
            }
        }

        let (on_ground, h_coll) = self.stepper.tick(&mut self.pose, &self.world);
        tx_wire
            .send(
                SB_MOVE_PLAYER_POS_ROT,
                &encode_move_pos_rot(&self.pose, on_ground, h_coll),
            )
            .await?;
        tx_wire.send(SB_CLIENT_TICK_END, &[]).await?;
        Ok(())
    }

    async fn select_slot_choice(&mut self, tx_wire: &mut WireWriter, choice: SlotChoice) -> Result<u8> {
        match choice {
            SlotChoice::Hotbar(hb) => {
                if self.held_slot != i16::from(hb) {
                    self.held_slot = i16::from(hb);
                    self.inv.held_hotbar = hb;
                    tx_wire
                        .send(SB_SET_CARRIED_ITEM, &encode_set_carried_item(self.held_slot))
                        .await?;
                }
                Ok(hb)
            }
            SlotChoice::SwapFromInv {
                inv_slot,
                hotbar_slot,
            } => {
                tx_wire
                    .send(
                        SB_CONTAINER_CLICK,
                        &encode_swap_to_hotbar(
                            self.inv.state_id,
                            i16::from(inv_slot),
                            hotbar_slot as i8,
                        ),
                    )
                    .await?;
                self.inv.apply_local_swap(inv_slot, hotbar_slot);
                if self.held_slot != i16::from(hotbar_slot) {
                    self.held_slot = i16::from(hotbar_slot);
                    self.inv.held_hotbar = hotbar_slot;
                    tx_wire
                        .send(SB_SET_CARRIED_ITEM, &encode_set_carried_item(self.held_slot))
                        .await?;
                }
                Ok(hotbar_slot)
            }
        }
    }

    async fn try_place_block(
        &mut self,
        tx_wire: &mut WireWriter,
        target: (i32, i32, i32),
        preferred: Option<&str>,
    ) -> Result<PlaceOutcome> {
        if self.tick_num < self.place_cooldown_until {
            return Ok(PlaceOutcome::Cooldown);
        }
        if self.world.is_solid(target.0, target.1, target.2) {
            return Ok(PlaceOutcome::Placed);
        }
        let Some((sup, face)) = self.world.find_place_support(target.0, target.1, target.2) else {
            return Ok(PlaceOutcome::NoSupport);
        };
        let Some(choice) = self.inv.find_placeable_block(preferred) else {
            return Ok(PlaceOutcome::NoBlocks);
        };

        let ex = self.pose.xyz[0];
        let ey = self.pose.xyz[1] + 1.62;
        let ez = self.pose.xyz[2];
        let hx = f64::from(sup.0) + 0.5;
        let hy = f64::from(sup.1) + 0.5;
        let hz = f64::from(sup.2) + 0.5;
        let dist = ((ex - hx).powi(2) + (ey - hy).powi(2) + (ez - hz).powi(2)).sqrt();
        if dist > 4.5 {
            return Ok(PlaceOutcome::TooFar);
        }

        let pmin_x = self.pose.xyz[0] - 0.30;
        let pmax_x = self.pose.xyz[0] + 0.30;
        let pmin_y = self.pose.xyz[1];
        let pmax_y = self.pose.xyz[1] + 1.80;
        let pmin_z = self.pose.xyz[2] - 0.30;
        let pmax_z = self.pose.xyz[2] + 0.30;
        let overlaps = pmax_x > f64::from(target.0)
            && pmin_x < f64::from(target.0 + 1)
            && pmax_y > f64::from(target.1)
            && pmin_y < f64::from(target.1 + 1) + 0.02
            && pmax_z > f64::from(target.2)
            && pmin_z < f64::from(target.2 + 1);
        if overlaps {
            if self.stepper.on_ground {
                self.stepper.trigger_jump();
            }
            return Ok(PlaceOutcome::NeedJumpWait);
        }

        let hb = self.select_slot_choice(tx_wire, choice).await?;
        let cursor = match face {
            Direction::Up => [0.5f32, 1.0, 0.5],
            Direction::Down => [0.5, 0.0, 0.5],
            Direction::North => [0.5, 0.5, 0.0],
            Direction::South => [0.5, 0.5, 1.0],
            Direction::West => [0.0, 0.5, 0.5],
            Direction::East => [1.0, 0.5, 0.5],
        };
        let (yaw, pitch) = look_at(
            ex,
            ey,
            ez,
            f64::from(sup.0) + f64::from(cursor[0]),
            f64::from(sup.1) + f64::from(cursor[1]),
            f64::from(sup.2) + f64::from(cursor[2]),
        );
        self.pose.angles = [yaw, pitch];
        self.block_seq += 1;
        tx_wire
            .send(
                SB_USE_ITEM_ON,
                &encode_use_item_on(
                    0,
                    sup.0,
                    sup.1,
                    sup.2,
                    face,
                    cursor,
                    false,
                    false,
                    self.block_seq,
                ),
            )
            .await?;
        tx_wire.send(SB_PUNCH, &[]).await?;
        self.inv.consume_one_hotbar(hb);
        self.place_cooldown_until = self.tick_num + 3;
        Ok(PlaceOutcome::Placed)
    }

    async fn drive_break(&mut self, tx_wire: &mut WireWriter, target: (i32, i32, i32)) -> Result<DigResult> {
        let (bx, by, bz) = target;
        let state = self.world.get_block(bx, by, bz).unwrap_or(0);
        if registry::block_info(state).is_air() || registry::block_info(state).is_fluid() {
            if let Some(old) = self.pending_break.take() {
                self.maybe_abort_break(tx_wire, old.pos).await?;
            }
            return Ok(DigResult::Done);
        }
        if registry::block_info(state).is_unbreakable() {
            return Ok(DigResult::Unbreakable);
        }

        let ex = self.pose.xyz[0];
        let ey = self.pose.xyz[1] + 1.62;
        let ez = self.pose.xyz[2];
        let tx = f64::from(bx) + 0.5;
        let ty = f64::from(by) + 0.5;
        let tz = f64::from(bz) + 0.5;
        let dist = ((ex - tx).powi(2) + (ey - ty).powi(2) + (ez - tz).powi(2)).sqrt();
        if dist > 4.2 {
            if let Some(old) = self.pending_break.take() {
                self.maybe_abort_break(tx_wire, old.pos).await?;
            }
            return Ok(DigResult::OutOfReach);
        }

        self.stepper.clear_path();
        self.path_target = None;
        let (yaw, pitch) = look_at(ex, ey, ez, tx, ty, tz);
        self.pose.angles = [yaw, pitch];
        let face = best_face(ex, ey, ez, tx, ty, tz);

        if self.pending_break.as_ref().is_some_and(|pb| pb.pos != target) {
            let old = self.pending_break.take().unwrap();
            self.maybe_abort_break(tx_wire, old.pos).await?;
        }

        if let Some(pb) = &mut self.pending_break {
            let elapsed = self.tick_num - pb.started_tick;
            if pb.expected_ticks <= 1 {
                if elapsed >= 5 {
                    pb.expected_ticks = 6;
                }
                return Ok(DigResult::Breaking);
            }
            if elapsed >= pb.expected_ticks && !pb.stop_sent {
                self.block_seq += 1;
                tx_wire
                    .send(
                        SB_PLAYER_ACTION,
                        &encode_player_action(
                            PlayerActionKind::StopDestroyBlock,
                            bx,
                            by,
                            bz,
                            face,
                            self.block_seq,
                        ),
                    )
                    .await?;
                tx_wire.send(SB_PUNCH, &[]).await?;
                pb.stop_sent = true;
            } else if elapsed >= pb.expected_ticks + 16 {
                let retries = pb.retries + 1;
                self.block_seq += 1;
                tx_wire
                    .send(
                        SB_PLAYER_ACTION,
                        &encode_player_action(
                            PlayerActionKind::AbortDestroyBlock,
                            bx,
                            by,
                            bz,
                            face,
                            self.block_seq,
                        ),
                    )
                    .await?;
                self.pending_break = None;
                if retries >= 4 {
                    return Ok(DigResult::Unbreakable);
                }
                let (choice, expected) = self.inv.best_tool_for(
                    state,
                    self.stepper.on_ground,
                    self.stepper.in_water,
                );
                if let Some(c) = choice {
                    self.select_slot_choice(tx_wire, c).await?;
                }
                self.block_seq += 1;
                tx_wire
                    .send(
                        SB_PLAYER_ACTION,
                        &encode_player_action(
                            PlayerActionKind::StartDestroyBlock,
                            bx,
                            by,
                            bz,
                            face,
                            self.block_seq,
                        ),
                    )
                    .await?;
                tx_wire.send(SB_PUNCH, &[]).await?;
                self.pending_break = Some(PendingBreak {
                    pos: target,
                    started_tick: self.tick_num,
                    expected_ticks: expected.max(1) + u64::from(retries) * 4,
                    last_swing_tick: self.tick_num,
                    stop_sent: false,
                    retries,
                    had_falling_above: self.world.has_falling_above(bx, by, bz)
                        || registry::block_info(state).is_falling(),
                });
            } else if !pb.stop_sent && self.tick_num - pb.last_swing_tick >= 4 {
                tx_wire.send(SB_PUNCH, &[]).await?;
                pb.last_swing_tick = self.tick_num;
            }
        } else {
            let (choice, expected) =
                self.inv
                    .best_tool_for(state, self.stepper.on_ground, self.stepper.in_water);
            if expected == u64::MAX {
                return Ok(DigResult::Unbreakable);
            }
            if let Some(c) = choice {
                self.select_slot_choice(tx_wire, c).await?;
            }
            self.block_seq += 1;
            tx_wire
                .send(
                    SB_PLAYER_ACTION,
                    &encode_player_action(
                        PlayerActionKind::StartDestroyBlock,
                        bx,
                        by,
                        bz,
                        face,
                        self.block_seq,
                    ),
                )
                .await?;
            tx_wire.send(SB_PUNCH, &[]).await?;
            self.pending_break = Some(PendingBreak {
                pos: target,
                started_tick: self.tick_num,
                expected_ticks: expected,
                last_swing_tick: self.tick_num,
                stop_sent: expected <= 1,
                retries: 0,
                had_falling_above: self.world.has_falling_above(bx, by, bz),
            });
        }
        Ok(DigResult::Breaking)
    }

    async fn step_active_lease(&mut self, tx_wire: &mut WireWriter) -> Result<()> {
        let now_millis = now_ms();
        let (loaded, center, next_target) = {
            let lease = self.active_lease.as_ref().unwrap();
            if now_millis >= lease.assignment.expires_ms {
                self.pending_break = None;
                self.stepper.clear_path();
                return Ok(());
            }
            let loaded = lease.boxes.iter().all(|b| self.world.is_box_loaded(b));
            let b0 = lease.boxes[0];
            let center = (
                (b0.x + b0.east).div_euclid(2),
                b0.top + 1,
                (b0.z + b0.south).div_euclid(2),
            );
            let target = if loaded {
                pick_clear_target(
                    &self.world,
                    &lease.boxes,
                    &[],
                    Some((
                        &lease.assignment,
                        &self.work_world,
                        &lease.chunk_key,
                        lease.lease_epoch,
                        now_millis,
                        &self.lock_boxes,
                    )),
                    &lease.skipped,
                    &self.pose,
                    false,
                )
            } else {
                None
            };
            (loaded, center, target)
        };

        if !loaded {
            self.walk_toward(center);
            return Ok(());
        }

        let Some(target) = next_target else {
            if self.tick_num < self.settle_until_tick {
                return Ok(());
            }
            if let Some(pb) = self.pending_break.take() {
                self.maybe_abort_break(tx_wire, pb.pos).await?;
            }
            let lease = self.active_lease.take().unwrap();
            let (outcome, reason) = if lease.skipped.is_empty() {
                ("DONE".to_owned(), "cleared".to_owned())
            } else {
                (
                    "DEFERRED".to_owned(),
                    format!("{} unbreakable block(s)", lease.skipped.len()),
                )
            };
            let msg_id = uuid::Uuid::new_v4().to_string();
            self.claim_serial += 1;
            let next_cid = format!("{}-{}", self.name, self.claim_serial);
            let msg = chunk_report_msg(
                &msg_id,
                &lease.job_id,
                &lease.chunk_key,
                &outcome,
                &reason,
                lease.lease_epoch,
                true,
                Some(&next_cid),
                Some(&lease.project_hash),
            );
            tx_wire.send_fleet(&msg).await?;
            self.pending_claim = Some(next_cid.clone());
            self.pending_report = Some(PendingReport {
                msg_id,
                job_id: lease.job_id,
                chunk_key: lease.chunk_key,
                outcome,
                reason,
                lease_epoch: lease.lease_epoch,
                claim_id: Some(next_cid),
                known_project_hash: Some(lease.project_hash),
                last_sent: Instant::now(),
            });
            self.path_target = None;
            self.stepper.clear_path();
            return Ok(());
        };

        match self.drive_break(tx_wire, target).await? {
            DigResult::Breaking | DigResult::Done => {}
            DigResult::Unbreakable => {
                if let Some(lease) = &mut self.active_lease {
                    lease.skipped.insert(target);
                }
            }
            DigResult::OutOfReach => {
                let reached = self.walk_toward(target);
                if !reached
                    && self.inv.has_placeable_block(None)
                    && target.1 > self.pose.block_pos().1 + 4
                {
                    let bx = self.pose.xyz[0].floor() as i32;
                    let bz = self.pose.xyz[2].floor() as i32;
                    let cell = self.pillar_target_cell(bx, bz);
                    let _ = self.try_place_block(tx_wire, cell, None).await?;
                }
            }
        }
        Ok(())
    }

    async fn step_suite(&mut self, tx_wire: &mut WireWriter) -> Result<()> {
        let Some(front) = self
            .active_suite
            .as_ref()
            .and_then(|s| s.steps.front().cloned())
        else {
            self.finish_suite(tx_wire, true, "-").await?;
            return Ok(());
        };

        let mut advance = false;
        let mut fail_reason: Option<String> = None;

        match front {
            SuiteStep::Wait { ticks } => {
                let s = self.active_suite.as_mut().unwrap();
                if s.wait_until_tick == 0 {
                    s.wait_until_tick = self.tick_num + ticks;
                } else if self.tick_num >= s.wait_until_tick {
                    advance = true;
                }
            }
            SuiteStep::ClimbColumn { x, z, target_y } => {
                let pos = self.pose.block_pos();
                let dx = (self.pose.xyz[0] - (f64::from(x) + 0.5)).abs();
                let dz = (self.pose.xyz[2] - (f64::from(z) + 0.5)).abs();
                if pos.1 >= target_y && (pos.0 - x).abs() <= 1 && (pos.2 - z).abs() <= 1 {
                    self.stepper.clear_path();
                    advance = true;
                } else if (pos.0 != x || pos.2 != z || (self.stepper.on_ground && (dx > 0.30 || dz > 0.30)))
                    && self.stepper.on_ground
                {
                    self.walk_toward_exact((x, pos.1, z));
                } else if self.tick_num >= self.active_suite.as_ref().unwrap().pillar_wait_until {
                    let cell = self.pillar_target_cell(x, z);
                    match self.try_place_block(tx_wire, cell, None).await? {
                        PlaceOutcome::Placed => {
                            if let Some(s) = &mut self.active_suite {
                                s.pillar_wait_until = self.tick_num + 3;
                            }
                        }
                        PlaceOutcome::NoBlocks => {
                            fail_reason = Some("out of blocks to pillar".into());
                        }
                        _ => {}
                    }
                }
            }
            SuiteStep::Goto {
                target,
                radius,
                ignore_y,
                allow_pillar,
                allow_bridge,
            } => {
                let dx = self.pose.xyz[0] - (f64::from(target[0]) + 0.5);
                let dz = self.pose.xyz[2] - (f64::from(target[2]) + 0.5);
                let dy = if ignore_y {
                    0.0
                } else {
                    self.pose.xyz[1] - f64::from(target[1])
                };
                let dist = (dx * dx + dy * dy + dz * dz).sqrt();
                if dist <= radius
                    && (ignore_y || (self.pose.xyz[1] - f64::from(target[1])).abs() <= 1.2)
                {
                    self.stepper.clear_path();
                    self.set_sneak(tx_wire, false).await?;
                    advance = true;
                } else {
                    let goal = (target[0], target[1], target[2]);
                    let reached = self.walk_toward_exact(goal);
                    if !reached && !self.stepper.has_path() && self.tick_num >= self.repath_cooldown_until {
                        let here = self.pose.block_pos();
                        let tried_water = self.active_suite.as_ref().is_some_and(|s| s.tried_water);
                        if target[1] < here.1 - 3 && !tried_water {
                            if let Some(choice) = self.inv.find_item_named("water_bucket") {
                                self.select_slot_choice(tx_wire, choice).await?;
                                self.pose.angles[1] = 89.0;
                                tx_wire
                                    .send(
                                        SB_MOVE_PLAYER_POS_ROT,
                                        &encode_move_pos_rot(
                                            &self.pose,
                                            self.stepper.on_ground,
                                            false,
                                        ),
                                    )
                                    .await?;
                                self.block_seq += 1;
                                tx_wire
                                    .send(
                                        SB_USE_ITEM,
                                        &encode_use_item(
                                            0,
                                            self.block_seq,
                                            self.pose.angles[0],
                                            89.0,
                                        ),
                                    )
                                    .await?;
                                if let Some(s) = &mut self.active_suite {
                                    s.tried_water = true;
                                }
                                let flow_ticks = u64::from((here.1 - target[1]).max(1) as u32) * 5 + 8;
                                self.repath_cooldown_until = self.tick_num + flow_ticks.min(60);
                                self.path_target = None;
                            }
                        } else if allow_pillar
                            && target[1] > here.1 + 1
                            && self.inv.has_placeable_block(None)
                        {
                            let cell = self.pillar_target_cell(here.0, here.2);
                            let _ = self.try_place_block(tx_wire, cell, None).await?;
                        } else if allow_bridge && self.inv.has_placeable_block(None) {
                            let step_x = (target[0] - here.0).signum();
                            let step_z = (target[2] - here.2).signum();
                            let candidates = if step_x != 0 && step_z != 0 {
                                vec![
                                    (here.0 + step_x, here.1 - 1, here.2),
                                    (here.0, here.1 - 1, here.2 + step_z),
                                ]
                            } else {
                                vec![(here.0 + step_x, here.1 - 1, here.2 + step_z)]
                            };
                            let mut placed = false;
                            for c in candidates {
                                if !self.world.is_solid(c.0, c.1, c.2) {
                                    self.set_sneak(tx_wire, true).await?;
                                    if matches!(
                                        self.try_place_block(tx_wire, c, None).await?,
                                        PlaceOutcome::Placed
                                    ) {
                                        placed = true;
                                        break;
                                    }
                                }
                            }
                            if !placed {
                                let head = (here.0 + step_x, here.1 + 1, here.2 + step_z);
                                let feet = (here.0 + step_x, here.1, here.2 + step_z);
                                let to_break = if self.world.is_solid(head.0, head.1, head.2)
                                    && !self.world.touches_fluid(head.0, head.1, head.2)
                                {
                                    Some(head)
                                } else if self.world.is_solid(feet.0, feet.1, feet.2)
                                    && !self.world.touches_fluid(feet.0, feet.1, feet.2)
                                {
                                    Some(feet)
                                } else {
                                    None
                                };
                                if let Some(bpos) = to_break {
                                    let _ = self.drive_break(tx_wire, bpos).await?;
                                }
                            }
                        } else {
                            let ahead_x = (target[0] - here.0).signum();
                            let ahead_z = (target[2] - here.2).signum();
                            let head = (here.0 + ahead_x, here.1 + 1, here.2 + ahead_z);
                            let feet = (here.0 + ahead_x, here.1, here.2 + ahead_z);
                            let to_break = if self.world.is_solid(head.0, head.1, head.2) {
                                Some(head)
                            } else if self.world.is_solid(feet.0, feet.1, feet.2) {
                                Some(feet)
                            } else {
                                None
                            };
                            if let Some(block_pos) = to_break {
                                let _ = self.drive_break(tx_wire, block_pos).await?;
                            }
                        }
                    } else {
                        self.set_sneak(tx_wire, false).await?;
                    }
                }
            }
            SuiteStep::ClearArea {
                boxes,
                excluded,
                seal,
            } => {
                let loaded = boxes.iter().all(|b| self.world.is_box_loaded(b));
                if !loaded {
                    let b0 = boxes[0];
                    self.walk_toward(((b0.x + b0.east) / 2, b0.top + 1, (b0.z + b0.south) / 2));
                } else {
                    let skipped = &self.active_suite.as_ref().unwrap().skipped;
                    let next_dry = pick_clear_target(
                        &self.world,
                        &boxes,
                        &excluded,
                        None,
                        skipped,
                        &self.pose,
                        false,
                    );
                    if let Some(target) = next_dry {
                        match self.drive_break(tx_wire, target).await? {
                            DigResult::Breaking | DigResult::Done => {}
                            DigResult::Unbreakable => {
                                self.active_suite.as_mut().unwrap().skipped.insert(target);
                            }
                            DigResult::OutOfReach => {
                                let reached = self.walk_toward(target);
                                if !reached && target.1 > self.pose.block_pos().1 + 4 {
                                    let here = self.pose.block_pos();
                                    let cell = self.pillar_target_cell(here.0, here.2);
                                    let _ = self.try_place_block(tx_wire, cell, None).await?;
                                }
                            }
                        }
                    } else if seal {
                        let plug_cell = pick_seal_plug_cell(
                            &self.world,
                            &boxes,
                            &excluded,
                            &self.active_suite.as_ref().unwrap().plugged_fluids,
                            &self.pose,
                        );
                        if let Some(cell) = plug_cell {
                            match self.try_place_block(tx_wire, cell, None).await? {
                                PlaceOutcome::Placed => {
                                    self.active_suite
                                        .as_mut()
                                        .unwrap()
                                        .plugged_fluids
                                        .insert(cell);
                                    self.settle_until_tick = self.tick_num + 4;
                                }
                                PlaceOutcome::TooFar => {
                                    self.walk_toward(cell);
                                }
                                PlaceOutcome::NoSupport | PlaceOutcome::NoBlocks => {
                                    self.active_suite
                                        .as_mut()
                                        .unwrap()
                                        .plugged_fluids
                                        .insert(cell);
                                }
                                PlaceOutcome::Cooldown | PlaceOutcome::NeedJumpWait => {}
                            }
                        } else if self.tick_num >= self.settle_until_tick {
                            let wet_target = pick_clear_target(
                                &self.world,
                                &boxes,
                                &excluded,
                                None,
                                &self.active_suite.as_ref().unwrap().skipped,
                                &self.pose,
                                true,
                            );
                            if let Some(target) = wet_target {
                                match self.drive_break(tx_wire, target).await? {
                                    DigResult::Breaking | DigResult::Done => {}
                                    DigResult::Unbreakable => {
                                        self.active_suite
                                            .as_mut()
                                            .unwrap()
                                            .skipped
                                            .insert(target);
                                    }
                                    DigResult::OutOfReach => {
                                        self.walk_toward(target);
                                    }
                                }
                            } else {
                                advance = true;
                            }
                        }
                    } else if self.tick_num >= self.settle_until_tick {
                        if let Some(pb) = self.pending_break.take() {
                            self.maybe_abort_break(tx_wire, pb.pos).await?;
                        }
                        advance = true;
                    }
                }
            }
            SuiteStep::FillWater { boxes, block } => {
                let loaded = boxes.iter().all(|b| self.world.is_box_loaded(b));
                if !loaded {
                    let b0 = boxes[0];
                    self.walk_toward(((b0.x + b0.east) / 2, b0.top + 1, (b0.z + b0.south) / 2));
                } else if let Some(cell) = pick_fill_fluid_cell(&self.world, &boxes, &self.pose) {
                    match self
                        .try_place_block(tx_wire, cell, block.as_deref())
                        .await?
                    {
                        PlaceOutcome::Placed => {
                            self.settle_until_tick = self.tick_num + 2;
                        }
                        PlaceOutcome::TooFar => {
                            self.walk_toward(cell);
                        }
                        PlaceOutcome::NoBlocks => {
                            fail_reason = Some("out of blocks for fill_water".into());
                        }
                        PlaceOutcome::Cooldown | PlaceOutcome::NeedJumpWait | PlaceOutcome::NoSupport => {}
                    }
                } else if self.tick_num >= self.settle_until_tick {
                    advance = true;
                }
            }
            SuiteStep::MineBlocks { boxes, names } => {
                let loaded = boxes.iter().all(|b| self.world.is_box_loaded(b));
                if !loaded {
                    let b0 = boxes[0];
                    self.walk_toward(((b0.x + b0.east) / 2, b0.top + 1, (b0.z + b0.south) / 2));
                } else if let Some(target) = pick_mine_target(
                    &self.world,
                    &boxes,
                    &names,
                    &self.active_suite.as_ref().unwrap().skipped,
                    &self.pose,
                ) {
                    match self.drive_break(tx_wire, target).await? {
                        DigResult::Breaking => {}
                        DigResult::Done => {
                            if let Some(s) = &mut self.active_suite {
                                if !s.mined_positions.contains(&target) {
                                    s.mined_positions.push(target);
                                }
                            }
                        }
                        DigResult::Unbreakable => {
                            self.active_suite.as_mut().unwrap().skipped.insert(target);
                        }
                        DigResult::OutOfReach => {
                            let reached = self.walk_toward(target);
                            if !reached && target.1 > self.pose.block_pos().1 + 4 {
                                let here = self.pose.block_pos();
                                let cell = self.pillar_target_cell(here.0, here.2);
                                let _ = self.try_place_block(tx_wire, cell, None).await?;
                            }
                        }
                    }
                } else if self.tick_num >= self.settle_until_tick {
                    advance = true;
                }
            }
            SuiteStep::Pickup => {
                let next_idx = {
                    let s = self.active_suite.as_ref().unwrap();
                    let px = self.pose.xyz[0];
                    let py = self.pose.xyz[1];
                    let pz = self.pose.xyz[2];
                    s.mined_positions
                        .iter()
                        .enumerate()
                        .min_by(|(_, a), (_, b)| {
                            let da = (f64::from(a.0) + 0.5 - px).powi(2)
                                + (f64::from(a.1) - py).powi(2)
                                + (f64::from(a.2) + 0.5 - pz).powi(2);
                            let db = (f64::from(b.0) + 0.5 - px).powi(2)
                                + (f64::from(b.1) - py).powi(2)
                                + (f64::from(b.2) + 0.5 - pz).powi(2);
                            da.partial_cmp(&db).unwrap_or(std::cmp::Ordering::Equal)
                        })
                        .map(|(idx, &pos)| (idx, pos))
                };
                if let Some((idx, mpos)) = next_idx {
                    let dx = self.pose.xyz[0] - (f64::from(mpos.0) + 0.5);
                    let dz = self.pose.xyz[2] - (f64::from(mpos.2) + 0.5);
                    let dy = (self.pose.xyz[1] - f64::from(mpos.1)).abs();
                    if dx * dx + dz * dz <= 0.9 * 0.9 && dy <= 2.2 {
                        let s = self.active_suite.as_mut().unwrap();
                        if s.pickup_wait_until == 0 {
                            s.pickup_wait_until = self.tick_num + 4;
                        } else if self.tick_num >= s.pickup_wait_until {
                            s.mined_positions.remove(idx);
                            s.pickup_wait_until = 0;
                            s.pickup_target_started = 0;
                        }
                    } else {
                        let timed_out = {
                            let s = self.active_suite.as_mut().unwrap();
                            s.pickup_wait_until = 0;
                            if s.pickup_target_started == 0 {
                                s.pickup_target_started = self.tick_num;
                            }
                            self.tick_num.saturating_sub(s.pickup_target_started) >= 80
                        };
                        if timed_out {
                            let s = self.active_suite.as_mut().unwrap();
                            s.mined_positions.remove(idx);
                            s.pickup_target_started = 0;
                        } else {
                            let goal = nearest_standable(&self.world, mpos);
                            let _ = self.walk_toward_exact(goal);
                        }
                    }
                } else {
                    let s = self.active_suite.as_mut().unwrap();
                    if s.pickup_wait_until == 0 {
                        s.pickup_wait_until = self.tick_num + 6;
                    } else if self.tick_num >= s.pickup_wait_until {
                        advance = true;
                    }
                }
            }
        }

        if let Some(reason) = fail_reason {
            self.finish_suite(tx_wire, false, &reason).await?;
            return Ok(());
        }
        if advance {
            if let Some(pb) = self.pending_break.take() {
                self.maybe_abort_break(tx_wire, pb.pos).await?;
            }
            self.set_sneak(tx_wire, false).await?;
            if let Some(s) = &mut self.active_suite {
                s.steps.pop_front();
                s.wait_until_tick = 0;
                s.step_started_tick = self.tick_num;
                s.pillar_wait_until = 0;
                s.last_pillar_y = None;
                s.pickup_wait_until = 0;
                s.pickup_target_started = 0;
                s.tried_water = false;
                if s.steps.is_empty() {
                    self.finish_suite(tx_wire, true, "-").await?;
                }
            }
        }
        Ok(())
    }

    async fn finish_suite(&mut self, tx_wire: &mut WireWriter, ok: bool, reason: &str) -> Result<()> {
        if let Some(pb) = self.pending_break.take() {
            self.maybe_abort_break(tx_wire, pb.pos).await?;
        }
        self.set_sneak(tx_wire, false).await?;
        if let Some(s) = self.active_suite.take() {
            let moved = self.dist_accum.round() as u64;
            let _ = (s.start_pos, s.step_started_tick, s.blocks_moved, s.last_pillar_y);
            self.send_suite(
                tx_wire,
                &json!({
                    "type": "suite_done",
                    "caseId": s.case_id,
                    "ok": ok,
                    "reason": reason,
                    "blocksMoved": moved,
                    "deaths": s.deaths,
                }),
            )
            .await?;
        }
        Ok(())
    }

    async fn maybe_abort_break(
        &mut self,
        tx_wire: &mut WireWriter,
        pos: (i32, i32, i32),
    ) -> Result<()> {
        if !self.world.is_air(pos.0, pos.1, pos.2) {
            self.block_seq += 1;
            tx_wire
                .send(
                    SB_PLAYER_ACTION,
                    &encode_player_action(
                        PlayerActionKind::AbortDestroyBlock,
                        pos.0,
                        pos.1,
                        pos.2,
                        Direction::Up,
                        self.block_seq,
                    ),
                )
                .await?;
        }
        Ok(())
    }

    /// Walks within 3.7 blocks of `target`. Returns `true` if A* found a full path to reach range.
    fn walk_toward(&mut self, target: (i32, i32, i32)) -> bool {
        if self.stepper.has_path() && self.path_target == Some(target) {
            return true;
        }
        if self.path_target == Some(target) && self.tick_num < self.repath_cooldown_until {
            return false;
        }
        self.path_target = Some(target);
        let start = nearest_standable(&self.world, self.pose.block_pos());
        let tx = f64::from(target.0) + 0.5;
        let ty = f64::from(target.1) + 0.5;
        let tz = f64::from(target.2) + 0.5;
        let path = movement::find_path(
            &self.world,
            start,
            |x, y, z| {
                let dx = f64::from(x) + 0.5 - tx;
                let dy = f64::from(y) + 1.62 - ty;
                let dz = f64::from(z) + 0.5 - tz;
                dx * dx + dy * dy + dz * dz <= 3.7 * 3.7 && (x, z) != (target.0, target.2)
            },
            |x, y, z| ((x - target.0).abs() + (y - target.1).abs() + (z - target.2).abs()) * 10,
            4000,
        );
        if let Some(p) = path {
            let full = p.last().is_some_and(|&(x, y, z)| {
                let dx = f64::from(x) + 0.5 - tx;
                let dy = f64::from(y) + 1.62 - ty;
                let dz = f64::from(z) + 0.5 - tz;
                dx * dx + dy * dy + dz * dz <= 3.7 * 3.7
            });
            if !p.is_empty() {
                self.stepper.set_path(p);
                return full;
            }
        }
        if let Some(p) = movement::find_path(
            &self.world,
            start,
            |x, y, z| {
                let dx = f64::from(x) + 0.5 - tx;
                let dy = f64::from(y) + 1.62 - ty;
                let dz = f64::from(z) + 0.5 - tz;
                dx * dx + dy * dy + dz * dz <= 3.7 * 3.7
            },
            |x, y, z| ((x - target.0).abs() + (y - target.1).abs() + (z - target.2).abs()) * 10,
            4000,
        ) {
            let full = p.last().is_some_and(|&(x, y, z)| {
                let dx = f64::from(x) + 0.5 - tx;
                let dy = f64::from(y) + 1.62 - ty;
                let dz = f64::from(z) + 0.5 - tz;
                dx * dx + dy * dy + dz * dz <= 3.7 * 3.7
            });
            if !p.is_empty() {
                self.stepper.set_path(p);
            }
            if !full {
                self.repath_cooldown_until = self.tick_num + 6;
            }
            return full;
        }
        self.repath_cooldown_until = self.tick_num + 6;
        false
    }

    fn pillar_target_cell(&self, x: i32, z: i32) -> (i32, i32, i32) {
        pillar_target_cell(&self.world, self.pose.block_pos().1, x, z)
    }

    fn walk_toward_exact(&mut self, goal: (i32, i32, i32)) -> bool {
        if self.stepper.has_path() && self.path_target == Some(goal) {
            return true;
        }
        if self.path_target == Some(goal) && self.tick_num < self.repath_cooldown_until {
            return false;
        }
        self.path_target = Some(goal);
        let start = nearest_standable(&self.world, self.pose.block_pos());
        if let Some(p) = movement::find_path(
            &self.world,
            start,
            |x, y, z| (x, y, z) == goal,
            |x, y, z| ((x - goal.0).abs() + (y - goal.1).abs() + (z - goal.2).abs()) * 10,
            35_000,
        ) {
            let reached = p.last().copied() == Some(goal);
            if !p.is_empty() {
                self.stepper.set_path(p);
            }
            if !reached {
                self.repath_cooldown_until = self.tick_num + 6;
            }
            return reached;
        }
        self.repath_cooldown_until = self.tick_num + 6;
        false
    }
}

fn pillar_target_cell(world: &World, y_hint: i32, x: i32, z: i32) -> (i32, i32, i32) {
    let mut y = y_hint;
    while y > -64 && !world.is_solid(x, y - 1, z) {
        y -= 1;
    }
    (x, y, z)
}

fn nearest_standable(world: &World, pos: (i32, i32, i32)) -> (i32, i32, i32) {
    if is_standable(world, pos.0, pos.1, pos.2) {
        return pos;
    }
    let mut best = pos;
    let mut best_d2 = i32::MAX;
    for dy in -2..=2 {
        for dz in -1..=1 {
            for dx in -1..=1 {
                let c = (pos.0 + dx, pos.1 + dy, pos.2 + dz);
                if is_standable(world, c.0, c.1, c.2) {
                    let d2 = dx * dx + dy * dy + dz * dz;
                    if d2 < best_d2 {
                        best_d2 = d2;
                        best = c;
                    }
                }
            }
        }
    }
    best
}

fn best_face(ex: f64, ey: f64, ez: f64, tx: f64, ty: f64, tz: f64) -> Direction {
    let dx = ex - tx;
    let dy = ey - ty;
    let dz = ez - tz;
    if dy.abs() >= dx.abs() && dy.abs() >= dz.abs() {
        if dy >= 0.0 {
            Direction::Up
        } else {
            Direction::Down
        }
    } else if dx.abs() >= dz.abs() {
        if dx >= 0.0 {
            Direction::East
        } else {
            Direction::West
        }
    } else if dz >= 0.0 {
        Direction::South
    } else {
        Direction::North
    }
}

fn in_any_box(boxes: &[Box3], x: i32, y: i32, z: i32) -> bool {
    boxes
        .iter()
        .any(|b| x >= b.x && x <= b.east && y >= b.y && y <= b.top && z >= b.z && z <= b.south)
}

fn is_exposed(world: &World, x: i32, y: i32, z: i32) -> bool {
    [(0, 1, 0), (1, 0, 0), (-1, 0, 0), (0, 0, 1), (0, 0, -1), (0, -1, 0)]
        .into_iter()
        .any(|(dx, dy, dz)| world.is_passable(x + dx, y + dy, z + dz))
}

#[allow(clippy::type_complexity)]
fn pick_clear_target(
    world: &World,
    boxes: &[Box3],
    excluded: &[Box3],
    lease_guard: Option<(&Assignment, &WorkWorld, &str, i64, i64, &[Lock])>,
    skipped: &HashSet<(i32, i32, i32)>,
    pose: &Pose,
    allow_wet_adjacent: bool,
) -> Option<(i32, i32, i32)> {
    let px = pose.xyz[0];
    let py = pose.xyz[1] + 1.62;
    let pz = pose.xyz[2];
    let feet = pose.block_pos();
    let mut best_score = f64::MAX;
    let mut best_pos = None;

    for b in boxes {
        for y in (b.y..=b.top).rev() {
            for z in b.z..=b.south {
                for x in b.x..=b.east {
                    if skipped.contains(&(x, y, z)) || in_any_box(excluded, x, y, z) {
                        continue;
                    }
                    let Some(state) = world.get_block(x, y, z) else {
                        continue;
                    };
                    let info = registry::block_info(state);
                    if info.is_air() || info.is_fluid() || info.is_unbreakable() {
                        continue;
                    }
                    if !allow_wet_adjacent && world.touches_fluid(x, y, z) {
                        continue;
                    }
                    if let Some((assignment, work_world, chunk_key, epoch, now_millis, locks)) =
                        lease_guard
                    {
                        if !assignment.permits(
                            work_world,
                            chunk_key,
                            epoch,
                            now_millis,
                            Action::Break,
                            x,
                            y,
                            z,
                            locks,
                        ) {
                            continue;
                        }
                    }
                    let exposed = y == b.top || is_exposed(world, x, y, z);
                    if !exposed {
                        continue;
                    }
                    let d2 = (f64::from(x) + 0.5 - px).powi(2)
                        + (f64::from(y) + 0.5 - py).powi(2)
                        + (f64::from(z) + 0.5 - pz).powi(2);
                    let feet_penalty = if x == feet.0 && z == feet.2 && y <= feet.1 {
                        25.0
                    } else {
                        0.0
                    };
                    let reach_bonus = if d2 <= 16.0 { -4.0 } else { 0.0 };
                    let score =
                        d2 + feet_penalty + reach_bonus - f64::from(y - b.y) * 2.5;
                    if score < best_score - 1e-6
                        || ((score - best_score).abs() <= 1e-6 && Some((x, y, z)) < best_pos)
                    {
                        best_score = score;
                        best_pos = Some((x, y, z));
                    }
                }
            }
        }
    }
    best_pos
}

fn pick_seal_plug_cell(
    world: &World,
    boxes: &[Box3],
    excluded: &[Box3],
    attempted: &HashSet<(i32, i32, i32)>,
    pose: &Pose,
) -> Option<(i32, i32, i32)> {
    let px = pose.xyz[0];
    let pz = pose.xyz[2];
    let mut best_d2 = f64::MAX;
    let mut best = None;

    for b in boxes {
        for y in b.y..=b.top {
            for z in b.z..=b.south {
                for x in b.x..=b.east {
                    if in_any_box(excluded, x, y, z) {
                        continue;
                    }
                    if world.is_fluid(x, y, z)
                        && !attempted.contains(&(x, y, z))
                        && world.find_place_support(x, y, z).is_some()
                    {
                        let d2 = (f64::from(x) + 0.5 - px).powi(2)
                            + (f64::from(z) + 0.5 - pz).powi(2);
                        if d2 < best_d2 {
                            best_d2 = d2;
                            best = Some((x, y, z));
                        }
                    }
                    if world.is_solid(x, y, z) {
                        for fcell in world.adjacent_fluid_cells(x, y, z) {
                            if !attempted.contains(&fcell)
                                && world.find_place_support(fcell.0, fcell.1, fcell.2).is_some()
                            {
                                let d2 = (f64::from(fcell.0) + 0.5 - px).powi(2)
                                    + (f64::from(fcell.2) + 0.5 - pz).powi(2);
                                if d2 < best_d2 {
                                    best_d2 = d2;
                                    best = Some(fcell);
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    best
}

fn pick_fill_fluid_cell(world: &World, boxes: &[Box3], pose: &Pose) -> Option<(i32, i32, i32)> {
    let px = pose.xyz[0];
    let pz = pose.xyz[2];
    let mut best_score = f64::MAX;
    let mut best = None;

    for b in boxes {
        for y in b.y..=b.top {
            for z in b.z..=b.south {
                for x in b.x..=b.east {
                    if !world.is_fluid(x, y, z) {
                        continue;
                    }
                    if world.find_place_support(x, y, z).is_none() {
                        continue;
                    }
                    let d2 = (f64::from(x) + 0.5 - px).powi(2)
                        + (f64::from(z) + 0.5 - pz).powi(2);
                    let src_bonus = if world.is_fluid_source(x, y, z) {
                        -20.0
                    } else {
                        0.0
                    };
                    let score = d2 + src_bonus + f64::from(y - b.y) * 4.0;
                    if score < best_score {
                        best_score = score;
                        best = Some((x, y, z));
                    }
                }
            }
        }
    }
    best
}

fn pick_mine_target(
    world: &World,
    boxes: &[Box3],
    names: &[String],
    skipped: &HashSet<(i32, i32, i32)>,
    pose: &Pose,
) -> Option<(i32, i32, i32)> {
    let px = pose.xyz[0];
    let py = pose.xyz[1] + 1.62;
    let pz = pose.xyz[2];
    let wanted: Vec<&str> = names
        .iter()
        .map(|s| s.strip_prefix("minecraft:").unwrap_or(s.as_str()))
        .collect();

    let mut best_direct_score = f64::MAX;
    let mut best_direct = None;
    let mut hidden_targets = Vec::new();

    for b in boxes {
        for y in b.y..=b.top {
            for z in b.z..=b.south {
                for x in b.x..=b.east {
                    if skipped.contains(&(x, y, z)) {
                        continue;
                    }
                    let Some(name) = world.block_name(x, y, z) else {
                        continue;
                    };
                    if wanted.contains(&name) {
                        let d2 = (f64::from(x) + 0.5 - px).powi(2)
                            + (f64::from(y) + 0.5 - py).powi(2)
                            + (f64::from(z) + 0.5 - pz).powi(2);
                        if is_exposed(world, x, y, z)
                            || registry::find_block_by_name(name).is_some_and(|bi| bi.is_passable())
                        {
                            if d2 < best_direct_score {
                                best_direct_score = d2;
                                best_direct = Some((x, y, z));
                            }
                        } else {
                            hidden_targets.push((x, y, z));
                        }
                    }
                }
            }
        }
    }
    if best_direct.is_some() {
        return best_direct;
    }

    if let Some(&(ox, oy, oz)) = hidden_targets.first() {
        let mut best_blocker_score = f64::MAX;
        let mut best_blocker = None;
        for b in boxes {
            for y in b.y..=b.top {
                for z in b.z..=b.south {
                    for x in b.x..=b.east {
                        if skipped.contains(&(x, y, z)) || !world.is_solid(x, y, z) {
                            continue;
                        }
                        if world.is_unbreakable(x, y, z) || world.touches_fluid(x, y, z) {
                            continue;
                        }
                        if !is_exposed(world, x, y, z) {
                            continue;
                        }
                        let ore_d2 = (x - ox).pow(2) + (y - oy).pow(2) + (z - oz).pow(2);
                        let p_d2 = (f64::from(x) + 0.5 - px).powi(2)
                            + (f64::from(z) + 0.5 - pz).powi(2);
                        let score = f64::from(ore_d2) * 4.0 + p_d2;
                        if score < best_blocker_score {
                            best_blocker_score = score;
                            best_blocker = Some((x, y, z));
                        }
                    }
                }
            }
        }
        return best_blocker;
    }
    None
}

struct WireWriter {
    compression: Option<usize>,
    tx: tokio::net::tcp::OwnedWriteHalf,
}

impl WireWriter {
    async fn send(&mut self, id: usize, data: &[u8]) -> Result<()> {
        use tokio::io::AsyncWriteExt;
        let frame = encode_packet(id, data, self.compression)?;
        self.tx.write_all(&frame).await?;
        Ok(())
    }

    async fn send_fleet(&mut self, envelope: &Value) -> Result<()> {
        let _ = crate::protocol::send_fleet_json;
        let raw = envelope.to_string();
        for frame in manhattan_core::fleet::frame_for_wire(&raw)? {
            self.send(
                SB_CUSTOM_PAYLOAD,
                &[string(CHANNEL), string(&frame)].concat(),
            )
            .await?;
        }
        Ok(())
    }
}

pub async fn run_worker(name: &str, port: u16) -> Result<()> {
    let (io, efficiency_ench_id) = connect_play(name, port, true).await?;
    let compression = io.compression;
    let (mut rx_half, tx_half) = io.socket.into_split();
    let mut writer = WireWriter {
        compression,
        tx: tx_half,
    };

    let (pkt_tx, mut pkt_rx) = mpsc::channel::<Result<Vec<u8>>>(1024);
    tokio::spawn(async move {
        loop {
            let pkt = read_packet(&mut rx_half, compression).await;
            let is_err = pkt.is_err();
            if pkt_tx.send(pkt).await.is_err() || is_err {
                break;
            }
        }
    });

    let mut state = WorkerState::new(name.to_owned(), efficiency_ench_id);
    let mut tick = tokio::time::interval(Duration::from_millis(50));
    tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);

    while !state.done {
        tokio::select! {
            biased;
            maybe_pkt = pkt_rx.recv() => {
                match maybe_pkt {
                    Some(Ok(pkt)) => {
                        state.handle_server_packet(&mut writer, pkt).await?;
                        while !state.done {
                            match pkt_rx.try_recv() {
                                Ok(Ok(more)) => state.handle_server_packet(&mut writer, more).await?,
                                Ok(Err(e)) => return Err(e.context("play receive")),
                                Err(_) => break,
                            }
                        }
                    }
                    Some(Err(e)) => return Err(e.context("play receive")),
                    None => bail!("server closed connection"),
                }
            }
            _ = tick.tick() => {
                state.on_tick(&mut writer).await?;
            }
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::world::{ChunkColumn, SectionStorage};

    fn world_with_floor() -> World {
        let mut world = World::default();
        for cx in 0..=1 {
            for cz in 0..=1 {
                let mut sections = vec![SectionStorage::Uniform(0); 24];
                let mut arr = Box::new([0u32; 4096]);
                for lz in 0..16 {
                    for lx in 0..16 {
                        arr[(3 << 8) | (lz << 4) | lx] = 1;
                    }
                }
                sections[0] = SectionStorage::Blocks(arr);
                world.chunks.insert((cx, cz), ChunkColumn { min_y: -64, sections });
            }
        }
        world
    }

    #[test]
    fn skips_fluid_adjacent_in_unsealed_mode_and_finds_plug_in_seal_mode() {
        let mut world = world_with_floor();
        let stone = registry::find_block_by_name("stone").unwrap().start_id;
        let water = registry::find_block_by_name("water").unwrap().start_id;
        for x in 4..=6 {
            world.set_block(x, -60, 4, stone);
        }
        world.set_block(7, -60, 4, water);
        let boxes = vec![Box3 {
            x: 4,
            y: -60,
            z: 4,
            east: 6,
            top: -60,
            south: 4,
        }];
        let pose = Pose {
            xyz: [3.5, -60.0, 4.5],
            angles: [0.0, 0.0],
        };
        let skipped = HashSet::new();
        let t1 = pick_clear_target(&world, &boxes, &[], None, &skipped, &pose, false);
        assert_ne!(t1, Some((6, -60, 4)));

        world.set_block(4, -60, 4, 0);
        world.set_block(5, -60, 4, 0);
        assert_eq!(
            pick_clear_target(&world, &boxes, &[], None, &skipped, &pose, false),
            None
        );
        assert_eq!(
            pick_seal_plug_cell(&world, &boxes, &[], &HashSet::new(), &pose),
            Some((7, -60, 4))
        );
    }

    #[test]
    fn fill_water_prioritizes_supported_sources() {
        let mut world = world_with_floor();
        let water = registry::find_block_by_name("water").unwrap().start_id;
        world.set_block(5, -60, 5, water);
        world.set_block(6, -60, 5, water + 1);
        let boxes = vec![Box3 {
            x: 5,
            y: -60,
            z: 5,
            east: 6,
            top: -60,
            south: 5,
        }];
        let pose = Pose {
            xyz: [6.5, -60.0, 5.5],
            angles: [0.0, 0.0],
        };
        assert_eq!(pick_fill_fluid_cell(&world, &boxes, &pose), Some((5, -60, 5)));
    }

    #[test]
    fn pillar_target_tracks_air_above_floor_during_jump() {
        let mut world = world_with_floor();
        let mut pose = Pose {
            xyz: [5.5, -60.0, 5.5],
            angles: [0.0, 0.0],
        };
        assert_eq!(pillar_target_cell(&world, pose.block_pos().1, 5, 5), (5, -60, 5));

        let mut stepper = Stepper::default();
        stepper.on_ground = true;
        stepper.trigger_jump();
        let mut placed_at = None;
        for _ in 0..8 {
            stepper.tick(&mut pose, &world);
            let cell = pillar_target_cell(&world, pose.block_pos().1, 5, 5);
            assert_eq!(cell, (5, -60, 5));
            if pose.xyz[1] >= f64::from(cell.1 + 1) + 0.02 {
                placed_at = Some(cell);
                world.set_block(cell.0, cell.1, cell.2, 1);
                break;
            }
        }
        assert_eq!(placed_at, Some((5, -60, 5)));
    }
}
