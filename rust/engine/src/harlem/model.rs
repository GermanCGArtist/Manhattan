//! The road database, as Java's `RoadDb` writes it (schema 2).

use serde::de::{DeserializeOwned, Deserializer};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::{BTreeSet, HashSet};
use std::sync::Arc;

pub const SCHEMA: i32 = 2;
pub const OVERWORLD: &str = "minecraft:overworld";

/// A missing, null or unknown value is the default, as it is for Java (Gson gives null, `normalize` fills it in).
fn lossy<'de, D: Deserializer<'de>, T: DeserializeOwned + Default>(d: D) -> Result<T, D::Error> {
    Ok(serde_json::from_value(Value::deserialize(d)?).unwrap_or_default())
}

fn or_default<'de, D: Deserializer<'de>, T: Deserialize<'de> + Default>(d: D) -> Result<T, D::Error> {
    Ok(Option::<T>::deserialize(d)?.unwrap_or_default())
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum RoadClass {
    Autobahn,
    Bundesstrasse,
    #[default]
    Strasse,
    Path,
}

impl RoadClass {
    /// Autobahn and Bundesstrasse are only joined at points; a Strasse also along the way where it is open.
    pub fn joins_along(self) -> bool {
        self == RoadClass::Strasse
    }

    pub fn default_flags(self) -> Flags {
        Flags { allow_fighting: matches!(self, RoadClass::Strasse | RoadClass::Path), ..Flags::default() }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "UPPERCASE")]
pub enum Status {
    #[default]
    Open,
    Degraded,
    Maintenance,
    Closed,
}

impl Status {
    pub fn routable(self) -> bool {
        self == Status::Open
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "UPPERCASE")]
pub enum AccessKind {
    On,
    Off,
    #[default]
    Both,
}

impl AccessKind {
    pub fn entry(self) -> bool {
        self != AccessKind::Off
    }

    pub fn exit(self) -> bool {
        self != AccessKind::On
    }
}

/// A block position (feet).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord, Default, Serialize, Deserialize)]
#[serde(default)]
pub struct P {
    pub x: i32,
    pub y: i32,
    pub z: i32,
}

impl P {
    pub const fn new(x: i32, y: i32, z: i32) -> P {
        P { x, y, z }
    }

    pub fn dist(self, o: P) -> f64 {
        let (dx, dy, dz) = (self.x as f64 - o.x as f64, self.y as f64 - o.y as f64, self.z as f64 - o.z as f64);
        (dx * dx + dy * dy + dz * dz).sqrt()
    }

    pub fn dist_xz(self, o: P) -> f64 {
        let (dx, dz) = (self.x as f64 - o.x as f64, self.z as f64 - o.z as f64);
        (dx * dx + dz * dz).sqrt()
    }

    pub fn text(self) -> String {
        format!("{} {} {}", self.x, self.y, self.z)
    }

    pub fn tuple(self) -> (i32, i32, i32) {
        (self.x, self.y, self.z)
    }
}

impl From<(i32, i32, i32)> for P {
    fn from(p: (i32, i32, i32)) -> P {
        P::new(p.0, p.1, p.2)
    }
}

/// What a bot may do on a road. On the road the road decides; off it the job's own settings apply.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Flags {
    pub allow_break: bool,
    pub allow_place: bool,
    pub allow_fighting: bool,
    /// Below this health (half hearts) a bot that may not fight leaves at the next exit.
    pub leave_below_health: i32,
}

impl Default for Flags {
    fn default() -> Self {
        Flags { allow_break: false, allow_place: false, allow_fighting: false, leave_below_health: 8 }
    }
}

#[derive(Debug, Clone, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Segment {
    pub width: i32,
    pub headroom: i32,
    #[serde(deserialize_with = "lossy")]
    pub status: Status,
    /// No getting on or off along this piece (a bridge, a tunnel, walled).
    pub no_access: bool,
    /// Damage a bot saw here: still usable, but dearer.
    #[serde(deserialize_with = "or_default")]
    pub damage: String,
}

impl Default for Segment {
    fn default() -> Self {
        Segment { width: 3, headroom: 3, status: Status::Open, no_access: false, damage: String::new() }
    }
}

#[derive(Debug, Clone, PartialEq, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Carriageway {
    #[serde(deserialize_with = "or_default")]
    pub id: String,
    pub one_way: bool,
    #[serde(deserialize_with = "or_default")]
    pub vertices: Vec<P>,
    /// `segments[i]` lies between the vertices i and i + 1.
    #[serde(deserialize_with = "or_default")]
    pub segments: Vec<Segment>,
}

impl Carriageway {
    fn normalize(&mut self) {
        let want = self.vertices.len().saturating_sub(1);
        self.segments.truncate(want);
        while self.segments.len() < want {
            let mut s = self.segments.last().cloned().unwrap_or_default();
            s.status = Status::Open;
            self.segments.push(s);
        }
    }
}

