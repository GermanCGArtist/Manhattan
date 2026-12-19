//! Private Deming connection probe & autonomous Fleet v5 worker.

mod entities;
mod inventory;
mod movement;
mod protocol;
mod registry;
mod wire;
mod worker;
mod world;

use anyhow::{bail, ensure, Context, Result};
use manhattan_core::fleet::{
    claim_work_msg, hello_msg, WelcomeBody, WorkGrant, CHANNEL, MSG_WELCOME,
};
use protocol::{
    Pose, CB_CHUNK_BATCH_FINISHED, CB_CUSTOM_PAYLOAD, CB_DISCONNECT, CB_KEEP_ALIVE,
    CB_LEVEL_CHUNK_WITH_LIGHT, CB_LOGIN, CB_PING, CB_PLAYER_POSITION, SB_ACCEPT_TELEPORTATION,
    SB_CHUNK_BATCH_RECEIVED, SB_CUSTOM_PAYLOAD, SB_KEEP_ALIVE, SB_PLAYER_LOADED, SB_PONG,
};
use serde_json::{json, Value};
use tokio::{
    task::JoinSet,
    time::{timeout, Duration},
};
use wire::{num, string, text};
use worker::{connect_play, disconnect_reason, offline_id};

async fn probe(name: &str, port: u16, require_fleet: bool, require_lease: bool) -> Result<()> {
    let (mut io, _) = connect_play(name, port, require_fleet).await?;
    let mut pose = Pose::default();
    let mut loaded = false;
    let mut lease = None::<String>;
    let mut next_claim = tokio::time::Instant::now();
    let mut pending = None::<String>;
    let mut serial = 0u32;
    let (mut joined, mut positioned, mut chunk, mut welcome, mut alive) =
        (false, false, false, false, false);
    loop {
        let packet = io.recv().await.context("play receive")?;
        let mut b = packet.as_slice();
        match num(&mut b)? {
            CB_CHUNK_BATCH_FINISHED => io.send(SB_CHUNK_BATCH_RECEIVED, &8f32.to_be_bytes()).await?,
            CB_CUSTOM_PAYLOAD if require_fleet => {
                if text(&mut b)? == CHANNEL {
                    let msg: Value = serde_json::from_str(text(&mut b)?)?;
                    ensure!(msg["v"] == 5, "unexpected Fleet protocol");
                    if require_lease && msg["type"] == "work_lease" {
                        let grant: WorkGrant = serde_json::from_value(msg["body"].clone())?;
                        ensure!(
                            pending.is_some()
                                && grant.claim_id.as_deref() == pending.take().as_deref(),
                            "unmatched lease"
                        );
                        if !grant.idle {
                            ensure!(
                                grant.project_id.as_deref() == Some("rust_probe")
                                    && grant.lease_epoch > 0,
                                "unexpected grant"
                            );
                            lease = Some(grant.chunk_key.context("missing chunk key")?);
                            // Remain connected for server-side verification of simultaneous ownership.
                            alive = false;
                        }
                    }
                    if msg["type"] == "error" {
                        bail!("Fleet rejected hello: {}", msg["body"])
                    }
                    if msg["type"] == MSG_WELCOME {
                        let body: WelcomeBody = serde_json::from_value(msg["body"].clone())?;
                        ensure!(body.is_compatible(), "incompatible Fleet welcome");
                        welcome = true;
                    }
                }
            }
            CB_DISCONNECT => bail!("play disconnect: {}", disconnect_reason(b)),
            CB_KEEP_ALIVE => {
                ensure!(b.len() == 8, "invalid keepalive");
                io.send(SB_KEEP_ALIVE, b).await?;
                alive = true;
            }
            CB_LEVEL_CHUNK_WITH_LIGHT => {
                ensure!(b.len() > 8, "truncated chunk");
                chunk = true;
            }
            CB_LOGIN => {
                joined = true;
                if require_fleet {
                    io.send(
                        SB_CUSTOM_PAYLOAD,
                        &[string("minecraft:register"), CHANNEL.as_bytes().to_vec()].concat(),
                    )
                    .await?;
                    let msg = hello_msg("WORKER", &["deming"]);
                    io.send(
                        SB_CUSTOM_PAYLOAD,
                        &[string(CHANNEL), string(&msg.to_string())].concat(),
                    )
                    .await?;
                }
            }
            CB_PING => io.send(SB_PONG, b).await?,
            CB_PLAYER_POSITION => {
                io.send(SB_ACCEPT_TELEPORTATION, &pose.teleport(b)?).await?;
                positioned = true;
            }
            _ => {}
        }
        if positioned && chunk && joined && !loaded {
            io.send(SB_PLAYER_LOADED, &[]).await?;
            loaded = true;
            println!("{}", json!({"event":"ready","worker":name,"chunk":true}));
        }
        if require_lease
            && welcome
            && loaded
            && lease.is_none()
            && pending.is_none()
            && tokio::time::Instant::now() >= next_claim
        {
            serial += 1;
            let claim = format!("{name}-{serial}");
            let msg = claim_work_msg(&claim, None);
            io.send(
                SB_CUSTOM_PAYLOAD,
                &[string(CHANNEL), string(&msg.to_string())].concat(),
            )
            .await?;
            pending = Some(claim);
            next_claim = tokio::time::Instant::now() + Duration::from_secs(1);
        }
        if loaded && alive && (!require_fleet || welcome) && (!require_lease || lease.is_some()) {
            break;
        }
    }
    println!(
        "{}",
        json!({"event":"probe_passed","worker":name,"fleet":welcome,"lease":lease})
    );
    Ok(())
}

