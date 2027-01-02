//! Roads: a long way is walked over the network (see `harlem`), leg by leg, and nobody jumps off a bridge.
//!
//! The job only says where it wants to be (`walk_toward`, `walk_to`). When a road is worth it, `take_road` starts a ride and
//! says "on the way"; from then on `step_ride` has every tick until the bot is off the road, before the job's own code,
//! whose clocks for "no closer" would have it dig through the road. The client's `HarlemTravel` does the same.

use super::*;
use crate::harlem::model::{Flags, P};
use crate::harlem::router::{corridor, lerp, project, Leg, Plan, Ride, Router, Settings};
use crate::harlem::shared::shared;
use crate::schem;
use std::sync::Arc;

/// The bot aims this far ahead on the road.
const LOOKAHEAD: f64 = 24.0;
const MAX_REPLANS: u32 = 3;
const NO_PROGRESS: u64 = 600;
/// Stuck on a bridge with both ways shut: looks again that often.
const STUCK_RETRY: u64 = 600;
/// A trip off the road for good is not planned again for so long.
const REST: u64 = 1200;
const OFF: &str = "off the road";
/// The floor is looked at this far ahead.
const FLOOR_AHEAD: f64 = 12.0;
const DOOR_REACH: f64 = 3.5;
/// A door this far behind is closed.
const DOOR_PASSED: f64 = 1.3;

type Cell = (i32, i32, i32);

/// A trip over roads under way.
pub(super) struct RoadTrip {
    goal: P,
    /// What the bot did when it set out; with that over, so is the trip.
    errand: String,
    router: Arc<Router>,
    plan: Plan,
    leg: usize,
    replans: u32,
    leaving_early: bool,
    /// Off a bridge with no road on: along it, this way.
    escaping: Option<bool>,
    tried: [bool; 2],
    rode_backwards: bool,
    /// Both ways off are shut: since when.
    stuck: Option<u64>,
    // the leg under way
    progress: usize,
    best: f64,
    best_tick: u64,
    fails: u32,
    retry: u64,
    begun: bool,
    after: Vec<f64>,
    on_road: String,
    damage_seen: HashSet<(String, i32)>,
}

fn dist_to(p: P, a: P, b: P) -> f64 {
    let t = project(p, a, b);
    let on = |a: i32, b: i32| f64::from(a) + f64::from(b - a) * t;
    let (dx, dy, dz) = (f64::from(p.x) - on(a.x, b.x), f64::from(p.y) - on(a.y, b.y), f64::from(p.z) - on(a.z, b.z));
    (dx * dx + dy * dy + dz * dz).sqrt()
}

/// What is left of a ride behind each of its points: 100 km of it are not added up anew by every bot on every tick.
fn lengths(r: &Ride) -> Vec<f64> {
    let mut after = vec![0.0; r.points.len()];
    for i in (0..r.pieces.len()).rev() {
        after[i] = after[i + 1] + r.points[i].dist(r.points[i + 1]);
    }
    after
}

/// Blocks still to ride from the piece nearest to `p`, of those around `progress`.
fn remaining(r: &Ride, after: &[f64], p: P, progress: usize) -> f64 {
    let from = progress.saturating_sub(4);
    (from..r.pieces.len().min(progress + 30))
        .map(|i| {
            let (a, b) = (r.points[i], r.points[i + 1]);
            (1.0 - project(p, a, b)) * a.dist(b) + after[i + 1] + dist_to(p, a, b)
        })
        .fold(f64::MAX, f64::min)
}

/// The piece `me` is on: never an earlier one, at most a few further.
fn advance(r: &Ride, me: P, progress: usize) -> usize {
    let (mut best, mut best_d) = (progress, f64::MAX);
    for i in progress..r.pieces.len().min(progress + 6) {
        let d = dist_to(me, r.points[i], r.points[i + 1]);
        if d < best_d - 0.01 {
            (best, best_d) = (i, d);
        }
    }
    best
}

/// The point `budget` blocks on along the road, and the piece it lies on.
fn ahead(r: &Ride, me: P, progress: usize, mut budget: f64) -> (P, usize) {
    let mut left = (1.0 - project(me, r.points[progress], r.points[progress + 1])) * r.points[progress].dist(r.points[progress + 1]);
    let mut i = progress;
    loop {
        let (a, b) = (r.points[i], r.points[i + 1]);
        if left >= budget {
            let len = a.dist(b);
            return (lerp(a, b, if len < 1e-6 { 1.0 } else { 1.0 - (left - budget) / len }), i);
        }
        budget -= left;
        if i + 1 >= r.pieces.len() {
            return (b, i);
        }
        i += 1;
        left = r.points[i].dist(r.points[i + 1]);
    }
}