#[derive(Debug, Clone, PartialEq, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct AccessPoint {
    pub carriageway: Option<String>,
    pub vertex: i32,
    #[serde(deserialize_with = "lossy")]
    pub kind: AccessKind,
    /// Where a bot leaves the road onto open ground; none = at the vertex itself.
    pub pos: Option<P>,
}

#[derive(Debug, Clone, PartialEq, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Road {
    #[serde(deserialize_with = "or_default")]
    pub id: String,
    #[serde(deserialize_with = "or_default")]
    pub name: String,
    #[serde(deserialize_with = "lossy")]
    pub road_class: RoadClass,
    #[serde(deserialize_with = "or_default")]
    pub dimension: String,
    #[serde(deserialize_with = "lossy")]
    pub status: Status,
    /// (left out: nothing allowed; null: what the class allows. Java reads it the same way)
    #[serde(rename = "flags", default = "no_flags")]
    raw_flags: Option<Flags>,
    #[serde(skip)]
    pub flags: Flags,
    #[serde(deserialize_with = "or_default")]
    pub carriageways: Vec<Carriageway>,
    #[serde(deserialize_with = "or_default")]
    pub access: Vec<AccessPoint>,
    /// Doors on the way (the lower half's block).
    #[serde(deserialize_with = "or_default")]
    pub doors: Vec<P>,
}

fn no_flags() -> Option<Flags> {
    Some(Flags::default())
}

impl Road {
    pub fn carriageway(&self, id: &str) -> Option<&Carriageway> {
        self.carriageways.iter().find(|c| c.id == id)
    }

    fn normalize(&mut self) {
        self.flags = self.raw_flags.unwrap_or_else(|| self.road_class.default_flags());
        if self.dimension.trim().is_empty() {
            self.dimension = OVERWORLD.into();
        }
        self.carriageways.iter_mut().for_each(Carriageway::normalize);
        let sizes: Vec<(String, usize)> = self.carriageways.iter().map(|c| (c.id.clone(), c.vertices.len())).collect();
        self.access.retain_mut(|a| {
            let Some(n) = sizes.iter().find(|c| a.carriageway.as_ref() == Some(&c.0)).map(|c| c.1) else {
                return false;
            };
            a.vertex = a.vertex.min(n as i32 - 1).max(0);
            true
        });
    }
}

/// A place on a carriageway.
#[derive(Debug, Clone, PartialEq, Eq, Hash, PartialOrd, Ord, Default, Deserialize)]
#[serde(default)]
pub struct Ref {
    #[serde(deserialize_with = "or_default")]
    pub carriageway: String,
    pub vertex: i32,
}

/// An at-grade crossing: a bot may turn from any member onto any other.
#[derive(Debug, Clone, PartialEq, Default, Deserialize)]
#[serde(default)]
pub struct Junction {
    #[serde(deserialize_with = "or_default")]
    pub id: String,
    #[serde(deserialize_with = "or_default")]
    pub members: Vec<Ref>,
}

/// A ramp or connector from one carriageway to another.
#[derive(Debug, Clone, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Link {
    #[serde(deserialize_with = "or_default")]
    pub id: String,
    pub from: Option<Ref>,
    pub to: Option<Ref>,
    pub one_way: bool,
    #[serde(deserialize_with = "or_default")]
    pub path: Vec<P>,
    pub width: i32,
    #[serde(deserialize_with = "lossy")]
    pub status: Status,
}

impl Default for Link {
    fn default() -> Self {
        Link { id: String::new(), from: None, to: None, one_way: true, path: Vec::new(), width: 3, status: Status::Open }
    }
}

/// A place paths lead to: one block, or (an area) a box.
#[derive(Debug, Clone, PartialEq, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Destination {
    #[serde(deserialize_with = "or_default")]
    pub id: String,
    #[serde(deserialize_with = "or_default")]
    pub dimension: String,
    pub pos: Option<P>,
    pub corner: Option<P>,
    #[serde(deserialize_with = "or_default")]
    pub ends: Vec<Ref>,
}

impl Destination {
    /// True when `p` is this place: in the area, or within `reach` blocks of the block.
    pub fn covers(&self, p: P, reach: f64) -> bool {
        let Some(a) = self.pos else { return false };
        let Some(b) = self.corner else { return a.dist(p) <= reach };
        let within = |v: i32, a: i32, b: i32| v >= a.min(b) && v <= a.max(b);
        within(p.x, a.x, b.x) && within(p.y, a.y, b.y) && within(p.z, a.z, b.z)
    }
}

/// Junction members farther apart than this are a mistake: the junction is ignored.
const JUNCTION_MAX: f64 = 8.0;