#[derive(Clone, Copy)]
enum Mode {
    JoinProbe,
    FleetProbe,
    LeaseProbe,
    Worker,
}

#[tokio::main]
async fn main() -> Result<()> {
    if std::env::var_os("MUB_VIEW_CONTROL").is_some() {
        println!("{}", viewer_protocol::CAP);
        std::thread::spawn(|| {
            for line in std::io::stdin().lines().map_while(Result::ok) {
                let mut fields = line.split_whitespace();
                if let (Some(name), Some(port), Some(token)) = (
                    fields.next(),
                    fields.next().and_then(|v| v.parse().ok()),
                    fields.next(),
                ) {
                    let _ = viewer_protocol::attach(name, port, token.to_owned());
                }
            }
        });
    }
    let mut args = std::env::args().skip(1);
    let mode = match args.next().as_deref() {
        Some("join-probe") => Mode::JoinProbe,
        Some("fleet-probe") => Mode::FleetProbe,
        Some("lease-probe") => Mode::LeaseProbe,
        Some("worker") => Mode::Worker,
        _ => bail!("expected worker, lease-probe, fleet-probe or join-probe, port, worker names"),
    };
    let port: u16 = args.next().context("missing port")?.parse()?;
    let fleet = !matches!(mode, Mode::JoinProbe);
    // Fabric finishes mod startup after the vanilla Done line. Stagger
    // loopback clients so all four do not hit that boundary in one tick.
    if fleet {
        tokio::time::sleep(Duration::from_secs(3)).await;
    }
    let mut workers = JoinSet::new();
    let mut names = std::collections::HashSet::new();
    for name in args {
        ensure!(
            (1..=16).contains(&name.len())
                && name.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'_')
                && names.insert(name.to_ascii_lowercase()),
            "invalid or duplicate name"
        );
        let stagger = 150 * u64::from(offline_id(&name)[0] % 8);
        workers.spawn(async move {
            tokio::time::sleep(Duration::from_millis(stagger)).await;
            let secs = match mode {
                Mode::Worker => std::env::var("MANHATTAN_WORKER_TIMEOUT_SECS")
                    .ok()
                    .and_then(|s| s.parse().ok())
                    .unwrap_or(1800),
                _ => 90,
            };
            let fut = async {
                match mode {
                    Mode::JoinProbe => probe(&name, port, false, false).await,
                    Mode::FleetProbe => probe(&name, port, true, false).await,
                    Mode::LeaseProbe => probe(&name, port, true, true).await,
                    Mode::Worker => worker::run_worker(&name, port).await,
                }
            };
            timeout(Duration::from_secs(secs), fut)
                .await
                .context("connection timed out")?
                .with_context(|| format!("worker {name}"))
        });
    }
    ensure!(!workers.is_empty(), "no workers");
    while let Some(done) = workers.join_next().await {
        done??;
    }
    Ok(())
}

#[cfg(test)]
mod profile_tests {
    #[test]
    fn offline_profile_matches_java() {
        assert_eq!(
            super::offline_id("Steve"),
            [
                0x56, 0x27, 0xdd, 0x98, 0xe6, 0xbe, 0x3c, 0x21, 0xb8, 0xa8, 0xe9, 0x23, 0x44, 0x18,
                0x36, 0x41
            ]
        );
    }
}
