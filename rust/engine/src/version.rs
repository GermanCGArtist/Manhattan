//! The Minecraft versions the Engine speaks, and what differs between them on the wire.
//!
//! Inside the Engine all ids are those of 26.4. What a 26.3 server sends is translated where it is read. The version
//! belongs to a connection: bots of one process can be on servers of different versions.

use crate::registry;
use crate::wire::{num, string, text, var, Wire};
use anyhow::{ensure, Result};
use std::{
    collections::HashMap,
    sync::{Arc, Mutex, OnceLock},
    time::{Duration, Instant},
};

/// The protocol number of a connection.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct Version(usize);

impl Default for Version {
    fn default() -> Self {
        Self::KNOWN[0]
    }
}

impl Version {
    /// 26.4.1, 26.4 and 26.3, the newest first.
    pub const KNOWN: [Self; 3] = [Self(779), Self(778), Self(777)];
    pub const V26_3: Self = Self(777);

    pub fn of_protocol(protocol: i64) -> Option<Self> {
        Self::KNOWN.into_iter().find(|v| v.0 as i64 == protocol)
    }

    pub fn protocol(self) -> usize {
        self.0
    }

    pub fn name(self) -> &'static str {
        match self.0 {
            777 => "26.3",
            778 => "26.4",
            _ => "26.4.1",
        }
    }

    pub fn is_26_3(self) -> bool {
        self == Self::V26_3
    }

    /// The id of a clientbound play packet (26.4 put `add_entity_motion` in as number 2).
    pub fn play_packet(self, id: usize) -> usize {
        self.after(id, 2)
    }

    /// The number of a kind of item data (26.4 put `dispense_behavior` in as number 45).
    pub fn component(self, id: usize) -> usize {
        self.after(id, 45)
    }

    /// The number of a kind of window (26.4 put `jukebox` in as number 8).
    pub fn menu(self, id: usize) -> usize {
        self.after(id, 8)
    }

    fn after(self, id: usize, new: usize) -> usize {
        id + usize::from(self.is_26_3() && id >= new)
    }

    pub fn state(self, id: u32) -> u32 {
        self.look_up(id, |m| &m.states)
    }

    pub fn item(self, id: u32) -> u32 {
        self.look_up(id, |m| &m.items)
    }

    pub fn entity(self, id: u32) -> u32 {
        self.look_up(id, |m| &m.entities)
    }

    fn look_up(self, id: u32, of: impl Fn(&Maps) -> &Vec<u32>) -> u32 {
        if !self.is_26_3() {
            return id;
        }
        // an id 26.3 does not have stays one that is not known
        of(maps()).get(id as usize).copied().unwrap_or(u32::MAX)
    }

    /// How many biomes a chunk section holds: one per block since 26.4, one per 4x4x4 blocks before.
    pub fn biomes(self) -> usize {
        if self.is_26_3() { 64 } else { 4096 }
    }

    /// Up to so many bits a biome is a number in the section's own list.
    pub fn biome_list_bits(self) -> u8 {
        if self.is_26_3() { 3 } else { 8 }
    }
}

/// What a server was found to speak, and when.
type Found = Arc<tokio::sync::Mutex<Option<(Version, Instant)>>>;

fn found(host: &str, port: u16) -> Found {
    static ALL: OnceLock<Mutex<HashMap<(String, u16), Found>>> = OnceLock::new();
    let mut all = ALL.get_or_init(Default::default).lock().unwrap_or_else(|e| e.into_inner());
    all.entry((host.to_owned(), port)).or_default().clone()
}

/// The version to join this server with: what it says in the server list. Many bots that join at once ask once. A server
/// that does not answer there, or names a version not known here, gets the newest (see `next`).
pub async fn of_server(host: &str, port: u16) -> Version {
    let found = found(host, port);
    let mut found = found.lock().await;
    if let Some((version, _)) = found.filter(|f| f.1.elapsed() < Duration::from_secs(600)) {
        return version;
    }
    let asked = tokio::time::timeout(Duration::from_secs(5), ask(host, port)).await;
    let Some(version) = asked.ok().and_then(Result::ok).and_then(Version::of_protocol) else {
        return Version::default();
    };
    *found = Some((version, Instant::now()));
    version
}

