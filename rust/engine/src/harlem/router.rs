//! Java's `HarlemRouter`, step for step: the same nodes in the same order, the same costs, the same legs. It never looks at
//! terrain: open ground is priced as straight-line distance, roads as their length times their class factor.
//!
//! One router serves every bot of the process. It never changes: a new revision of the roads gets a new one.

use super::model::*;
use manhattan_core::work::Box3;
use std::cmp::Ordering;
use std::collections::{BTreeMap, BinaryHeap, HashMap, HashSet, VecDeque};
use std::sync::Arc;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Mode {
    Auto,
    #[cfg_attr(not(test), allow(dead_code))]
    Always,
    Never,
}

/// How to decide; the defaults are those of the client's `harlem.json`.
#[derive(Debug, Clone)]
pub struct Settings {
    pub mode: Mode,
    pub offroad: f64,
    pub autobahn_factor: f64,
    pub bundes_factor: f64,
    pub strasse_factor: f64,
    pub path_factor: f64,
    pub link_factor: f64,
    /// Turning at a junction costs this much (blocks).
    pub junction_cost: f64,
    /// Entries and exits farther than this from the start or goal are not considered.
    pub max_approach: i32,
    /// Shorter trips never use roads (a destination's path they do).
    pub min_trip: i32,
    /// In AUTO, the road must be at least this much cheaper than walking straight.
    pub min_saving: f64,
    pub per_carriageway: usize,
    pub autobahn: bool,
    pub bundesstrasse: bool,
    pub strasse: bool,
    pub dimension: String,
}

impl Default for Settings {
    fn default() -> Self {
        Settings {
            mode: Mode::Auto,
            offroad: 2.5,
            autobahn_factor: 0.55,
            bundes_factor: 0.70,
            strasse_factor: 0.85,
            path_factor: 0.90,
            link_factor: 0.70,
            junction_cost: 4.0,
            max_approach: 256,
            min_trip: 128,
            min_saving: 0.15,
            per_carriageway: 2,
            autobahn: true,
            bundesstrasse: true,
            strasse: true,
            dimension: OVERWORLD.into(),
        }
    }
}

impl Settings {
    fn factor(&self, c: RoadClass) -> f64 {
        match c {
            RoadClass::Autobahn => self.autobahn_factor,
            RoadClass::Bundesstrasse => self.bundes_factor,
            RoadClass::Strasse => self.strasse_factor,
            RoadClass::Path => self.path_factor,
        }
    }

    fn allows(&self, c: RoadClass) -> bool {
        match c {
            RoadClass::Autobahn => self.autobahn,
            RoadClass::Bundesstrasse => self.bundesstrasse,
            RoadClass::Strasse => self.strasse,
            RoadClass::Path => false, // only trips to or from its destination use a path
        }
    }
}

// ---------------------------------------------------------------------- the plan

/// One straight piece of a ride.
#[derive(Debug, Clone, PartialEq)]
pub struct Piece {
    /// The carriageway's id, or the link's for a connector.
    pub carriageway: String,
    /// On the carriageway, -1 for a link or junction connector.
    pub segment: i32,
    pub width: i32,
    pub headroom: i32,
    pub flags: Flags,
    /// The bot may leave the road at the end of this piece.
    pub exit_here: bool,
    /// A bridge, tunnel or walled piece: the bot stays within the road's own width.
    pub closed_off: bool,
}

/// Follow `points`, staying inside the corridor of each piece (one per pair of points).
#[derive(Debug, Clone, PartialEq)]
pub struct Ride {
    pub road: String,
    pub name: String,
    pub points: Vec<P>,
    pub pieces: Vec<Piece>,
}

#[derive(Debug, Clone, PartialEq)]
pub enum Leg {
    /// Over open ground.
    Walk(P),
    Ride(Arc<Ride>),
    /// The last leg: the trip's own goal.
    Goal,
}

#[derive(Debug, Clone)]
pub struct Plan {
    pub use_road: bool,
    pub legs: Vec<Leg>,
    pub road_cost: f64,
    pub direct_cost: f64,
    pub reason: String,
}

impl Plan {
    fn direct(road_cost: f64, direct_cost: f64, reason: impl Into<String>) -> Plan {
        Plan { use_road: false, legs: Vec::new(), road_cost, direct_cost, reason: reason.into() }
    }

    /// "walk to 1 2 3 > A1 1234 blocks > goal"
    pub fn summary(&self) -> String {
        if !self.use_road {
            return format!("direct ({})", self.reason);
        }
        let parts = self.legs.iter().map(|l| match l {
            Leg::Walk(p) => format!("walk to {}", p.text()),
            Leg::Ride(r) => format!("{} {} blocks", r.name, round(length(&r.points))),
            Leg::Goal => "goal".into(),
        });
        parts.collect::<Vec<_>>().join(" > ")
    }
}

pub fn length(pts: &[P]) -> f64 {
    pts.windows(2).map(|w| w[0].dist(w[1])).sum()
}

/// Java's `Math.round`.
fn round(v: f64) -> i64 {
    (v + 0.5).floor() as i64
}

/// Where along a→b (0..1) the point nearest to p lies, in the XZ plane.
pub fn project(p: P, a: P, b: P) -> f64 {
    let (dx, dz) = (b.x as f64 - a.x as f64, b.z as f64 - a.z as f64);
    let l2 = dx * dx + dz * dz;
    if l2 < 1e-9 {
        return 0.0;
    }
    (((p.x as f64 - a.x as f64) * dx + (p.z as f64 - a.z as f64) * dz) / l2).clamp(0.0, 1.0)
}

pub fn lerp(a: P, b: P, t: f64) -> P {
    let on = |a: i32, b: i32| round(a as f64 + (b as f64 - a as f64) * t) as i32;
    P::new(on(a.x, b.x), on(a.y, b.y), on(a.z, b.z))
}

// ---------------------------------------------------------------------- the graph

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Kind {
    Ride,
    Junction,
    Link,
    Approach,
    Leave,
}

/// `index` is the vertex on its carriageway, -1 where another road meets a piece between two.
#[derive(Debug, Clone, Copy)]
struct Node {
    pos: P,
    cw: usize,
    index: i32,
}

/// What a ridden edge belongs to.
#[derive(Debug, Clone, Copy)]
enum Way {
    Cw(usize),
    Junction(usize),
    Link(usize),
    Touch,
    None,
}

#[derive(Debug, Clone, Copy)]
struct Edge {
    to: usize,
    kind: Kind,
    /// Blocks; the cost comes from the query's settings.
    length: f64,
    road: usize,
    way: Way,
    segment: i32,
    width: i32,
    headroom: i32,
    walk_target: Option<P>,
    via: Option<P>,
}