/// What is wrong with the road at the feet, or none.
fn floor_damage(w: &World, f: Cell) -> Option<&'static str> {
    let gone = |y: i32| w.info(f.0, y, f.2).is_some_and(|b| b.is_air() || b.is_fluid());
    w.info(f.0, f.1, f.2)?;
    if w.is_lava(f.0, f.1, f.2) {
        Some("lava on the road")
    } else if w.is_water(f.0, f.1, f.2) {
        Some("water on the road")
    } else if gone(f.1 - 1) && gone(f.1 - 2) && !w.is_solid(f.0, f.1, f.2) {
        Some("hole in the floor")
    } else {
        None
    }
}

/// The state of a door or gate a hand opens at this cell.
fn door_at(w: &World, d: P) -> Option<u32> {
    w.get_block(d.x, d.y, d.z).filter(|s| schem::clicks_open(registry::block_info(*s).name))
}

impl WorkerState {
    fn feet(&self) -> P {
        self.pose.block_pos().into()
    }

    fn road_settings(&self) -> Settings {
        Settings { dimension: self.work_world.dimension.clone(), ..Settings::default() }
    }

    /// Whether the job lets its bots use roads (`useHarlemRoads` of the project).
    fn roads_allowed(&self) -> bool {
        self.last_project_hash.as_ref().and_then(|h| self.project_cache.get(h)).is_none_or(|p| p.survival.use_harlem_roads)
    }

    /// What the bot is about: another section, trip or step is another errand.
    fn errand(&self) -> String {
        match (&self.active_suite, &self.trip, &self.active_lease) {
            (Some(s), ..) => format!("{}#{}", s.case_id, s.steps.len()),
            (None, Some(t), _) => format!("trip {}", t.started),
            (None, None, Some(l)) => format!("{} {}", l.job_id, l.chunk_key),
            _ => String::new(),
        }
    }

    /// Called first by everything that walks somewhere. True: a ride to `goal` is under way, over roads.
    pub(super) fn take_road(&mut self, goal: Cell) -> bool {
        let goal = P::from(goal);
        if self.surviving || self.driving || !self.positioned {
            return false;
        }
        if let Some(r) = &self.ride {
            if r.goal == goal {
                return true;
            }
            self.end_ride("another goal");
        }
        let router = shared().router();
        if router.db().roads.is_empty() || !self.on_bridge && !self.roads_allowed() {
            return false;
        }
        let me = self.feet();
        let rests = self.road_rest.is_some_and(|(g, until)| g.dist(goal) < 8.0 && self.tick_num < until);
        let s = self.road_settings();
        let worth = me.dist(goal) >= f64::from(s.min_trip)
            || router.has_destination(goal, &s.dimension, false)
            || router.has_destination(me, &s.dimension, true);
        if !self.on_bridge && (rests || !worth) {
            return false;
        }
        let shut = if self.on_bridge { router.closed_at(me, &s.dimension) } else { None };
        if shut.is_some_and(|st| router.beside_on_road(&st, goal)) {
            return false; // a few steps along the bridge itself
        }
        let plan = router.route(me, goal, &s);
        crate::ledger::emit(json!({"event":"road_route","worker":self.name,"from":me.text(),"to":goal.text(),"route":plan.summary(),
            "cost":plan.use_road.then_some(plan.road_cost),"direct":plan.direct_cost}));
        if !plan.use_road && shut.is_none() {
            self.road_rest = Some((goal, self.tick_num + 200));
            return false;
        }
        let uses = plan.use_road;
        self.stepper.clear_path();
        self.path_target = None;
        self.ride = Some(RoadTrip {
            goal,
            errand: self.errand(),
            router,
            plan,
            leg: 0,
            replans: 0,
            leaving_early: false,
            escaping: None,
            tried: [false; 2],
            rode_backwards: false,
            stuck: None,
            progress: 0,
            best: f64::MAX,
            best_tick: self.tick_num,
            fails: 0,
            retry: 0,
            begun: false,
            after: Vec::new(),
            on_road: String::new(),
            damage_seen: HashSet::new(),
        });
        if !uses {
            self.off_road(); // on a bridge without a road on: off it first
        }
        self.ride.is_some()
    }