/// The protocol number in the server's answer to the server list. (A proxy answers with the number it is asked with, if
/// it takes that version.)
async fn ask(host: &str, port: u16) -> Result<i64> {
    let mut io = Wire::new(tokio::net::TcpStream::connect((host, port)).await?);
    let hello = [var(Version::default().protocol()), string(host), port.to_be_bytes().to_vec(), vec![1]];
    io.send(0, &hello.concat()).await?;
    io.send(0, &[]).await?;
    let packet = io.recv().await?;
    let mut b = packet.as_slice();
    ensure!(num(&mut b)? == 0, "no status");
    let status: serde_json::Value = serde_json::from_str(text(&mut b)?)?;
    Ok(status["version"]["protocol"].as_i64().unwrap_or(-1))
}

/// The server's first answer to a login: the version to try next if it refused this one, until all were `tried`.
pub async fn next(host: &str, port: u16, version: Version, answer: &[u8], tried: &mut Vec<Version>) -> Option<Version> {
    if !refused(answer) {
        *found(host, port).lock().await = Some((version, Instant::now()));
        return None;
    }
    tried.push(version);
    *found(host, port).lock().await = None;
    Version::KNOWN.into_iter().find(|v| !tried.contains(v))
}

/// A login packet that turns the client down for its version.
fn refused(mut answer: &[u8]) -> bool {
    num(&mut answer).is_ok_and(|id| id == 0)
        && text(&mut answer).is_ok_and(|why| {
            let why = why.to_ascii_lowercase();
            ["outdated", "incompatible"].iter().any(|w| why.contains(w))
        })
}

/// From the ids of 26.3 to those of 26.4.
struct Maps {
    states: Vec<u32>,
    items: Vec<u32>,
    entities: Vec<u32>,
}

fn maps() -> &'static Maps {
    static MAPS: OnceLock<Maps> = OnceLock::new();
    MAPS.get_or_init(|| Maps {
        states: states(),
        items: by_name(include_str!("../data/mc26_3_items.tsv"), |n| registry::find_item_by_name(n).map(|i| i.id)),
        entities: by_name(include_str!("../data/mc26_3_entities.tsv"), registry::find_entity_by_name),
    })
}

fn by_name(table: &str, new: impl Fn(&str) -> Option<u32>) -> Vec<u32> {
    let mut out = Vec::new();
    for line in table.lines().filter(|l| !l.is_empty()) {
        let mut cols = line.split('\t');
        let id: usize = cols.next().unwrap().parse().unwrap();
        out.resize(out.len().max(id + 1), u32::MAX);
        out[id] = new(cols.next().unwrap()).unwrap_or(u32::MAX);
    }
    out
}