/// A carriageway: which one of which road, and its first node.
#[derive(Debug, Clone, Copy)]
struct Cw {
    road: usize,
    at: usize,
    first: usize,
}

#[derive(Debug, Clone, Copy)]
struct Split {
    segment: usize,
    t: f64,
    pos: P,
    other: usize,
}

/// A place where a trip may join or leave the network: a node, or a point between two (`proj`).
#[derive(Debug, Clone, Copy)]
struct Cand {
    node: usize,
    walk: f64,
    walk_target: P,
    via: Option<P>,
    cw: usize,
    segment: usize,
    t: f64,
    proj: Option<P>,
}

/// Where a bot stands on a piece of road: `t` along it, at `at` on the centreline.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Standing {
    cw: usize,
    pub segment: usize,
    t: f64,
    pub at: P,
}

impl Standing {
    fn cand(&self) -> Cand {
        Cand { node: 0, walk: 0.0, walk_target: self.at, via: None, cw: self.cw, segment: self.segment, t: self.t, proj: Some(self.at) }
    }
}

/// One way off a closed-off piece, along the road to the next place a bot may leave it.
#[derive(Debug, Clone, PartialEq)]
pub struct Escape {
    pub ride: Ride,
    pub with_traffic: bool,
    /// Along the order of the carriageway's vertices.
    pub forward: bool,
}

/// A way over paths alone, between a place outside and a destination.
struct PathRide {
    outer: Option<usize>,
    cost: f64,
    legs: Vec<Leg>,
}

struct PathTree {
    cost: Vec<f64>,
    from: Vec<Option<(usize, Edge)>>,
}

#[derive(PartialEq)]
struct Open(f64, usize);

impl Eq for Open {}

impl Ord for Open {
    fn cmp(&self, o: &Self) -> Ordering {
        o.0.total_cmp(&self.0).then(o.1.cmp(&self.1))
    }
}

impl PartialOrd for Open {
    fn partial_cmp(&self, o: &Self) -> Option<Ordering> {
        Some(self.cmp(o))
    }
}

/// Roads closer than this (blocks, sideways) where one's vertex meets the other connect by themselves.
const TOUCH: f64 = 2.0;
/// ... and at most this far apart in height (a bridge over a road is not a crossing).
const TOUCH_Y: f64 = 2.0;
/// A route that rides less road than this (blocks) is not taken.
const MIN_RIDE: f64 = 16.0;
/// How much dearer a piece with reported damage is.
const DAMAGE_FACTOR: f64 = 1.5;
/// A bot this close to a door, chest or bed has come from it.
const DEST_REACH: f64 = 4.0;
const PATH_TRIES: usize = 4;
/// Nor does a shorter trip take a path.
const PATH_STEPS: f64 = 5.0;
const CELL: i32 = 64;
const INF: f64 = f64::INFINITY;

#[derive(Default)]
pub struct Router {
    db: Arc<RoadDb>,
    nodes: Vec<Node>,
    adj: Vec<Vec<Edge>>,
    cws: Vec<Cw>,
    cw_by_id: HashMap<String, usize>,
    damaged: HashSet<(usize, i32)>,
    /// Every piece (carriageway, segment) by map cell, in the database's order.
    grid: HashMap<(i32, i32), Vec<(usize, usize)>>,
    /// Connected paths share a number (by road).
    path_group: HashMap<usize, usize>,
}

impl Router {
    pub fn new(db: Arc<RoadDb>) -> Router {
        let mut r = Router { db, ..Router::default() };
        r.build();
        r
    }

    pub fn db(&self) -> &Arc<RoadDb> {
        &self.db
    }

    fn road(&self, r: usize) -> &Road {
        &self.db.roads[r]
    }

    fn cw(&self, c: usize) -> &Carriageway {
        let w = self.cws[c];
        &self.db.roads[w.road].carriageways[w.at]
    }

    fn road_of(&self, node: usize) -> usize {
        self.cws[self.nodes[node].cw].road
    }

    fn node_of(&self, r: &Ref) -> Option<usize> {
        let c = *self.cw_by_id.get(&r.carriageway)?;
        let i = usize::try_from(r.vertex).ok()?;
        (i < self.cw(c).vertices.len()).then(|| self.cws[c].first + i)
    }

    fn index_piece(&mut self, c: usize, segment: usize) {
        let cw = self.cw(c);
        let (a, b) = (cw.vertices[segment], cw.vertices[segment + 1]);
        // Sampled every 16 blocks; each sample reaches far enough that no position beside the road is missed.
        let reach = 8 + 4.max(cw.segments[segment].width + 2);
        let n = ((a.dist_xz(b) / 16.0).ceil() as i32).max(1);
        for k in 0..=n {
            let q = lerp(a, b, k as f64 / n as f64);
            for cx in (q.x - reach).div_euclid(CELL)..=(q.x + reach).div_euclid(CELL) {
                for cz in (q.z - reach).div_euclid(CELL)..=(q.z + reach).div_euclid(CELL) {
                    let l = self.grid.entry((cx, cz)).or_default();
                    if l.last() != Some(&(c, segment)) {
                        l.push((c, segment));
                    }
                }
            }
        }
    }

    /// The pieces that may pass within a few blocks of `p`, in the database's order.
    fn pieces_near(&self, p: P) -> &[(usize, usize)] {
        self.grid.get(&(p.x.div_euclid(CELL), p.z.div_euclid(CELL))).map_or(&[], |l| l)
    }

