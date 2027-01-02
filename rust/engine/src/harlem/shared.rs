//! One copy of the roads for all bots of this process. The server tells every bot the number of the newest revision, and
//! one of them asks for what changed: 512 bots on a network of 100 km would fetch megabytes each after every change.

use super::model::{RoadDb, Status, P};
use super::router::Router;
use anyhow::Result;
use serde_json::Value;
use std::collections::HashMap;
use std::sync::{Arc, Mutex, OnceLock, RwLock};
use std::time::{Duration, Instant};

/// Time for a click on a door to get to the server and back, before another bot clicks it.
const DOOR_TURNS: Duration = Duration::from_millis(1500);

/// A question without an answer for so long is asked again, by any bot (the one that asked may be gone).
const ASK_AGAIN: Duration = Duration::from_secs(10);

pub struct Shared {
    router: RwLock<Arc<Router>>,
    state: Mutex<State>,
    /// When a bot of this process last clicked a door.
    doors: Mutex<HashMap<(P, bool), Instant>>,
}

struct State {
    /// The revision of the copy here, -1: none yet.
    have: i64,
    /// The newest one the server has told of.
    newest: i64,
    asked: Option<Instant>,
}

pub fn shared() -> &'static Shared {
    static ALL: OnceLock<Shared> = OnceLock::new();
    ALL.get_or_init(Shared::new)
}

impl Shared {
    fn new() -> Shared {
        Shared { router: RwLock::default(), state: Mutex::new(State { have: -1, newest: -1, asked: None }), doors: Mutex::default() }
    }

    pub fn router(&self) -> Arc<Router> {
        self.router.read().unwrap_or_else(|e| e.into_inner()).clone()
    }

    fn state(&self) -> std::sync::MutexGuard<'_, State> {
        self.state.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn put(&self, db: RoadDb) {
        let next = Arc::new(Router::new(Arc::new(db)));
        *self.router.write().unwrap_or_else(|e| e.into_inner()) = next;
    }

    pub fn announced(&self, revision: i64) {
        self.state().newest = revision;
    }

    /// What this bot should ask the server for: everything after this revision. Some for one bot at a time.
    pub fn to_ask(&self) -> Option<i64> {
        let mut s = self.state();
        if s.have == s.newest || s.asked.is_some_and(|t| t.elapsed() < ASK_AGAIN) {
            return None;
        }
        s.asked = Some(Instant::now());
        Some(s.have)
    }

    /// Whether this bot may click the door now. Four bots before one all clicked it in the same tick, twice open and twice
    /// shut, for good. (To close it is another turn than to open it: it clicks only what it sees open.)
    pub fn door_turn(&self, d: P, opens: bool) -> bool {
        let mut doors = self.doors.lock().unwrap_or_else(|e| e.into_inner());
        doors.retain(|_, t| t.elapsed() < DOOR_TURNS);
        if doors.contains_key(&(d, opens)) {
            return false;
        }
        doors.insert((d, opens), Instant::now());
        true
    }

    /// The whole database (`road_sync`).
    pub fn all(&self, body: &Value) -> Result<()> {
        let db = RoadDb::from_json(&body["db"])?;
        let mut s = self.state();
        s.have = body["revision"].as_i64().unwrap_or(db.revision);
        s.newest = s.newest.max(s.have);
        s.asked = None;
        self.put(db);
        Ok(())
    }

    /// One change (`road_delta`); it fits only on the revision before it.
    pub fn change(&self, body: &Value) -> Result<()> {
        let mut s = self.state();
        if body["from"].as_i64() != Some(s.have) {
            return Ok(());
        }
        let db = self.router().db().merged(body)?;
        s.have = db.revision;
        s.newest = s.newest.max(s.have);
        if s.have == s.newest {
            s.asked = None;
        }
        self.put(db);
        Ok(())
    }

    /// A bot of this process could not pass this piece: no other one tries before the server has spread the word. True when
    /// it was open until now.
    pub fn blocked(&self, carriageway: &str, segment: i32) -> bool {
        let _one_at_a_time = self.state();
        let mut db = (**self.router().db()).clone();
        for road in &mut db.roads {
            let Some(c) = road.carriageways.iter().position(|c| c.id == carriageway) else { continue };
            let Some(s) = Arc::make_mut(road).carriageways[c].segments.get_mut(segment as usize) else { return false };
            if s.status != Status::Open {
                return false;
            }
            s.status = Status::Degraded;
            self.put(db);
            return true;
        }
        false
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn road(id: &str) -> Value {
        json!({"id": id, "name": id, "roadClass": "STRASSE", "carriageways": [{"id": format!("{id}/0"),
            "vertices": [{"x": 0, "y": 64, "z": 0}, {"x": 300, "y": 64, "z": 0}]}]})
    }

    #[test]
    fn one_bot_asks_and_all_get_the_change() {
        let s = Shared::new();
        assert_eq!(s.to_ask(), None, "nothing announced");
        s.announced(7);
        assert_eq!(s.to_ask(), Some(-1));
        assert_eq!(s.to_ask(), None, "the second bot waits for the first one's answer");
        s.all(&json!({"revision": 7, "db": {"schema": 2, "roads": [road("a")]}})).unwrap();
        assert_eq!(s.to_ask(), None);
        s.announced(9);
        assert_eq!(s.to_ask(), Some(7));
        s.change(&json!({"from": 8, "revision": 9, "set": {"roads": [road("c")]}})).unwrap();
        assert_eq!(s.router().db().roads.len(), 1, "one that does not fit is left alone");
        s.change(&json!({"from": 7, "revision": 8, "set": {"roads": [road("b")]}})).unwrap();
        s.change(&json!({"from": 8, "revision": 9, "set": {}, "removed": {"roads": ["a"]}})).unwrap();
        assert_eq!(s.router().db().roads.iter().map(|r| r.id.as_str()).collect::<Vec<_>>(), ["b"]);
        assert_eq!(s.to_ask(), None);
        assert!(s.door_turn(P::new(1, 2, 3), true) && !s.door_turn(P::new(1, 2, 3), true) && s.door_turn(P::new(1, 2, 3), false));
        assert!(s.blocked("b/0", 0) && !s.blocked("b/0", 0) && !s.blocked("x/0", 0));
    }
}