fn states() -> Vec<u32> {
    let props: HashMap<&str, registry::StateProps> =
        registry::parse_state_props(include_str!("../data/mc26_3_states.tsv")).collect();
    let mut out = Vec::new();
    for line in include_str!("../data/mc26_3_blocks.tsv").lines().filter(|l| !l.is_empty()) {
        let mut cols = line.split('\t');
        let first: u32 = cols.next().unwrap().parse().unwrap();
        let last: u32 = cols.next().unwrap().parse().unwrap();
        let name = cols.next().unwrap();
        out.resize(last as usize + 1, u32::MAX);
        for state in first..=last {
            let values = props.get(name).map(|p| p.values(state - first)).unwrap_or_default();
            out[state as usize] = registry::state_id(name, values).unwrap_or(u32::MAX);
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_id_of_26_3_is_known_and_keeps_its_order() {
        let (new, old) = (Version::default(), Version::V26_3);
        let m = maps();
        for (what, map, len) in [("state", &m.states, 35_723), ("item", &m.items, 1658), ("entity", &m.entities, 161)] {
            assert_eq!(map.len(), len, "{what}");
            assert!(map.iter().all(|id| *id != u32::MAX), "{what}");
        }
        let mut all = m.states.clone();
        all.sort_unstable();
        all.dedup();
        assert_eq!(all.len(), m.states.len());
        for id in [0, 1, 9, 30_000] {
            assert_eq!(new.state(id), id);
        }
        assert_eq!(old.state(35_723), u32::MAX);
        assert_eq!(registry::block_info(old.state(35_723)).name, "unknown");
    }

    #[test]
    fn states_keep_their_block_and_values() {
        for line in include_str!("../data/mc26_3_blocks.tsv").lines() {
            let c: Vec<&str> = line.split('\t').collect();
            let (first, last): (u32, u32) = (c[0].parse().unwrap(), c[1].parse().unwrap());
            for state in [first, (first + last) / 2, last] {
                let to = Version::V26_3.state(state);
                let b = registry::find_block_by_name(c[2]).unwrap();
                assert!((b.start_id..=b.end_id).contains(&to), "{} {state}", c[2]);
            }
        }
        let jukebox = registry::find_block_by_name("jukebox").unwrap();
        let record = |s| registry::state_values(s);
        let first: u32 = include_str!("../data/mc26_3_blocks.tsv")
            .lines()
            .find(|l| l.contains("\tjukebox\t"))
            .and_then(|l| l.split('\t').next()?.parse().ok())
            .unwrap();
        for (i, has) in ["true", "false"].into_iter().enumerate() {
            let to = Version::V26_3.state(first + i as u32);
            assert!((jukebox.start_id..=jukebox.end_id).contains(&to));
            assert_eq!(record(to), [("has_record", has), ("playlist_mode", "false")]);
        }
    }

    async fn status_server(protocol: i64) -> u16 {
        let server = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = server.local_addr().unwrap().port();
        tokio::spawn(async move {
            // answers once: a second question would find nobody
            let mut io = Wire::new(server.accept().await.unwrap().0);
            io.recv().await.unwrap();
            io.recv().await.unwrap();
            let status = serde_json::json!({"version": {"name": "x", "protocol": protocol}}).to_string();
            io.send(0, &string(&status)).await.unwrap();
        });
        port
    }

    #[tokio::test]
    async fn asks_a_server_once_and_tries_the_others_when_refused() {
        let port = status_server(777).await;
        assert_eq!(of_server("127.0.0.1", port).await, Version::V26_3);
        assert_eq!(of_server("127.0.0.1", port).await, Version::V26_3);
        let packet = |why: &str| [vec![0], string(why)].concat();
        let mut tried = Vec::new();
        let no = packet(r#"{"translate":"multiplayer.disconnect.incompatible","with":["26.4.1"]}"#);
        let second = next("127.0.0.1", port, Version::V26_3, &no, &mut tried).await.unwrap();
        assert_eq!(second, Version::default());
        let third = next("127.0.0.1", port, second, &no, &mut tried).await.unwrap();
        assert_eq!(third.name(), "26.4");
        assert_eq!(next("127.0.0.1", port, third, &no, &mut tried).await, None);
        // another reason is no reason to try another version, and what worked is kept
        let full = packet(r#"{"translate":"multiplayer.disconnect.server_full"}"#);
        assert_eq!(next("127.0.0.1", port, third, &full, &mut Vec::new()).await, None);
        assert_eq!(of_server("127.0.0.1", port).await, third);
    }

    #[tokio::test]
    async fn an_unknown_version_gets_the_newest() {
        assert_eq!(of_server("127.0.0.1", status_server(900).await).await, Version::default());
    }

    #[test]
    fn numbers_move_up_behind_what_26_4_put_in() {
        let (new, old) = (Version::default(), Version::V26_3);
        assert_eq!([0, 1, 2, 134].map(|i| old.play_packet(i)), [0, 1, 3, 135]);
        assert_eq!([7, 8, 16].map(|i| old.menu(i)), [7, 9, 17]);
        assert_eq!([44, 45, 121].map(|i| old.component(i)), [44, 46, 122]);
        assert_eq!([2, 45, 134].map(|i| new.play_packet(i)), [2, 45, 134]);
        assert_eq!(Version::of_protocol(778).map(|v| v.name()), Some("26.4"));
        assert_eq!(Version::of_protocol(776), None);
    }
}