    fn build(&mut self) {
        let db = self.db.clone();
        for (ri, r) in db.roads.iter().enumerate() {
            for (at, c) in r.carriageways.iter().enumerate() {
                let ci = self.cws.len();
                self.cws.push(Cw { road: ri, at, first: self.nodes.len() });
                self.cw_by_id.insert(c.id.clone(), ci);
                for i in 0..c.segments.len() {
                    self.index_piece(ci, i);
                }
                for (i, v) in c.vertices.iter().enumerate() {
                    self.nodes.push(Node { pos: *v, cw: ci, index: i as i32 });
                    self.adj.push(Vec::new());
                }
            }
        }
        let splits = self.touches();
        for ci in 0..self.cws.len() {
            let Cw { road: ri, at, first } = self.cws[ci];
            let road = &db.roads[ri];
            let c = &road.carriageways[at];
            if !road.status.routable() {
                continue;
            }
            for (i, s) in c.segments.iter().enumerate() {
                if !s.status.routable() {
                    continue;
                }
                if !s.damage.is_empty() {
                    self.damaged.insert((ci, i as i32));
                }
                // The segment's own run, through the points where another road meets it.
                let mut on: Vec<Split> = splits.get(&ci).into_iter().flatten().filter(|s| s.segment == i).copied().collect();
                on.sort_by(|a, b| a.t.total_cmp(&b.t));
                let mut prev = first + i;
                for k in 0..=on.len() {
                    let b = if let Some(sp) = on.get(k) {
                        let b = self.nodes.len();
                        self.nodes.push(Node { pos: sp.pos, cw: ci, index: -1 });
                        self.adj.push(Vec::new());
                        self.connect(b, sp.other);
                        self.connect(sp.other, b);
                        b
                    } else {
                        first + i + 1
                    };
                    let length = self.nodes[prev].pos.dist(self.nodes[b].pos);
                    let e = Edge { to: b, kind: Kind::Ride, length, road: ri, way: Way::Cw(ci), segment: i as i32, width: s.width, headroom: s.headroom, walk_target: None, via: None };
                    self.adj[prev].push(e);
                    if !c.one_way {
                        self.adj[b].push(Edge { to: prev, ..e });
                    }
                    prev = b;
                }
            }
        }
        for (ji, j) in db.junctions.iter().enumerate() {
            if !db.junction_sound(j) {
                continue;
            }
            for (fi, from) in j.members.iter().enumerate() {
                let Some(a) = self.node_of(from) else { continue };
                for (ti, to) in j.members.iter().enumerate() {
                    let Some(b) = self.node_of(to) else { continue };
                    if fi == ti || a == b || !self.open(a) || !self.open(b) {
                        continue;
                    }
                    let (length, road) = (self.nodes[a].pos.dist(self.nodes[b].pos), self.road_of(b));
                    self.adj[a].push(Edge { to: b, kind: Kind::Junction, length, road, way: Way::Junction(ji), segment: -1, width: 3, headroom: 3, walk_target: None, via: None });
                }
            }
        }
        for (li, l) in db.links.iter().enumerate() {
            let (Some(from), Some(to)) = (&l.from, &l.to) else { continue };
            let (Some(a), Some(b)) = (self.node_of(from), self.node_of(to)) else { continue };
            if !l.status.routable() || !self.open(a) || !self.open(b) {
                continue;
            }
            let mut pts = vec![self.nodes[a].pos];
            pts.extend(&l.path);
            pts.push(self.nodes[b].pos);
            let e = Edge { to: b, kind: Kind::Link, length: length(&pts), road: self.road_of(a), way: Way::Link(li), segment: -1, width: l.width, headroom: 3, walk_target: None, via: None };
            self.adj[a].push(e);
            if !l.one_way {
                let road = self.road_of(b);
                self.adj[b].push(Edge { to: a, road, ..e });
            }
        }
        self.group_paths();
    }

    fn open(&self, node: usize) -> bool {
        self.road(self.road_of(node)).status.routable()
    }

    /// Numbers the connected sets of paths.
    fn group_paths(&mut self) {
        let mut group = 0;
        for v in 0..self.nodes.len() {
            if !self.is_path(v) || self.path_group.contains_key(&self.road_of(v)) {
                continue;
            }
            group += 1;
            let (mut todo, mut seen) = (VecDeque::from([v]), HashSet::from([v]));
            while let Some(u) = todo.pop_front() {
                self.path_group.insert(self.road_of(u), group);
                for e in &self.adj[u] {
                    if self.is_path(e.to) && seen.insert(e.to) {
                        todo.push_back(e.to);
                    }
                }
            }
        }
    }

    fn is_path(&self, node: usize) -> bool {
        self.road(self.road_of(node)).road_class == RoadClass::Path
    }

    /// Roads that touch connect without a junction. Autobahns never do (only through links). Returns the places where a
    /// piece is split; vertices that meet are joined here.
    fn touches(&mut self) -> HashMap<usize, Vec<Split>> {
        let db = self.db.clone();
        let mut splits: HashMap<usize, Vec<Split>> = HashMap::new();
        let mut joined: HashSet<(usize, usize)> = HashSet::new();
        for vn in 0..self.nodes.len() {
            let Node { pos: v, cw: ca, .. } = self.nodes[vn];
            let ra = self.cws[ca].road;
            if db.roads[ra].road_class == RoadClass::Autobahn {
                continue;
            }
            for (cb, i) in self.pieces_near(v).to_vec() {
                let Cw { road: rb, at, first } = self.cws[cb];
                let road = &db.roads[rb];
                if rb == ra || road.road_class == RoadClass::Autobahn || road.dimension != db.roads[ra].dimension {
                    continue;
                }
                let c = &road.carriageways[at];
                let (a, b) = (c.vertices[i], c.vertices[i + 1]);
                let (dx, dz) = (b.x as f64 - a.x as f64, b.z as f64 - a.z as f64);
                let l2 = dx * dx + dz * dz;
                let t = if l2 == 0.0 { 0.0 } else { (((v.x as f64 - a.x as f64) * dx + (v.z as f64 - a.z as f64) * dz) / l2).clamp(0.0, 1.0) };
                let (px, pz, py) = (a.x as f64 + t * dx, a.z as f64 + t * dz, a.y as f64 + t * (b.y as f64 - a.y as f64));
                if (v.x as f64 - px).hypot(v.z as f64 - pz) > TOUCH || (v.y as f64 - py).abs() > TOUCH_Y {
                    continue;
                }
                let len = l2.sqrt();
                let other = if t * len <= 1.5 {
                    first + i
                } else if (1.0 - t) * len <= 1.5 {
                    first + i + 1
                } else {
                    let pos = P::new(round(px) as i32, round(py) as i32, round(pz) as i32);
                    splits.entry(cb).or_default().push(Split { segment: i, t, pos, other: vn });
                    continue;
                };
                if joined.insert((vn.min(other), vn.max(other))) {
                    self.connect(vn, other);
                    self.connect(other, vn);
                }
            }
        }
        splits
    }

    /// A crossing from node `a` onto node `b`'s road (only between open roads).
    fn connect(&mut self, a: usize, b: usize) {
        if !self.open(a) || !self.open(b) {
            return;
        }
        let (length, road) = (self.nodes[a].pos.dist(self.nodes[b].pos), self.road_of(b));
        self.adj[a].push(Edge { to: b, kind: Kind::Junction, length, road, way: Way::Touch, segment: -1, width: 3, headroom: 3, walk_target: None, via: None });
    }

    // ------------------------------------------------------------------ queries

    /// Plans a trip from `start` to `goal` (both feet positions).
    pub fn route(&self, start: P, goal: P, s: &Settings) -> Plan {
        if s.mode != Mode::Never && !self.path_group.is_empty() {
            if let Some(p) = self.path_route(start, goal, s) {
                return p;
            }
        }
        self.road_route(start, goal, s, false, false)
    }

    fn piece_open(&self, cw: usize, segment: usize) -> bool {
        self.road(self.cws[cw].road).status.routable() && self.cw(cw).segments[segment].status.routable()
    }