    /// The trip is over: what is left of the way is walked as always.
    pub(super) fn end_ride(&mut self, why: &str) {
        let Some(r) = self.ride.take() else { return };
        crate::ledger::emit(json!({"event":"road_end","worker":self.name,"pos":self.pose.xyz,"why":why,"replans":r.replans}));
        if why == OFF {
            self.road_rest = Some((r.goal, self.tick_num + REST));
        }
        self.world.roads.clear();
        self.world.corridor = None;
        self.stepper.exact = false;
        self.stepper.clear_path();
        self.path_target = None;
        self.chase = None;
    }

    /// Every tick before anything walks: on a bridge, in a tunnel or between walls the path search keeps to the road,
    /// whatever the bot is after. Not where it works.
    pub(super) fn watch_bridge(&mut self) {
        let router = shared().router();
        let me = self.feet();
        let at_work = self.trip.is_none() && self.active_lease.as_ref().is_some_and(|l| near_boxes(&l.boxes, me.tuple(), 6));
        let shut = if router.db().roads.is_empty() || at_work && self.ride.is_none() { None } else { router.closed_at(me, &self.work_world.dimension) };
        self.on_bridge = shut.is_some();
        if self.ride.is_none() {
            self.world.corridor = shut.map(|st| router.corridors(&st));
        }
    }

    /// One bot of this process asks for the roads that are new.
    pub(super) async fn ask_for_roads(&mut self, tx: &mut WireWriter) -> Result<()> {
        if self.tick_num % 20 == 0 || self.tick_num < 100 {
            if let Some(have) = shared().to_ask() {
                tx.send_fleet(&manhattan_core::fleet::road_request_msg(have)).await?;
            }
        }
        Ok(())
    }

    /// The tick of a bot on a road trip: first what keeps it alive, then the road. False when the trip has just ended.
    pub(super) async fn travel_by_road(&mut self, tx: &mut WireWriter) -> Result<bool> {
        if !self.positioned || self.health <= 0.0 {
            self.end_ride("dead or moved");
            return Ok(false);
        }
        let saves = if self.active_suite.is_some() { self.drown_guard(tx).await? } else { self.survive(tx).await? };
        if saves {
            self.hold_job_clocks();
            return Ok(true);
        }
        let was_stuck = self.stuck_on_bridge();
        let rode = self.step_ride(tx).await?;
        if self.stuck_on_bridge() && !was_stuck && self.trip.is_none() {
            if let Some(lease) = self.active_lease.take() {
                // the section goes back: others may reach it
                self.rest_until = self.tick_num + STUCK_RETRY;
                self.hand_on_own_blocks();
                self.report_lease(tx, lease, "DEFERRED".to_owned(), "stuck on a road: both ways along it are blocked".into()).await?;
                if let Some(r) = self.ride.as_mut() {
                    r.errand = String::new();
                }
            }
        }
        Ok(rode)
    }

    /// One tick of the trip over roads; true when it used the tick. `survive` has had its turn.
    pub(super) async fn step_ride(&mut self, tx: &mut WireWriter) -> Result<bool> {
        if self.ride.as_ref().is_some_and(|r| r.errand != self.errand()) {
            self.end_ride("its errand is over");
        }
        if self.ride.is_none() {
            return Ok(false);
        }
        if let Some(pb) = self.pending_break.take() {
            self.maybe_abort_break(tx, pb.pos).await?;
        }
        self.close_container_if_open(tx).await?;
        self.hold_job_clocks();
        self.act = Some("road");
        let me = self.feet();
        let now = self.tick_num;
        let Some(r) = self.ride.as_mut() else { return Ok(false) };
        if let Some(since) = r.stuck {
            let changed = !Arc::ptr_eq(&r.router, &shared().router());
            if now < since + STUCK_RETRY && !changed {
                self.stepper.clear_path();
                return Ok(true);
            }
            r.stuck = None;
            r.tried = [false; 2];
            self.plan_again(me);
            return Ok(true);
        }
        match r.plan.legs.get(r.leg).cloned() {
            Some(Leg::Walk(to)) => self.step_walk(tx, me, to).await?,
            Some(Leg::Ride(ride)) => self.step_road(tx, me, &ride).await?,
            Some(Leg::Goal) | None => self.off_road(),
        }
        Ok(true)
    }

    /// The job's own clocks stand still on the road: the way there is longer than straight on, and leads away at times.
    fn hold_job_clocks(&mut self) {
        let now = self.tick_num;
        self.moved_at = (self.pose.xyz, now);
        if let Some(t) = &mut self.trip {
            t.limit += 1;
            t.chest_since = t.chest_since.max(now.min(t.chest_since + 1));
        }
        if let Some(l) = &mut self.active_lease {
            l.progress_tick = now;
            l.started_tick = now;
            l.travel_best = (f64::MAX, now);
        }
        if let Some(s) = &mut self.active_suite {
            (s.goto_best, s.goto_best_tick) = (f64::MAX, now);
        }
    }