/// The roads are shared with the copies a change makes: one change to a 100 km network copies one road.
#[derive(Debug, Clone, Default, Deserialize)]
#[serde(default)]
pub struct RoadDb {
    pub schema: i32,
    pub revision: i64,
    #[serde(deserialize_with = "roads")]
    pub roads: Vec<Arc<Road>>,
    #[serde(deserialize_with = "or_default")]
    pub junctions: Vec<Junction>,
    #[serde(deserialize_with = "or_default")]
    pub links: Vec<Link>,
    #[serde(deserialize_with = "or_default")]
    pub destinations: Vec<Destination>,
}

fn roads<'de, D: Deserializer<'de>>(d: D) -> Result<Vec<Arc<Road>>, D::Error> {
    let all = Option::<Vec<Road>>::deserialize(d)?.unwrap_or_default();
    Ok(all.into_iter().map(|mut r| {
        r.normalize();
        Arc::new(r)
    }).collect())
}

impl RoadDb {
    pub fn from_json(v: &Value) -> serde_json::Result<RoadDb> {
        let mut db = RoadDb::deserialize(v)?;
        db.schema = SCHEMA;
        db.normalize_parts();
        let mut seen: HashSet<BTreeSet<Ref>> = HashSet::new();
        db.junctions.retain(|j| seen.insert(j.members.iter().cloned().collect()));
        let sound: Vec<bool> = db.junctions.iter().map(|j| db.junction_sound(j)).collect();
        let mut i = 0;
        db.junctions.retain(|_| {
            i += 1;
            sound[i - 1]
        });
        Ok(db)
    }

    fn normalize_parts(&mut self) {
        self.links.retain(|l| l.from.is_some() && l.to.is_some());
        for d in &mut self.destinations {
            if d.dimension.trim().is_empty() {
                d.dimension = OVERWORLD.into();
            }
        }
        self.destinations.retain(|d| !d.id.is_empty() && d.pos.is_some());
    }

    pub fn road(&self, id: &str) -> Option<&Arc<Road>> {
        self.roads.iter().find(|r| r.id == id)
    }

    pub fn carriageway(&self, id: &str) -> Option<&Carriageway> {
        self.roads.iter().find_map(|r| r.carriageway(id))
    }

    fn pos_of(&self, r: &Ref) -> Option<P> {
        self.carriageway(&r.carriageway)?.vertices.get(usize::try_from(r.vertex).ok()?).copied()
    }

    /// True when the junction's members lie close together.
    pub fn junction_sound(&self, j: &Junction) -> bool {
        let at: Vec<P> = j.members.iter().filter_map(|m| self.pos_of(m)).collect();
        at.iter().all(|a| at.iter().all(|b| a.dist(*b) <= JUNCTION_MAX))
    }

    /// This database with a `road_delta` put in.
    pub fn merged(&self, delta: &Value) -> serde_json::Result<RoadDb> {
        let mut next = self.clone();
        let gone = |part: &str| -> HashSet<String> {
            let ids = delta["removed"][part].as_array();
            ids.into_iter().flatten().filter_map(|v| v.as_str().map(String::from)).collect()
        };
        let (roads, junctions, links, destinations) = (gone("roads"), gone("junctions"), gone("links"), gone("destinations"));
        next.roads.retain(|r| !roads.contains(&r.id));
        next.junctions.retain(|j| !junctions.contains(&j.id));
        next.links.retain(|l| !links.contains(&l.id));
        next.destinations.retain(|d| !destinations.contains(&d.id));
        let mut set = RoadDb::deserialize(if delta["set"].is_object() { delta["set"].clone() } else { serde_json::json!({}) })?;
        set.normalize_parts();
        put(&mut next.roads, set.roads, |r| r.id.as_str());
        put(&mut next.junctions, set.junctions, |j| j.id.as_str());
        put(&mut next.links, set.links, |l| l.id.as_str());
        put(&mut next.destinations, set.destinations, |d| d.id.as_str());
        for s in delta["segments"].as_array().into_iter().flatten() {
            let (road, cw) = (s["road"].as_str().unwrap_or(""), s["carriageway"].as_str().unwrap_or(""));
            let Some(road) = next.roads.iter_mut().find(|r| r.id == road) else { continue };
            let Some(i) = s["segment"].as_u64() else { continue };
            let Some(cw) = Arc::make_mut(road).carriageways.iter_mut().find(|c| c.id == cw) else { continue };
            let Some(seg) = cw.segments.get_mut(i as usize) else { continue };
            if let Ok(st) = Status::deserialize(&s["status"]) {
                seg.status = st;
            }
            if let Some(d) = s["damage"].as_str() {
                seg.damage = d.into();
            }
        }
        next.revision = delta["revision"].as_i64().unwrap_or(self.revision);
        Ok(next)
    }
}

/// Replaces by id, or adds at the end.
fn put<T>(all: &mut Vec<T>, new: Vec<T>, id: impl Fn(&T) -> &str) {
    for n in new {
        match all.iter().position(|o| id(o) == id(&n)) {
            Some(i) => all[i] = n,
            None => all.push(n),
        }
    }
}