    /// A trip over the roads alone. A start on a closed-off piece always rides: there is no walking straight from a bridge.
    /// `join_start`, `join_goal`: it is a path's end, and a road that meets it there can be entered or left there.
    fn road_route(&self, start: P, goal: P, s: &Settings, join_start: bool, join_goal: bool) -> Plan {
        let direct = start.dist(goal);
        let direct_cost = direct * s.offroad;
        let straight = |reason: String| Plan::direct(INF, direct_cost, reason);
        if s.mode == Mode::Never {
            return straight("roads are off for this job".into());
        }
        let shut = self.closed_at(start, &s.dimension);
        let shut_road = shut.map(|st| self.cws[st.cw].road);
        if shut.is_none() && direct < s.min_trip as f64 {
            return straight(format!("short trip ({} blocks)", round(direct)));
        }
        if self.nodes.is_empty() {
            return straight("no roads".into());
        }
        let (mut entries, mut exits);
        if let Some(st) = shut {
            if !self.piece_open(st.cw, st.segment) {
                return straight(format!("standing on a closed piece of {}", self.road(self.cws[st.cw].road).name));
            }
            entries = vec![st.cand()];
            exits = self.candidates(goal, s, false, INF, shut_road);
        } else {
            entries = self.candidates(start, s, true, s.max_approach as f64, None);
            exits = self.candidates(goal, s, false, s.max_approach as f64, None);
            if join_start {
                entries.splice(0..0, self.joining(start, s));
            }
        }
        if join_goal {
            exits.splice(0..0, self.joining(goal, s));
        }
        if let Some(end) = self.closed_at(goal, &s.dimension) {
            let road = self.cws[end.cw].road;
            if self.piece_open(end.cw, end.segment) && (s.allows(self.road(road).road_class) || shut_road == Some(road)) {
                exits.insert(0, end.cand());
            }
        }
        if entries.is_empty() {
            return straight(format!("no road entry within {} blocks", s.max_approach));
        }
        if exits.is_empty() {
            return straight(format!("no road exit within {} blocks of the goal", s.max_approach));
        }

        // Virtual nodes after the graph's own: start, goal, then one per point between two vertices.
        let n = self.nodes.len();
        let (src, dst) = (n, n + 1);
        let mut extra_pos = vec![start, goal];
        let mut extra: HashMap<usize, Vec<Edge>> = HashMap::new();
        let ride = |c: &Cand, to: usize, length: f64| {
            let seg = &self.cw(c.cw).segments[c.segment];
            Edge { to, kind: Kind::Ride, length, road: self.cws[c.cw].road, way: Way::Cw(c.cw), segment: c.segment as i32, width: seg.width, headroom: seg.headroom, walk_target: None, via: None }
        };
        let walk = |to: usize, kind: Kind, length: f64, road: usize, walk_target: Option<P>, via: Option<P>| {
            Edge { to, kind, length, road, way: Way::None, segment: -1, width: 0, headroom: 0, walk_target, via }
        };
        let long = |c: &Cand| {
            let v = &self.cw(c.cw).vertices;
            v[c.segment].dist(v[c.segment + 1])
        };
        for c in &entries {
            let mut target = c.node;
            if let Some(proj) = c.proj {
                target = n + extra_pos.len();
                extra_pos.push(proj);
                let (len, first, one_way) = (long(c), self.cws[c.cw].first + c.segment, self.cw(c.cw).one_way);
                extra.entry(target).or_default().push(ride(c, first + 1, (1.0 - c.t) * len));
                if !one_way {
                    extra.entry(target).or_default().push(ride(c, first, c.t * len));
                }
                // Joining and leaving the same piece.
                for x in &exits {
                    let Some(xp) = x.proj else { continue };
                    if x.cw != c.cw || x.segment != c.segment || x.t < c.t && one_way {
                        continue;
                    }
                    let xi = n + extra_pos.len();
                    extra_pos.push(xp);
                    extra.entry(target).or_default().push(ride(c, xi, (x.t - c.t).abs() * len));
                    extra.entry(xi).or_default().push(walk(dst, Kind::Leave, x.walk, self.cws[c.cw].road, None, None));
                }
            }
            extra.entry(src).or_default().push(walk(target, Kind::Approach, c.walk, 0, Some(c.walk_target), None));
        }
        for c in &exits {
            let road = self.cws[c.cw].road;
            if let Some(proj) = c.proj {
                let xi = n + extra_pos.len();
                extra_pos.push(proj);
                let (len, first) = (long(c), self.cws[c.cw].first + c.segment);
                extra.entry(first).or_default().push(ride(c, xi, c.t * len));
                if !self.cw(c.cw).one_way {
                    extra.entry(first + 1).or_default().push(ride(c, xi, (1.0 - c.t) * len));
                }
                extra.entry(xi).or_default().push(walk(dst, Kind::Leave, c.walk, road, None, None));
            } else {
                extra.entry(c.node).or_default().push(walk(dst, Kind::Leave, c.walk, road, None, c.via));
            }
        }

        let total = n + extra_pos.len();
        let usable: Vec<bool> = (self.db.roads.iter().enumerate())
            .map(|(i, r)| (s.allows(r.road_class) || shut_road == Some(i)) && r.dimension == s.dimension)
            .collect();
        let mut dist = vec![INF; total];
        let mut from: Vec<Option<(usize, Edge)>> = vec![None; total];
        dist[src] = 0.0;
        let mut open = BinaryHeap::from([Open(0.0, src)]);
        while let Some(Open(d, u)) = open.pop() {
            if d > dist[u] {
                continue;
            }
            if u == dst {
                break;
            }
            let base: &[Edge] = self.adj.get(u).map_or(&[], |l| l);
            for e in base.iter().chain(extra.get(&u).into_iter().flatten()) {
                if !matches!(e.kind, Kind::Approach | Kind::Leave) && !usable[e.road] {
                    continue;
                }
                let nd = dist[u] + self.cost(e, s);
                if nd < dist[e.to] {
                    dist[e.to] = nd;
                    from[e.to] = Some((u, *e));
                    open.push(Open(nd, e.to));
                }
            }
        }
        let road_cost = dist[dst];
        if road_cost.is_infinite() {
            return straight("no open road connects start and goal".into());
        }
        if shut.is_none() && s.mode == Mode::Auto && road_cost > direct_cost * (1.0 - s.min_saving) {
            return Plan::direct(road_cost, direct_cost, format!("walking straight is cheaper ({} vs {})", round(direct_cost), round(road_cost)));
        }
        let legs = self.legs(start, &way_to(&from, dst), &extra_pos);
        let ridden: f64 = legs.iter().map(|l| if let Leg::Ride(r) = l { length(&r.points) } else { 0.0 }).sum();
        if shut.is_none() && ridden < MIN_RIDE {
            return Plan::direct(road_cost, direct_cost, format!("no road on the way ({} blocks of road)", round(ridden)));
        }
        Plan { use_road: true, legs, road_cost, direct_cost, reason: format!("road saves {}", round(direct_cost - road_cost)) }
    }