    fn next_leg(&mut self) {
        let now = self.tick_num;
        if let Some(r) = &mut self.ride {
            r.leg += 1;
            r.begin(now);
        }
        self.stepper.clear_path();
        self.path_target = None;
    }

    /// To the road, or off it, over open ground as the job would.
    async fn step_walk(&mut self, tx: &mut WireWriter, me: P, to: P) -> Result<()> {
        let now = self.tick_num;
        let Some(r) = self.ride.as_mut() else { return Ok(()) };
        if !r.begun {
            r.begun = true;
            self.world.corridor = None;
            self.world.roads = r.router.road_boxes(me, to, &self.work_world.dimension);
        }
        let d = me.dist(to);
        if d < r.best - 0.5 {
            (r.best, r.best_tick) = (d, now);
        }
        let waited = now - r.best_tick;
        if d <= 2.0 || d <= 4.5 && waited > 60 {
            self.next_leg();
            return Ok(());
        }
        if waited > NO_PROGRESS * 2 {
            crate::ledger::emit(json!({"event":"road_unreached","worker":self.name,"pos":self.pose.xyz,"to":to.text()}));
            self.off_road();
            return Ok(());
        }
        self.driving = true;
        // (within reach of it is not on it)
        let close = d < 10.0 && (self.walk_toward_exact(to.tuple()) || waited < 40);
        let res = if close { Ok(()) } else { self.walk_or_climb(tx, to.tuple(), false).await };
        self.driving = false;
        res
    }

    async fn step_road(&mut self, tx: &mut WireWriter, me: P, ride: &Ride) -> Result<()> {
        let now = self.tick_num;
        let Some(r) = self.ride.as_mut() else { return Ok(()) };
        if !r.begun {
            r.begun = true;
            r.after = lengths(ride);
            self.world.roads.clear();
            if r.on_road != ride.name {
                r.on_road = ride.name.clone();
                crate::ledger::emit(json!({"event":"road_enter","worker":self.name,"road":ride.name,"pos":self.pose.xyz}));
            }
        }
        r.progress = advance(ride, me, r.progress);
        let progress = r.progress;
        let piece = &ride.pieces[progress];
        // a road closed or moved on the way
        let current = shared().router();
        if !Arc::ptr_eq(&r.router, &current) {
            let open = r.escaping.is_some() || current.still_open(ride, progress);
            r.router = current;
            if !open {
                self.replan(me);
                return Ok(());
            }
        }
        // (knocked or washed off it, or set elsewhere by the server)
        if dist_to(me, ride.points[progress], ride.points[progress + 1]) > f64::from(piece.width + 5) {
            self.replan(me);
            return Ok(());
        }
        if r.escaping.is_none() && piece.segment >= 0 {
            r.rode_backwards = !r.forward(ride, progress);
        }
        if now % 10 == 0 {
            self.check_floor(tx, me, ride, progress).await?;
        }
        let Some(r) = self.ride.as_mut() else { return Ok(()) };
        let f = piece.flags;
        if !r.leaving_early && r.escaping.is_none() && !f.allow_fighting && self.health < f.leave_below_health as f32 {
            r.leave_early(ride);
            crate::ledger::emit(json!({"event":"road_leave_early","worker":self.name,"road":ride.name,"health":self.health}));
            self.stepper.clear_path();
            return Ok(());
        }
        let left = r.left(ride, me);
        let end = ride.points[ride.points.len() - 1];
        // (not in the doorway, where the door stays open behind it)
        if me.dist(end) <= if r.escaping.is_some() || self.stepper.exact { 1.0 } else { 2.0 } {
            if r.escaping.take().is_some() {
                r.tried = [false; 2];
                self.plan_again(me);
            } else if r.leaving_early {
                self.off_road();
            } else {
                self.next_leg();
            }
            return Ok(());
        }
        if left < r.best - 1.0 {
            (r.best, r.best_tick, r.fails) = (left, now, 0);
        }
        let waited = now - r.best_tick;
        if self.road_door(tx, me, ride, left).await? {
            return Ok(());
        }
        if waited > NO_PROGRESS {
            self.road_blocked(tx, me, ride, "no progress for 30 s").await?;
            return Ok(());
        }
        self.ride_on(tx, me, ride, left, f).await
    }

