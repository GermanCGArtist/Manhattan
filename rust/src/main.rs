//! Private Deming connection probe. No credentials, external hosts or block edits.
mod wire;
use anyhow::{bail, ensure, Context, Result};
use serde_json::json;
use tokio::{
    net::TcpStream,
    task::JoinSet,
    time::{timeout, Duration},
};
use wire::*;
const CHANNEL: &str = concat!(
    env!("FLEET_CHANNEL_NAMESPACE"),
    ":",
    env!("FLEET_CHANNEL_PATH")
);
const PROTOCOL: usize = 777;

// Match Java UUID.nameUUIDFromBytes for offline profiles.
fn offline_id(name: &str) -> Vec<u8> {
    use md5::{Digest, Md5};
    let mut id = Md5::digest(format!("OfflinePlayer:{name}")).to_vec();
    id[6] = (id[6] & 15) | 0x30;
    id[8] = (id[8] & 63) | 0x80;
    id
}

fn disconnect_reason(bytes: &[u8]) -> String {
    // Network NBT text components can also contain nested translation keys.
    String::from_utf8_lossy(&bytes[..bytes.len().min(512)])
        .split(char::is_control)
        .filter(|s| !s.is_empty())
        .collect::<Vec<_>>()
        .join(" ")
}

// Protocol 777 acknowledges the resolved position and rotation as well as the id.
#[derive(Default)]
struct Pose {
    xyz: [f64; 3],
    angles: [f32; 2],
}
impl Pose {
    fn teleport(&mut self, mut data: &[u8]) -> Result<Vec<u8>> {
        let mut reply = var(num(&mut data)?);
        ensure!(
            data.len() == 60,
            "unexpected teleport length {}",
            data.len()
        );
        let flags = u32::from_be_bytes(data[56..].try_into()?);
        for (i, dst) in self.xyz.iter_mut().enumerate() {
            let value = f64::from_be_bytes(data[i * 8..i * 8 + 8].try_into()?);
            *dst = if flags & (1 << i) != 0 {
                *dst + value
            } else {
                value
            };
            reply.extend(dst.to_be_bytes());
        }
        // Bytes 24..48 are velocity, which is not part of the acknowledgement.
        for (i, dst) in self.angles.iter_mut().enumerate() {
            let value = f32::from_be_bytes(data[48 + i * 4..52 + i * 4].try_into()?);
            *dst = if flags & (8 << i) != 0 {
                *dst + value
            } else {
                value
            };
            reply.extend(dst.to_be_bytes());
        }
        Ok(reply)
    }
}
async fn join(name: &str, port: u16, require_fleet: bool, require_lease: bool) -> Result<()> {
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
        // Some freshly started Fabric servers reset the socket before the
        // first response. Never replay a login after a protocol response.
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
            15 => io.send(7, &[0]).await?,
            20 => bail!("server requires code of conduct acceptance"),
            _ => {}
        }
    }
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
            11 => io.send(11, &8f32.to_be_bytes()).await?,
            24 if require_fleet => {
                if text(&mut b)? == CHANNEL {
                    let msg: serde_json::Value = serde_json::from_str(text(&mut b)?)?;
                    ensure!(msg["v"] == 5, "unexpected Fleet protocol");
                    if require_lease && msg["type"] == "work_lease" {
                        let grant = &msg["body"];
                        ensure!(
                            pending.is_some()
                                && grant["claimId"].as_str() == pending.take().as_deref(),
                            "unmatched lease"
                        );
                        if grant["idle"] == false {
                            ensure!(
                                grant["projectId"] == "rust_probe"
                                    && grant["leaseEpoch"].as_u64().unwrap_or(0) > 0,
                                "unexpected grant"
                            );
                            lease = Some(
                                grant["chunkKey"]
                                    .as_str()
                                    .context("missing chunk key")?
                                    .to_owned(),
                            );
                            // Remain connected for server-side verification of simultaneous ownership.
                            alive = false;
                        }
                    }
                    if msg["type"] == "error" {
                        bail!("Fleet rejected hello: {}", msg["body"])
                    }
                    if msg["type"] == env!("FLEET_WELCOME") {
                        let body = &msg["body"];
                        ensure!(
                            body["schema"] == env!("FLEET_SCHEMA")
                                && body["release"] == env!("FLEET_RELEASE")
                                && body["policy"] == env!("FLEET_POLICY"),
                            "incompatible Fleet welcome"
                        );
                        welcome = true;
                    }
                }
            }
            32 => bail!("play disconnect: {}", disconnect_reason(b)),
            45 => {
                ensure!(b.len() == 8, "invalid keepalive");
                io.send(28, b).await?;
                alive = true;
            }
            46 => {
                ensure!(b.len() > 8, "truncated chunk");
                chunk = true;
            }
            50 => {
                joined = true;
                if require_fleet {
                    io.send(
                        22,
                        &[string("minecraft:register"), CHANNEL.as_bytes().to_vec()].concat(),
                    )
                    .await?;
                    let msg = json!({"v":5,"type":env!("FLEET_HELLO"),"body":{"mode":"WORKER","tags":["deming"],"schema":env!("FLEET_SCHEMA"),"release":env!("FLEET_RELEASE"),"policy":env!("FLEET_POLICY")}});
                    io.send(22, &[string(CHANNEL), string(&msg.to_string())].concat())
                        .await?;
                }
            }
            62 => io.send(45, b).await?,
            73 => {
                io.send(0, &pose.teleport(b)?).await?;
                positioned = true;
            }
            _ => {}
        }
        if positioned && chunk && joined && !loaded {
            io.send(44, &[]).await?;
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
            let msg = json!({"v":5,"type":"claim_work","body":{"claimId":claim}});
            io.send(22, &[string(CHANNEL), string(&msg.to_string())].concat())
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

#[tokio::main]
async fn main() -> Result<()> {
    let mut args = std::env::args().skip(1);
    let (fleet, leases) = match args.next().as_deref() {
        Some("fleet-probe") => (true, false),
        Some("lease-probe") => (true, true),
        Some("join-probe") => (false, false),
        _ => bail!("expected lease-probe, fleet-probe or join-probe, port, worker names"),
    };
    let port: u16 = args.next().context("missing port")?.parse()?;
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
            timeout(Duration::from_secs(90), join(&name, port, fleet, leases))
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
    fn acknowledge_relative_teleport() {
        let mut pose = super::Pose::default();
        let mut frame = vec![0; 61];
        frame[0] = 42;
        frame[1..9].copy_from_slice(&12.5f64.to_be_bytes());
        frame[49..53].copy_from_slice(&30f32.to_be_bytes());
        let reply = pose.teleport(&frame).unwrap();
        assert_eq!(reply.len(), 33);
        assert_eq!(&reply[25..29], &30f32.to_be_bytes());
        frame[60] = 9;
        let reply = pose.teleport(&frame).unwrap();
        assert_eq!(&reply[1..9], &25f64.to_be_bytes());
        assert_eq!(&reply[25..29], &60f32.to_be_bytes());
        assert!(pose.teleport(&frame[..60]).is_err());
    }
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