    /// The legs along `path` (each edge with its start node).
    fn legs(&self, start: P, path: &[(usize, Edge)], extra_pos: &[P]) -> Vec<Leg> {
        let n = self.nodes.len();
        let pos = |v: usize| if v < n { self.nodes[v].pos } else { extra_pos[v - n] };
        let mut legs = Vec::new();
        let mut ride: Option<(usize, Ride)> = None;
        let close = |legs: &mut Vec<Leg>, ride: &mut Option<(usize, Ride)>| {
            if let Some((_, r)) = ride.take() {
                legs.push(Leg::Ride(Arc::new(r)));
            }
        };
        for (from, e) in path {
            let (from, to) = (pos(*from), pos(e.to));
            match e.kind {
                Kind::Approach => {
                    if let Some(t) = e.walk_target.filter(|t| start.dist(*t) > 2.0) {
                        legs.push(Leg::Walk(t));
                    }
                }
                Kind::Leave => {
                    close(&mut legs, &mut ride);
                    if let Some(v) = e.via.filter(|v| to.dist(*v) > 2.0 && from.dist(*v) > 2.0) {
                        legs.push(Leg::Walk(v));
                    }
                    legs.push(Leg::Goal);
                }
                _ => {
                    if from == to {
                        continue;
                    }
                    if ride.as_ref().is_some_and(|r| r.0 != e.road) {
                        close(&mut legs, &mut ride);
                    }
                    let road = self.road(e.road);
                    let (_, r) = ride.get_or_insert_with(|| (e.road, Ride { road: road.id.clone(), name: road.name.clone(), points: vec![from], pieces: Vec::new() }));
                    r.points.push(to);
                    r.pieces.push(self.piece(e));
                }
            }
        }
        close(&mut legs, &mut ride);
        legs
    }

    fn piece(&self, e: &Edge) -> Piece {
        let road = self.road(e.road);
        let (carriageway, closed_off) = match e.way {
            Way::Cw(c) => (self.cw(c).id.clone(), self.cw(c).segments[e.segment as usize].no_access),
            Way::Junction(j) => (self.db.junctions[j].id.clone(), false),
            Way::Link(l) => (self.db.links[l].id.clone(), false),
            Way::Touch | Way::None => ("touch".into(), false),
        };
        let exit_here = road.road_class.joins_along() && e.segment >= 0 && !closed_off || self.nodes.get(e.to).is_some_and(|n| self.leave_at(n));
        Piece { carriageway, segment: e.segment, width: e.width.max(1), headroom: e.headroom.max(2), flags: road.flags, exit_here, closed_off }
    }

    /// A bot may step off the road at this node: an exit, the road's end, or an open stretch of Strasse beside it.
    fn leave_at(&self, node: &Node) -> bool {
        if self.exit_at(node) {
            return true;
        }
        if !self.road(self.cws[node.cw].road).road_class.joins_along() || node.index < 0 {
            return false;
        }
        let (segs, i) = (&self.cw(node.cw).segments, node.index as usize);
        i > 0 && !segs[i - 1].no_access || i < segs.len() && !segs[i].no_access
    }

    fn cost(&self, e: &Edge, s: &Settings) -> f64 {
        match e.kind {
            Kind::Ride => {
                let worn = matches!(e.way, Way::Cw(c) if self.damaged.contains(&(c, e.segment)));
                e.length * s.factor(self.road(e.road).road_class) * if worn { DAMAGE_FACTOR } else { 1.0 }
            }
            Kind::Junction => s.junction_cost + e.length,
            Kind::Link => e.length * s.link_factor,
            Kind::Approach | Kind::Leave => e.length * s.offroad,
        }
    }

    fn exit_at(&self, node: &Node) -> bool {
        let c = self.cw(node.cw);
        end_access(c, node.index, false)
            || self.road(self.cws[node.cw].road).access.iter().any(|a| a.carriageway.as_ref() == Some(&c.id) && a.vertex == node.index && a.kind.exit())
    }

    /// Entries near `p` (or exits): the nearest few per carriageway. `also`: this road too, whatever the settings say about
    /// its class (a bot has to get off it).
    fn candidates(&self, p: P, s: &Settings, entry: bool, limit: f64, also: Option<usize>) -> Vec<Cand> {
        let mut per_cw: BTreeMap<&str, Vec<Cand>> = BTreeMap::new();
        let mut ci = 0;
        for (ri, r) in self.db.roads.iter().enumerate() {
            let first_cw = ci;
            ci += r.carriageways.len();
            if !r.status.routable() || !s.allows(r.road_class) && also != Some(ri) || s.dimension != r.dimension {
                continue;
            }
            for a in &r.access {
                if if entry { !a.kind.entry() } else { !a.kind.exit() } {
                    continue;
                }
                let Some(k) = r.carriageways.iter().position(|c| a.carriageway.as_ref() == Some(&c.id)) else { continue };
                let c = &r.carriageways[k];
                let Some(v) = c.vertices.get(a.vertex as usize) else { continue };
                let at = a.pos.unwrap_or(*v);
                let walk = p.dist(at);
                if walk <= limit {
                    let (cw, node) = (first_cw + k, self.cws[first_cw + k].first + a.vertex as usize);
                    per_cw.entry(&c.id).or_default().push(Cand { node, walk, walk_target: at, via: a.pos, cw, segment: 0, t: 0.0, proj: None });
                }
            }
            for (k, c) in r.carriageways.iter().enumerate() {
                if c.vertices.len() < 2 {
                    continue;
                }
                let cw = first_cw + k;
                for idx in [0, c.vertices.len() - 1] {
                    let explicit = r.access.iter().any(|a| a.carriageway.as_ref() == Some(&c.id) && a.vertex == idx as i32);
                    let at = c.vertices[idx];
                    let walk = p.dist(at);
                    if !explicit && walk <= limit && end_access(c, idx as i32, entry) {
                        per_cw.entry(&c.id).or_default().push(Cand { node: self.cws[cw].first + idx, walk, walk_target: at, via: None, cw, segment: 0, t: 0.0, proj: None });
                    }
                }
                if !r.road_class.joins_along() {
                    continue;
                }
                let mut best: Option<Cand> = None;
                for (i, seg) in c.segments.iter().enumerate() {
                    if !seg.status.routable() || seg.no_access {
                        continue;
                    }
                    let (a, b) = (c.vertices[i], c.vertices[i + 1]);
                    let t = project(p, a, b);
                    let q = lerp(a, b, t);
                    let walk = p.dist(q);
                    // Straight above or below (a bridge overhead, a tunnel underneath): not a way on.
                    if walk > limit || (p.y - q.y).abs() > 3 && p.dist_xz(q) < 8.0 {
                        continue;
                    }
                    if best.is_none_or(|b| walk < b.walk) {
                        best = Some(Cand { node: 0, walk, walk_target: q, via: None, cw, segment: i, t, proj: Some(q) });
                    }
                }
                if let Some(b) = best {
                    per_cw.entry(&c.id).or_default().push(b);
                }
            }
        }
        let mut out = Vec::new();
        for (_, mut l) in per_cw {
            l.sort_by(|a, b| a.walk.total_cmp(&b.walk));
            l.truncate(s.per_carriageway.max(1));
            out.append(&mut l);
        }
        out
    }