    /// Keeps a way of up to `LOOKAHEAD` blocks before the bot, inside the road.
    async fn ride_on(&mut self, tx: &mut WireWriter, me: P, ride: &Ride, left: f64, flags: Flags) -> Result<()> {
        let now = self.tick_num;
        let to_door = self.to_closed_door(ride, me, left);
        let Some(r) = self.ride.as_mut() else { return Ok(()) };
        if self.stepper.waypoints.len() > 8 || now < r.retry || !(self.stepper.on_ground || self.stepper.in_water) {
            return Ok(());
        }
        let (next, last) = ahead(ride, me, r.progress, LOOKAHEAD.min(to_door));
        let from = r.progress.saturating_sub(1);
        self.world.corridor = Some(
            (from..=(last + 1).min(ride.pieces.len() - 1))
                .map(|i| corridor(ride.points[i], ride.points[i + 1], ride.pieces[i].width, ride.pieces[i].headroom, ride.pieces[i].closed_off))
                .collect(),
        );
        // on from the end of the way it has, so that it never stops to plan
        let start = self.stepper.waypoints.back().copied().unwrap_or_else(|| nearest_standable(&self.world, me.tuple()));
        let range = if next == ride.points[ride.points.len() - 1] || to_door < LOOKAHEAD { 0 } else { 1 };
        let there = |x: i32, y: i32, z: i32| (x - next.x).abs().max((z - next.z).abs()) <= range && (y - next.y).abs() <= 1;
        let far = |x: i32, y: i32, z: i32| ((x - next.x).abs() + (z - next.z).abs() + (y - next.y).abs()) * 10;
        let way = movement::find_path(&self.world, start, there, far, 6000).unwrap_or_default();
        let whole = way.last().map_or(there(start.0, start.1, start.2), |c| there(c.0, c.1, c.2));
        if !way.is_empty() {
            self.path_target = None;
            self.fallback_path_since = None;
            if self.stepper.has_path() {
                self.stepper.waypoints.extend(way);
            } else {
                self.stepper.set_path(way);
            }
        }
        if whole || self.stepper.has_path() {
            return Ok(());
        }
        // (not all of it loaded yet: that is no wall)
        if self.world.get_block(next.x, next.y, next.z).is_none() {
            r.retry = now + 10;
            return Ok(());
        }
        r.fails += 1;
        r.retry = now + 20;
        if flags.allow_break && r.fails < 20 {
            r.retry = now;
            return self.unstick_toward(tx, [next.x, next.y, next.z], flags.allow_place, flags.allow_place).await;
        }
        if r.fails >= 3 {
            self.road_blocked(tx, me, ride, "no way through").await?;
        }
        Ok(())
    }

    /// The piece cannot be passed: reported, and the rest planned anew without it.
    async fn road_blocked(&mut self, tx: &mut WireWriter, me: P, ride: &Ride, why: &str) -> Result<()> {
        let Some(r) = self.ride.as_mut() else { return Ok(()) };
        if let Some(way) = r.escaping {
            r.tried[usize::from(way)] = true;
        }
        let piece = &ride.pieces[r.progress];
        crate::ledger::emit(json!({"event":"road_blocked","worker":self.name,"road":ride.name,"segment":piece.segment,"pos":self.pose.xyz,"why":why}));
        if piece.segment >= 0 && shared().blocked(&piece.carriageway, piece.segment) {
            self.road_report(tx, ride, &piece.carriageway, piece.segment, me, why, "blocked").await?;
        }
        self.replan(me);
        Ok(())
    }