    // ------------------------------------------------------------------ closed-off pieces: bridges, tunnels

    /// The pieces whose corridor holds `p`, nearest centreline first.
    fn standing(&self, p: P, dimension: &str) -> Vec<Standing> {
        let mut out = Vec::new();
        for &(cw, segment) in self.pieces_near(p) {
            if dimension != self.road(self.cws[cw].road).dimension {
                continue;
            }
            let c = self.cw(cw);
            let (a, b) = (c.vertices[segment], c.vertices[segment + 1]);
            let t = project(p, a, b);
            let at = lerp(a, b, t);
            let half = ((c.segments[segment].width + 1) / 2).max(1) as f64;
            if p.dist_xz(at) > half + 0.5 || p.y < at.y - 2 || p.y > at.y + 3 {
                continue;
            }
            out.push(Standing { cw, segment, t, at });
        }
        out.sort_by(|a, b| p.dist(a.at).total_cmp(&p.dist(b.at)));
        out
    }

    /// The closed-off piece (bridge, tunnel, walled) `p` stands on, or none when it may walk off the road where it is: no
    /// such piece here, an open piece as well, or an exit within 2 blocks.
    pub fn closed_at(&self, p: P, dimension: &str) -> Option<Standing> {
        let on = self.standing(p, dimension);
        for st in &on {
            let c = self.cw(st.cw);
            if !c.segments[st.segment].no_access {
                return None;
            }
            if (st.segment..=st.segment + 1).any(|vi| p.dist(c.vertices[vi]) <= 2.0 && self.escape_at(st, vi)) {
                return None;
            }
        }
        on.first().copied()
    }

    /// True when `goal` lies on the road beside a bot at `from` (a few steps, no leaving the road).
    pub fn beside_on_road(&self, from: &Standing, goal: P) -> bool {
        from.at.dist(goal) <= 24.0 && self.standing(goal, &self.road(self.cws[from.cw].road).dimension).iter().any(|g| g.cw == from.cw)
    }

    pub fn road_name(&self, st: &Standing) -> &str {
        &self.road(self.cws[st.cw].road).name
    }

    fn escape_at(&self, st: &Standing, vi: usize) -> bool {
        let c = self.cw(st.cw);
        vi == 0
            || vi == c.vertices.len() - 1
            || !c.segments[vi - 1].no_access
            || !c.segments[vi].no_access
            || self.exit_at(&self.nodes[self.cws[st.cw].first + vi])
    }

    /// The ways off for a bot on a closed-off piece, whatever the state of the road: back, then on. Only here may a bot walk
    /// against a one-way road's direction.
    pub fn escapes(&self, st: &Standing) -> Vec<Escape> {
        let (c, road) = (self.cw(st.cw), self.road(self.cws[st.cw].road));
        let mut out = Vec::new();
        for forward in [false, true] {
            let (mut points, mut pieces) = (vec![st.at], Vec::new());
            let mut segment = st.segment;
            loop {
                let vi = if forward { segment + 1 } else { segment };
                let (sg, v) = (&c.segments[segment], c.vertices[vi]);
                let exit_here = self.escape_at(st, vi);
                if Some(&v) != points.last() {
                    points.push(v);
                    pieces.push(Piece { carriageway: c.id.clone(), segment: segment as i32, width: sg.width.max(1), headroom: sg.headroom.max(2), flags: road.flags, exit_here, closed_off: sg.no_access });
                }
                if exit_here {
                    break; // (an end of the road is one)
                }
                segment = if forward { segment + 1 } else { segment - 1 };
            }
            if !pieces.is_empty() {
                out.push(Escape { ride: Ride { road: road.id.clone(), name: road.name.clone(), points, pieces }, with_traffic: forward || !c.one_way, forward });
            }
        }
        out
    }

    /// The corridors along the closed-off piece a bot stands on, up to 48 blocks each way: where it may walk.
    pub fn corridors(&self, st: &Standing) -> Vec<Box3> {
        let c = self.cw(st.cw);
        let near = |i: usize| st.at.dist(lerp(c.vertices[i], c.vertices[i + 1], project(st.at, c.vertices[i], c.vertices[i + 1]))) <= 48.0;
        let (mut from, mut to) = (st.segment, st.segment);
        while from > 0 && near(from - 1) {
            from -= 1;
        }
        while to + 1 < c.segments.len() && near(to + 1) {
            to += 1;
        }
        (from..=to).map(|i| corridor(c.vertices[i], c.vertices[i + 1], c.segments[i].width, c.segments[i].headroom, c.segments[i].no_access)).collect()
    }

    /// Boxes around the road pieces near `a` or `b`, with their walls and floor: nothing is dug there on the way to a road.
    pub fn road_boxes(&self, a: P, b: P, dimension: &str) -> Vec<Box3> {
        const NEAR: i32 = 48;
        let mut out = Vec::new();
        let mut seen = HashSet::new();
        for p in [a, b] {
            for cx in (p.x - NEAR).div_euclid(CELL)..=(p.x + NEAR).div_euclid(CELL) {
                for cz in (p.z - NEAR).div_euclid(CELL)..=(p.z + NEAR).div_euclid(CELL) {
                    for &(c, i) in self.grid.get(&(cx, cz)).into_iter().flatten() {
                        if !seen.insert((c, i)) || self.road(self.cws[c].road).dimension != dimension {
                            continue;
                        }
                        let (v, seg) = (&self.cw(c).vertices, &self.cw(c).segments[i]);
                        let n = ((v[i].dist(v[i + 1]) / 16.0).ceil() as i32).max(1);
                        for k in 0..n {
                            let (s, e) = (lerp(v[i], v[i + 1], k as f64 / n as f64), lerp(v[i], v[i + 1], (k + 1) as f64 / n as f64));
                            if [a, b].iter().any(|p| p.dist(lerp(s, e, project(*p, s, e))) <= NEAR as f64) {
                                let half = ((seg.width + 1) / 2).max(1) + 1;
                                out.push(Box3 {
                                    x: s.x.min(e.x) - half,
                                    y: s.y.min(e.y) - 1,
                                    z: s.z.min(e.z) - half,
                                    east: s.x.max(e.x) + half,
                                    top: s.y.max(e.y) + seg.headroom.max(2),
                                    south: s.z.max(e.z) + half,
                                });
                            }
                        }
                    }
                }
            }
        }
        out
    }

    /// Whether the pieces of a ride from `from` on are still there and open.
    pub fn still_open(&self, ride: &Ride, from: usize) -> bool {
        ride.pieces.iter().enumerate().skip(from).all(|(i, p)| {
            if p.segment < 0 {
                return p.carriageway == "touch"
                    || self.db.junctions.iter().any(|j| j.id == p.carriageway)
                    || self.db.links.iter().any(|l| l.id == p.carriageway && l.status.routable());
            }
            let Some(&c) = self.cw_by_id.get(&p.carriageway) else { return false };
            let (v, s) = (&self.cw(c).vertices, p.segment as usize);
            s + 1 < v.len()
                && self.piece_open(c, s)
                && ride.points[i..i + 2].iter().all(|q| q.dist(lerp(v[s], v[s + 1], project(*q, v[s], v[s + 1]))) <= 1.5)
        })
    }

    // ------------------------------------------------------------------ paths

    /// True when a path leads to a destination at `p`: then a trip of any length asks the router.
    pub fn has_destination(&self, p: P, dimension: &str, leaving: bool) -> bool {
        !self.path_group.is_empty() && self.destination_at(p, dimension, if leaving { DEST_REACH } else { 1.5 }).is_some()
    }

    fn destination_at(&self, p: P, dimension: &str, reach: f64) -> Option<usize> {
        let mut best = None;
        let mut best_d = f64::MAX;
        for (i, d) in self.db.destinations.iter().enumerate() {
            let Some(pos) = d.pos else { continue };
            if d.dimension != dimension || !d.covers(p, reach) || self.ends(d).is_empty() {
                continue;
            }
            // a block before an area, a small area first
            let dist = d.corner.map_or_else(|| pos.dist(p), |c| reach + pos.dist(c));
            if dist < best_d {
                best_d = dist;
                best = Some(i);
            }
        }
        best
    }

    /// The nodes of a destination's usable path ends.
    fn ends(&self, d: &Destination) -> Vec<usize> {
        d.ends.iter().filter_map(|r| self.node_of(r)).filter(|v| self.is_path(*v) && self.open(*v)).collect()
    }

    /// Where the paths of `group` are entered and left: loose ends, points on the way, and where a road meets one.
    fn outer_nodes(&self, group: usize) -> Vec<usize> {
        let inner: HashSet<usize> = self.db.destinations.iter().flat_map(|d| self.ends(d)).collect();
        let mut out = Vec::new();
        for (v, node) in self.nodes.iter().enumerate() {
            if !self.is_path(v) || !self.open(v) || self.path_group.get(&self.road_of(v)) != Some(&group) {
                continue;
            }
            let (mut road, mut path) = (false, false);
            for e in self.adj[v].iter().filter(|e| e.kind != Kind::Ride) {
                if self.is_path(e.to) {
                    path = true;
                } else {
                    road = true;
                }
            }
            let c = self.cw(node.cw);
            let point = self.road(self.road_of(v)).access.iter().any(|a| a.carriageway.as_ref() == Some(&c.id) && a.vertex == node.index);
            let end = end_access(c, node.index, true) && !path && !inner.contains(&v);
            if road || point || end {
                out.push(v);
            }
        }
        out
    }

    /// Cheapest ways over the paths of one group from `root`.
    fn path_tree(&self, root: usize, s: &Settings) -> PathTree {
        let n = self.nodes.len();
        let mut t = PathTree { cost: vec![INF; n], from: vec![None; n] };
        t.cost[root] = 0.0;
        let mut open = BinaryHeap::from([Open(0.0, root)]);
        while let Some(Open(d, u)) = open.pop() {
            if d > t.cost[u] {
                continue;
            }
            for e in self.adj[u].iter().filter(|e| self.is_path(e.to)) {
                let nd = t.cost[u] + self.cost(e, s);
                if nd < t.cost[e.to] {
                    t.cost[e.to] = nd;
                    t.from[e.to] = Some((u, *e));
                    open.push(Open(nd, e.to));
                }
            }
        }
        t
    }

    /// The rides from the tree's root to `to`, or none when there is no way.
    fn path_legs(&self, t: &PathTree, to: usize) -> Option<Vec<Leg>> {
        t.cost[to].is_finite().then(|| self.legs(self.nodes[to].pos, &way_to(&t.from, to), &[]))
    }