    #[allow(clippy::too_many_arguments)]
    async fn road_report(&mut self, tx: &mut WireWriter, ride: &Ride, carriageway: &str, segment: i32, at: P, why: &str, kind: &str) -> Result<()> {
        let id = uuid::Uuid::new_v4().to_string();
        let ms = SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_millis() as u64);
        let body = json!({"id": format!("rep-{}", &id[..8]), "road": ride.road, "carriageway": carriageway, "segment": segment, "reason": why,
            "pos": {"x": at.x, "y": at.y, "z": at.z}, "bot": self.name, "timeMs": ms, "kind": kind});
        tx.send_fleet(&manhattan_core::fleet::road_report_msg(body)).await
    }

    /// A hole or liquid on the road ahead: reported once. The piece stays open, and costs more.
    async fn check_floor(&mut self, tx: &mut WireWriter, me: P, ride: &Ride, progress: usize) -> Result<()> {
        for i in progress..ride.pieces.len().min(progress + 3) {
            let pc = &ride.pieces[i];
            let key = (pc.carriageway.clone(), pc.segment);
            if pc.segment < 0 || self.ride.as_ref().is_none_or(|r| r.damage_seen.contains(&key)) {
                continue;
            }
            let (a, b) = (ride.points[i], ride.points[i + 1]);
            let steps = a.dist(b).ceil().max(1.0) as i32;
            let bad = (0..=steps).map(|k| lerp(a, b, f64::from(k) / f64::from(steps))).filter(|q| q.dist(me) <= FLOOR_AHEAD)
                .find_map(|q| floor_damage(&self.world, q.tuple()).map(|w| (q, w)));
            let Some((q, what)) = bad else { continue };
            if let Some(r) = self.ride.as_mut() {
                r.damage_seen.insert(key);
            }
            let known = shared().router().db().carriageway(&pc.carriageway).and_then(|c| c.segments.get(pc.segment as usize)).is_some_and(|s| !s.damage.is_empty());
            if !known {
                let why = format!("{what} at {}", q.text());
                crate::ledger::emit(json!({"event":"road_damage","worker":self.name,"road":ride.name,"segment":pc.segment,"why":why}));
                self.road_report(tx, ride, &pc.carriageway, pc.segment, q, &why, "damage").await?;
            }
        }
        Ok(())
    }

    fn replan(&mut self, me: P) {
        let Some(r) = self.ride.as_mut() else { return };
        r.replans += 1;
        if r.replans > MAX_REPLANS {
            self.off_road();
        } else {
            self.plan_again(me);
        }
    }

    /// Plans the rest of the trip from here.
    fn plan_again(&mut self, me: P) {
        let s = self.road_settings();
        let now = self.tick_num;
        self.stepper.clear_path();
        self.path_target = None;
        let Some(r) = self.ride.as_mut() else { return };
        r.router = shared().router();
        let plan = r.router.route(me, r.goal, &s);
        if !plan.use_road {
            self.off_road();
            return;
        }
        crate::ledger::emit(json!({"event":"road_route","worker":self.name,"from":me.text(),"to":r.goal.text(),"route":plan.summary(),"again":r.replans}));
        r.plan = plan;
        r.leg = 0;
        r.leaving_early = false;
        r.escaping = None;
        r.begin(now);
    }

    /// The last leg, the job's own walking. From a bridge only along the road: to where it may be left, back first.
    fn off_road(&mut self) {
        let (me, now) = (self.feet(), self.tick_num);
        let dimension = self.work_world.dimension.clone();
        let Some(r) = self.ride.as_mut() else { return };
        let st = r.router.closed_at(me, &dimension).filter(|st| !r.router.beside_on_road(st, r.goal));
        let Some(st) = st else {
            self.end_ride(OFF);
            return;
        };
        let mut ways = r.router.escapes(&st);
        if r.rode_backwards {
            ways.reverse();
        }
        let road = r.router.road_name(&st).to_owned();
        self.stepper.clear_path();
        if let Some(way) = ways.into_iter().find(|w| !r.tried[usize::from(w.forward)]) {
            crate::ledger::emit(json!({"event":"road_escape","worker":self.name,"road":road,"pos":self.pose.xyz,
                "to":way.ride.points.last().map(|p| p.text()),"with_traffic":way.with_traffic}));
            r.escaping = Some(way.forward);
            r.leaving_early = false;
            r.plan.legs = vec![Leg::Ride(Arc::new(way.ride))];
            r.leg = 0;
            r.begin(now);
            return;
        }
        crate::ledger::emit(json!({"event":"road_stuck","worker":self.name,"road":road,"pos":self.pose.xyz}));
        r.escaping = None;
        r.stuck = Some(now);
    }

    /// Waiting on a bridge with both ways shut.
    pub(super) fn stuck_on_bridge(&self) -> bool {
        self.ride.as_ref().is_some_and(|r| r.stuck.is_some())
    }

    // ------------------------------------------------------------------ doors

    /// Opens a door just ahead and waits for it. True while it does.
    async fn road_door(&mut self, tx: &mut WireWriter, me: P, ride: &Ride, left: f64) -> Result<bool> {
        let router = shared().router();
        let doors = router.db().road(&ride.road).map(|r| r.doors.clone()).unwrap_or_default();
        let near: Vec<P> = doors.into_iter().filter(|d| me.dist(*d) <= LOOKAHEAD + 4.0 && door_at(&self.world, *d).is_some()).collect();
        for d in &near {
            for y in [d.y, d.y + 1] {
                if !self.world.road_doors.contains(&(d.x, y, d.z)) {
                    self.world.road_doors.push((d.x, y, d.z));
                }
            }
        }
        self.stepper.exact = near.iter().any(|d| self.door_dist(*d) < 3.0);
        for d in near {
            let open = door_at(&self.world, d).is_some_and(schem::is_open);
            let before = left - self.ride.as_ref().map_or(left, |r| r.left(ride, d));
            if !open && before > -0.5 && self.door_dist(d) <= DOOR_REACH {
                self.stepper.clear_path();
                self.click_door(tx, d, true).await?;
                return Ok(true);
            }
        }
        Ok(false)
    }

    fn door_dist(&self, d: P) -> f64 {
        let (dx, dy, dz) = (f64::from(d.x) + 0.5 - self.pose.xyz[0], f64::from(d.y) - self.pose.xyz[1], f64::from(d.z) + 0.5 - self.pose.xyz[2]);
        (dx * dx + dy * dy + dz * dz).sqrt()
    }

    /// Blocks along the ride to the cell before the next closed door.
    fn to_closed_door(&self, ride: &Ride, me: P, left: f64) -> f64 {
        let mut best = f64::MAX;
        for &(x, y, z) in &self.world.road_doors {
            let d = P::new(x, y, z);
            if door_at(&self.world, d).is_none_or(schem::is_open) || me.dist(d) > LOOKAHEAD * 2.0 {
                continue;
            }
            let before = left - self.ride.as_ref().map_or(left, |r| r.left(ride, d));
            if before > 0.0 {
                best = best.min((before - 1.0).max(0.0));
            }
        }
        best
    }

    async fn click_door(&mut self, tx: &mut WireWriter, d: P, opens: bool) -> Result<()> {
        if self.tick_num < self.door_wait || !shared().door_turn(d, opens) {
            return Ok(());
        }
        // (not in step with the bots of other Engines: two clicks at once open it and shut it)
        self.door_wait = self.tick_num + 12 + u64::from(uuid::Uuid::new_v4().as_bytes()[0] % 8);
        let [x, y, z] = self.pose.xyz;
        let (yaw, pitch) = look_at(x, y + 1.62, z, f64::from(d.x) + 0.5, f64::from(d.y) + 0.5, f64::from(d.z) + 0.5);
        self.pose.angles = [yaw, pitch];
        self.block_seq += 1;
        let (dx, dz) = (x - f64::from(d.x) - 0.5, z - f64::from(d.z) - 0.5);
        let face = match (dx.abs() >= dz.abs(), dx > 0.0, dz > 0.0) {
            (true, true, _) => Direction::East,
            (true, false, _) => Direction::West,
            (false, _, true) => Direction::South,
            (false, _, false) => Direction::North,
        };
        tx.send(SB_USE_ITEM_ON, &encode_use_item_on(0, d.x, d.y, d.z, face, [0.5, 0.5, 0.5], false, false, self.block_seq)).await?;
        tx.send(SB_PUNCH, &[]).await?;
        crate::ledger::emit(json!({"event":"road_door","worker":self.name,"door":d.text(),"opens":opens,"pos":self.pose.xyz}));
        if opens && !self.doors_open.contains(&d) {
            self.doors_open.push(d);
        }
        Ok(())
    }

    /// Closes the doors it has gone through, on the road or after it. The last one through does.
    pub(super) async fn mind_doors(&mut self, tx: &mut WireWriter) -> Result<()> {
        if self.world.road_doors.is_empty() {
            return Ok(());
        }
        let me = self.feet();
        // one that somebody else had opened is closed behind this bot as well
        for &(x, y, z) in &self.world.road_doors {
            let d = P::new(x, y, z);
            let lower = !self.world.road_doors.contains(&(x, y - 1, z));
            if lower && self.door_dist(d) < 0.8 && !self.doors_open.contains(&d) {
                self.doors_open.push(d);
            }
        }
        if self.tick_num >= self.door_wait {
            for i in 0..self.doors_open.len() {
                let d = self.doors_open[i];
                let open = door_at(&self.world, d).is_some_and(schem::is_open);
                let dist = self.door_dist(d);
                let to_come = self.ride.as_ref().and_then(|r| match r.plan.legs.get(r.leg) {
                    Some(Leg::Ride(ride)) => Some(r.begun && r.left(ride, me) - r.left(ride, d) > -DOOR_PASSED),
                    _ => None,
                });
                if dist > DOOR_REACH + 1.0 || !open && to_come != Some(true) {
                    self.doors_open.remove(i);
                    break;
                }
                if open && dist > DOOR_PASSED && to_come != Some(true) && !self.someone_at(d) {
                    self.click_door(tx, d, false).await?;
                    break;
                }
            }
        }
        if self.ride.is_none() && self.doors_open.is_empty() {
            let far = |c: &Cell| me.dist(P::from(*c)) > 4.0;
            self.world.road_doors.retain(|c| !far(c));
        }
        Ok(())
    }

    /// Somebody else is in the doorway or about to come through it after this bot: that one closes the door. Who stands on
    /// this bot's side does not count: two that went through side by side each left it to the other.
    fn someone_at(&self, d: P) -> bool {
        let off = |p: [f64; 3]| [p[0] - f64::from(d.x) - 0.5, p[1] - f64::from(d.y), p[2] - f64::from(d.z) - 0.5];
        let me = off(self.pose.xyz);
        self.entities.by_id.values().filter(|e| e.name == "player" && e.id != self.entity_id).any(|e| {
            let o = off(e.xyz);
            let far = o.iter().map(|v| v * v).sum::<f64>().sqrt();
            far < 1.0 || far < 2.5 && o[0] * me[0] + o[2] * me[2] < 0.0
        })
    }
}

impl RoadTrip {
    fn left(&self, ride: &Ride, p: P) -> f64 {
        remaining(ride, &self.after, p, self.progress)
    }

    fn begin(&mut self, now: u64) {
        (self.progress, self.best, self.best_tick, self.fails, self.retry, self.begun) = (0, f64::MAX, now, 0, 0, false);
    }

    /// Whether the fight for this piece may be fought; none on open ground (the job's own rule).
    pub(super) fn may_fight(&self) -> Option<bool> {
        match self.plan.legs.get(self.leg) {
            Some(Leg::Ride(r)) => r.pieces.get(self.progress).map(|p| p.flags.allow_fighting),
            _ => None,
        }
    }

    /// True when piece `i` is ridden in the order of its carriageway's vertices.
    fn forward(&self, r: &Ride, i: usize) -> bool {
        let (p, a, b) = (&r.pieces[i], r.points[i], r.points[i + 1]);
        let Some(c) = self.router.db().carriageway(&p.carriageway) else { return true };
        let Some([v, w]) = c.vertices.get(p.segment as usize..p.segment as usize + 2).and_then(|v| <&[P; 2]>::try_from(v).ok()) else { return true };
        let by = |a: i32, b: i32, v: i32, w: i32| f64::from(b - a) * f64::from(w - v);
        by(a.x, b.x, v.x, w.x) + by(a.y, b.y, v.y, w.y) + by(a.z, b.z, v.z, w.z) >= 0.0
    }