    /// A trip to or from a destination: over its path, however short, and over roads or open ground in between. None when
    /// neither end is a destination with a usable path.
    fn path_route(&self, start: P, goal: P, s: &Settings) -> Option<Plan> {
        let to = self.destination_at(goal, &s.dimension, 1.5);
        let from = self.destination_at(start, &s.dimension, DEST_REACH);
        // (a few steps to the chest next to it: not out by the path and back)
        if to == from || (to.is_none() || from.is_none()) && start.dist(goal) <= PATH_STEPS {
            return None;
        }
        let dests = &self.db.destinations;
        let direct_cost = start.dist(goal) * s.offroad;
        let (mut outs, mut ins) = (Vec::new(), Vec::new());
        let mut best: Option<Plan> = None;
        let mut offer = |legs: Vec<Leg>, cost: f64| {
            if best.as_ref().is_none_or(|b| b.road_cost > cost) {
                best = Some(Plan { use_road: true, legs, road_cost: cost, direct_cost, reason: "over the path of its destination".into() });
            }
        };
        if let Some(from) = from {
            for e in self.ends(&dests[from]) {
                let t = self.path_tree(e, s);
                let walk = start.dist(self.nodes[e].pos);
                let first = if walk > 2.0 { vec![Leg::Walk(self.nodes[e].pos)] } else { Vec::new() };
                for g in to.map(|to| self.ends(&dests[to])).unwrap_or_default() {
                    if let Some(legs) = self.path_legs(&t, g) {
                        offer([first.clone(), legs, vec![Leg::Goal]].concat(), (walk + self.nodes[g].pos.dist(goal)) * s.offroad + t.cost[g]);
                    }
                }
                for o in self.outer_nodes(self.path_group[&self.road_of(e)]) {
                    if let Some(legs) = self.path_legs(&t, o) {
                        outs.push(PathRide { outer: Some(o), cost: walk * s.offroad + t.cost[o], legs: [first.clone(), legs].concat() });
                    }
                }
            }
        } else {
            outs.push(PathRide { outer: None, cost: 0.0, legs: Vec::new() });
        }
        if let Some(to) = to {
            let on = if from.is_none() { self.standing(start, &s.dimension) } else { Vec::new() };
            for e in self.ends(&dests[to]) {
                let group = self.path_group[&self.road_of(e)];
                let last = self.nodes[e].pos.dist(goal) * s.offroad;
                for o in self.outer_nodes(group) {
                    let t = self.path_tree(o, s);
                    if let Some(legs) = self.path_legs(&t, e) {
                        ins.push(PathRide { outer: Some(o), cost: t.cost[e] + last, legs: [legs, vec![Leg::Goal]].concat() });
                    }
                }
                // Already on the path: on from here.
                for st in &on {
                    let road = self.road(self.cws[st.cw].road);
                    if road.road_class != RoadClass::Path || self.path_group.get(&self.cws[st.cw].road) != Some(&group) || !self.piece_open(st.cw, st.segment) {
                        continue;
                    }
                    let seg = &self.cw(st.cw).segments[st.segment];
                    for vi in st.segment..=st.segment + 1 {
                        let v = self.cws[st.cw].first + vi;
                        let t = self.path_tree(v, s);
                        let Some(legs) = self.path_legs(&t, e) else { continue };
                        let at = self.nodes[v].pos;
                        let mut way = Vec::new();
                        if at != st.at {
                            way.push(Leg::Ride(Arc::new(Ride {
                                road: road.id.clone(),
                                name: road.name.clone(),
                                points: vec![st.at, at],
                                pieces: vec![Piece {
                                    carriageway: self.cw(st.cw).id.clone(),
                                    segment: st.segment as i32,
                                    width: seg.width.max(1),
                                    headroom: seg.headroom.max(2),
                                    flags: road.flags,
                                    exit_here: false,
                                    closed_off: seg.no_access,
                                }],
                            })));
                        }
                        way.extend(legs);
                        way.push(Leg::Goal);
                        offer(way, st.at.dist(at) * s.path_factor + t.cost[e] + last);
                    }
                }
            }
        } else {
            ins.push(PathRide { outer: None, cost: 0.0, legs: vec![Leg::Goal] });
        }
        if best.is_some() || outs.is_empty() || ins.is_empty() {
            return best;
        }
        let pos = |r: &PathRide, or: P| r.outer.map_or(or, |v| self.nodes[v].pos);
        for out in self.nearest(&outs, start, goal) {
            let a = pos(out, start);
            for inn in self.nearest(&ins, a, goal) {
                let b = pos(inn, goal);
                let mid = self.road_route(a, b, s, out.outer.is_some(), inn.outer.is_some());
                if !mid.use_road && out.outer.is_none() && self.closed_at(a, &s.dimension).is_some() {
                    continue; // no walking off a bridge
                }
                let mut way = out.legs.clone();
                let mut reached = a;
                if mid.use_road {
                    way.extend_from_slice(&mid.legs[..mid.legs.len() - 1]);
                    reached = match mid.legs.iter().rev().nth(1) {
                        Some(Leg::Ride(r)) => *r.points.last().unwrap_or(&a),
                        Some(Leg::Walk(p)) => *p,
                        _ => a,
                    };
                }
                if inn.outer.is_some() && reached.dist(b) > 2.0 {
                    way.push(Leg::Walk(b));
                }
                way.extend_from_slice(&inn.legs);
                let cost = out.cost + if mid.use_road { mid.road_cost } else { mid.direct_cost } + inn.cost;
                if best.as_ref().is_none_or(|b| b.road_cost > cost) {
                    best = Some(Plan { use_road: true, legs: way, road_cost: cost, direct_cost, reason: "over the path of its destination".into() });
                }
            }
        }
        best
    }

    /// The few rides worth trying: cheapest when the rest is walked straight.
    fn nearest<'a>(&self, rides: &'a [PathRide], from: P, goal: P) -> Vec<&'a PathRide> {
        let rest = |r: &PathRide| r.outer.map_or(0.0, |v| r.cost + from.dist(self.nodes[v].pos) + self.nodes[v].pos.dist(goal));
        let mut l: Vec<&PathRide> = rides.iter().collect();
        l.sort_by(|a, b| rest(a).total_cmp(&rest(b)));
        l.truncate(PATH_TRIES);
        l
    }

    /// Places where a road meets a path's end at `p`: the road can be joined or left right there.
    fn joining(&self, p: P, s: &Settings) -> Vec<Cand> {
        let mut out = Vec::new();
        for st in self.standing(p, &s.dimension) {
            let class = self.road(self.cws[st.cw].road).road_class;
            if s.allows(class) && class != RoadClass::Autobahn && self.piece_open(st.cw, st.segment) && p.dist(st.at) <= TOUCH + 1.0 {
                out.push(Cand { walk: p.dist(st.at), ..st.cand() });
            }
        }
        // A junction or link may span a few blocks more.
        for v in 0..self.nodes.len() {
            if !self.is_path(v) || self.nodes[v].pos != p {
                continue;
            }
            for e in &self.adj[v] {
                let to = self.nodes[e.to];
                if e.kind == Kind::Ride || self.is_path(e.to) || to.index < 0 || !s.allows(self.road(self.road_of(e.to)).road_class) {
                    continue;
                }
                out.push(Cand { node: e.to, walk: p.dist(to.pos), walk_target: to.pos, via: None, cw: to.cw, segment: 0, t: 0.0, proj: None });
            }
        }
        out
    }
}

/// The walk boundary around one piece: half the width to each side, a block of slack in height.
pub fn corridor(a: P, b: P, width: i32, headroom: i32, closed_off: bool) -> Box3 {
    let half = if closed_off { width / 2 } else { (width + 1) / 2 }.max(1);
    Box3 {
        x: a.x.min(b.x) - half,
        y: a.y.min(b.y) - 1,
        z: a.z.min(b.z) - half,
        east: a.x.max(b.x) + half,
        top: a.y.max(b.y) + (headroom - 1).max(1),
        south: a.z.max(b.z) + half,
    }
}

/// The edges that led to `to`, first one first.
fn way_to(from: &[Option<(usize, Edge)>], to: usize) -> Vec<(usize, Edge)> {
    let mut path = Vec::new();
    let mut v = to;
    while let Some(step) = from[v] {
        path.push(step);
        v = step.0;
    }
    path.reverse();
    path
}

/// The ends of every road are places to get on and off without an access point: the first vertex is an entry and the last
/// an exit (both ends both ways on a two-way carriageway).
fn end_access(c: &Carriageway, idx: i32, entry: bool) -> bool {
    let last = c.vertices.len() as i32 - 1;
    if last < 1 {
        return false;
    }
    let (at, other) = if entry { (0, last) } else { (last, 0) };
    idx == at || !c.one_way && idx == other
}