    /// Low on health where it may not fight: to the next exit, and from there straight to the goal.
    fn leave_early(&mut self, ride: &Ride) {
        self.leaving_early = true;
        let exit = (self.progress..ride.pieces.len()).find(|i| ride.pieces[*i].exit_here).unwrap_or(ride.pieces.len() - 1);
        let cut = Ride { points: ride.points[..exit + 2].to_vec(), pieces: ride.pieces[..=exit].to_vec(), ..ride.clone() };
        self.plan.legs[self.leg] = Leg::Ride(Arc::new(cut));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::harlem::router::Piece;

    fn ride(points: &[(i32, i32, i32)]) -> Ride {
        let piece = Piece { carriageway: "a/0".into(), segment: 0, width: 3, headroom: 3, flags: Flags::default(), exit_here: false, closed_off: true };
        Ride { road: "a".into(), name: "A".into(), points: points.iter().map(|p| P::from(*p)).collect(), pieces: vec![piece; points.len() - 1] }
    }

    #[test]
    fn the_target_runs_ahead_round_a_bend() {
        let r = ride(&[(0, 64, 0), (20, 64, 0), (20, 64, 40)]);
        let me = P::new(10, 64, 0);
        assert_eq!(ahead(&r, me, 0, 24.0), (P::new(20, 64, 14), 1));
        assert_eq!(ahead(&r, me, 0, 5.0), (P::new(15, 64, 0), 0));
        assert_eq!(ahead(&r, me, 0, 500.0), (P::new(20, 64, 40), 1));
        assert!((remaining(&r, &lengths(&r), me, 0) - 50.0).abs() < 1e-9);
        assert_eq!(advance(&r, P::new(20, 64, 9), 0), 1);
        assert_eq!(advance(&r, P::new(5, 64, 0), 1), 1, "never back");
    }
}
