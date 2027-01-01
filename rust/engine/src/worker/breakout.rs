//! The way out of a place no other move leads out of: dug through rock beside a pit, or swum out from under a floor.
use super::*;
use std::cmp::Reverse;
use std::collections::BinaryHeap;

type Pos = (i32, i32, i32);
/// Ticks for one cell of a way: three blocks of stone by hand and a bit.
const ONE_CELL: u64 = 500;
const SIDES: [(i32, i32); 4] = [(1, 0), (0, 1), (-1, 0), (0, -1)];

/// A way out under way: its cells (the first is where it began), the next one, and until when it has to be there.
#[derive(Clone, Debug)]
pub(super) struct BreakOut {
    way: Vec<Pos>,
    next: usize,
    until: u64,
}

/// This block can go and no fluid runs anywhere it is not already. (Between water and water nothing is held back: a bot in
/// the flooded hole under the base stood for days between three blocks it took for a dam.)
pub(super) fn holds_nothing_back(world: &World, b: Pos) -> bool {
    let round = SIDES.map(|(dx, dz)| (b.0 + dx, b.1, b.2 + dz));
    let (over, under) = ((b.0, b.1 + 1, b.2), (b.0, b.1 - 1, b.2));
    if world.is_unbreakable(b.0, b.1, b.2)
        || round.iter().chain([&over, &under]).any(|c| world.info(c.0, c.1, c.2).is_none() || world.is_lava(c.0, c.1, c.2))
        || world.loosens_fluid(b, true)
    {
        return false;
    }
    !world.touches_fluid_side_or_top(b.0, b.1, b.2)
        || round.iter().chain([&under]).all(|c| world.is_solid(c.0, c.1, c.2) || world.is_water(c.0, c.1, c.2))
}

/// What has to be open for a step from one cell of a way to the next.
fn room(from: Pos, to: Pos) -> Vec<Pos> {
    let mut v = Vec::with_capacity(3);
    if to.1 > from.1 {
        v.push((from.0, from.1 + 2, from.2));
    } else if to.1 < from.1 && (from.0, from.2) != (to.0, to.2) {
        v.push((to.0, from.1 + 1, to.2));
    }
    if (from.0, from.2) != (to.0, to.2) || to.1 > from.1 {
        v.push((to.0, to.1 + 1, to.2));
    }
    if (from.0, from.2) != (to.0, to.2) || to.1 < from.1 {
        v.push((to.0, to.1, to.2));
    }
    v
}

/// How a cell of a way was reached.
#[derive(Clone, Copy, PartialEq, Eq)]
enum How {
    Walked,
    Swum,
    Dug,
}

/// The cells it gets to from `from` on foot, with nothing dug or placed and no fall deeper than 3: at most 1500.
fn walk(world: &World, from: Pos) -> HashSet<Pos> {
    let open = |c: Pos| movement::is_open_for_body(world, c.0, c.1, c.2);
    let mut got = HashSet::from([from]);
    let mut next = vec![from];
    while let Some(cur) = next.pop().filter(|_| got.len() < 1500) {
        for (dx, dz) in SIDES {
            let to = (cur.0 + dx, cur.1, cur.2 + dz);
            let up = (to.0, to.1 + 1, to.2);
            let land = if open(to) && open(up) {
                (0..=3).map(|d| (to.0, to.1 - d, to.2)).take_while(|c| open(*c)).find(|c| world.holds(c.0, c.1 - 1, c.2) || world.is_water(c.0, c.1, c.2))
            } else {
                (open(up) && open((to.0, to.1 + 2, to.2)) && open((cur.0, cur.1 + 2, cur.2)) && world.holds(to.0, to.1, to.2)).then_some(up)
            };
            if let Some(c) = land.filter(|c| got.insert(*c)) {
                next.push(c);
            }
        }
    }
    got
}

/// The way from `here` with the least to dig to a cell under the open sky that leads on, and not only back to `here`: on a
/// shelf in the airport's pit the next block of the shelf was the way out, 23 times in 2 minutes.
pub(super) fn way_out(world: &World, here: Pos) -> Option<Vec<Pos>> {
    // blocks up to the open sky: a step up in rock costs three to dig (without that the search never got out of a cliff)
    let mut roofs: HashMap<(i32, i32), i32> = HashMap::new();
    let mut to_go = |c: Pos| {
        let top = roofs.entry((c.0, c.2)).or_insert_with(|| (here.1 - 32..here.1 + 96).rev().find(|&y| world.is_solid(c.0, y, c.2)).unwrap_or(i32::MIN));
        (*top + 1).saturating_sub(c.1).max(0) * 110
    };
    let mut open = BinaryHeap::from([Reverse((to_go(here), 0i32, here))]);
    // (cost, from where, and how: where it walks to, it could have gone all along)
    let mut seen: HashMap<Pos, (i32, Pos, How)> = HashMap::from([(here, (0, here, How::Walked))]);
    let mut inside: HashSet<Pos> = HashSet::new();
    let mut looked = 0;
    while let Some(Reverse((_, g, cur))) = open.pop() {
        if g > seen[&cur].0 {
            continue;
        }
        looked += 1;
        if looked > 12_000 {
            return None;
        }
        let how = seen[&cur].2;
        let sky = how != How::Walked && to_go(cur) == 0 && !inside.contains(&cur);
        if sky && how == How::Dug {
            let round = walk(world, cur);
            if round.iter().any(|c| seen.get(c).is_some_and(|s| s.2 == How::Walked)) {
                inside.extend(round);
            }
        }
        if sky && !inside.contains(&cur) && movement::find_path(world, cur, |x, _, z| (x - cur.0).abs().max((z - cur.2).abs()) > 10, |_, _, _| 0, 2000).is_some() {
            let mut way = vec![cur];
            while way[way.len() - 1] != here {
                way.push(seen[&way[way.len() - 1]].1);
            }
            way.reverse();
            return Some(way);
        }
        let side = SIDES.iter().flat_map(|&(dx, dz)| [0, 1, -1].map(|dy| (cur.0 + dx, cur.1 + dy, cur.2 + dz)));
        for to in side.chain([(cur.0, cur.1 + 1, cur.2), (cur.0, cur.1 - 1, cur.2)]) {
            if (to.0 - here.0).abs().max((to.2 - here.2).abs()) > 32 {
                continue;
            }
            let wet = |c: Pos| world.is_water(c.0, c.1, c.2);
            let under = (to.0, to.1 - 1, to.2);
            let swims = wet(to) || wet(under);
            // (up or down on the spot only in water)
            if !(swims || (cur.0, cur.2) != (to.0, to.2) && world.holds(under.0, under.1, under.2)) {
                continue;
            }
            // (afloat there is nothing to jump from)
            if to.1 > cur.1 && !wet(to) && !world.holds(cur.0, cur.1 - 1, cur.2) && !wet(cur) {
                continue;
            }
            // (beside a dry cell of the way, dug by then, a block with water at it is a dam, whatever is round it now)
            let touches = |c: Pos| world.touches_fluid_side_or_top(c.0, c.1, c.2);
            let floods = wet(cur) || world.is_solid(cur.0, cur.1, cur.2) && touches(cur);
            let mut cost = 10 + if wet((to.0, to.1 + 1, to.2)) { 20 } else { 0 };
            let mut by = if how == How::Walked && wet((to.0, to.1 + 1, to.2)) { How::Swum } else { how };
            let free = room(cur, to).into_iter().all(|c| {
                if movement::is_open_for_body(world, c.0, c.1, c.2) {
                    return true;
                }
                cost += 40;
                by = How::Dug;
                world.is_solid(c.0, c.1, c.2) && (floods || !touches(c)) && holds_nothing_back(world, c)
            });
            // (a way that winds up round itself has dug the floor of its own next steps: a bot stood two minutes before one)
            let mut back = (cur, 0);
            let holds = swims || loop {
                let from = seen[&back.0].1;
                if from == back.0 || back.1 > 24 {
                    break true;
                }
                if under == from || under == (from.0, from.1 + 1, from.2) || room(from, back.0).contains(&under) {
                    break false;
                }
                back = (from, back.1 + 1);
            };
            let g = g + cost;
            if free && holds && seen.get(&to).is_none_or(|s| g < s.0) {
                seen.insert(to, (g, cur, by));
                open.push(Reverse((g + to_go(to), g, to)));
            }
        }
    }
    None
}

/// How many blocks of a pillar lead from `here` to a cell beside it that can be stood in: at most `most`.
pub(super) fn pillar_to_edge(world: &World, here: Pos, most: i32) -> Option<i32> {
    (1..=most)
        .take_while(|n| !world.is_solid(here.0, here.1 + n + 1, here.2))
        .find(|n| {
            SIDES.iter().any(|(dx, dz)| {
                let c = (here.0 + dx, here.1 + n, here.2 + dz);
                let jump = !world.is_solid(here.0, here.1 + n + 2, here.2);
                let stands = |y: i32| movement::is_standable_dry(world, c.0, y, c.2);
                stands(c.1) || jump && stands(c.1 + 1)
            })
        })
}

impl WorkerState {
    /// Every other way out has failed. With nothing else to place, gravel or sand (they hold as a pillar); or a way dug or
    /// swum. True when there is one.
    pub(super) async fn start_break_out(&mut self, tx: &mut WireWriter, here: Pos) -> Result<bool> {
        if self.active_suite.is_some() || self.active_lease.as_ref().is_none_or(|l| l.tunnel.is_some()) || self.tick_num < self.break_out_again {
            return Ok(false);
        }
        if self.stepper.on_ground && !self.stepper.in_water && !self.inv.has_placeable_block(None) {
            let loose = ["gravel", "sand", "red_sand"].map(|n| (n, self.inv.count_item_named(n))).into_iter().max_by_key(|n| n.1);
            if let Some((name, n)) = loose.filter(|l| l.1 > 0) {
                if let Some(up) = pillar_to_edge(&self.world, here, n as i32) {
                    crate::ledger::emit(json!({"event":"loose_pillar","worker":self.name,"pos":self.pose.xyz,"of":name,"up":up}));
                    self.stepper.clear_path();
                    self.path_target = None;
                    self.loose_pillar = Some(((here.0, here.1 + up, here.2), name, self.tick_num + 200));
                    return self.step_break_out(tx).await;
                }
            }
        }
        // (a search through rock: not every tick)
        self.break_out_again = self.tick_num + 100;
        let way = way_out(&self.world, here);
        crate::ledger::emit(json!({"event":"break_out","worker":self.name,"pos":self.pose.xyz,"way":way}));
        let Some(way) = way else { return Ok(false) };
        self.stepper.clear_path();
        self.path_target = None;
        self.break_out = Some(BreakOut { until: self.tick_num + ONE_CELL, way, next: 1 });
        Ok(true)
    }

    /// On along the way out: what is in the way of the next cell dug, then on to it. True when it used the tick.
    pub(super) async fn step_break_out(&mut self, tx: &mut WireWriter) -> Result<bool> {
        let mut here = self.pose.block_pos();
        if let Some((top, name, until)) = self.loose_pillar {
            if (here.0, here.2) != (top.0, top.2) || self.stepper.on_ground && here.1 >= top.1 || self.tick_num > until {
                self.loose_pillar = None;
                return Ok(false);
            }
            // (the block goes under the feet in the middle of the jump: every tick asks)
            let cell = self.pillar_target_cell(top.0, top.2);
            if matches!(self.try_place_block_opts(tx, cell, Some(name), true).await?, PlaceOutcome::Placed) {
                self.pillar_cells.insert(cell);
            }
            return Ok(true);
        }
        let Some(mut b) = self.break_out.take() else { return Ok(false) };
        // (bobbing at the surface, it is in one cell and the one over it by turns)
        let near = |a: Pos, c: Pos, wet: bool| (a.0, a.2) == (c.0, c.2) && (a.1 == c.1 || wet && (a.1 - c.1).abs() == 1);
        let wet = self.stepper.in_water;
        if let Some(i) = (b.next..b.way.len()).rev().find(|&i| near(here, b.way[i], wet)) {
            b.next = i + 1;
            b.until = self.tick_num + ONE_CELL;
            here = b.way[i];
        }
        let last = b.way[b.next - 1];
        let off = (here.0 - last.0).abs() + (here.2 - last.2).abs() > 2 || (here.1 - last.1).abs() > 2;
        if b.next >= b.way.len() || off || self.tick_num > b.until {
            crate::ledger::emit(json!({"event":"break_out_end","worker":self.name,"pos":self.pose.xyz,"out":b.next >= b.way.len(),"off":off,"next":b.way.get(b.next)}));
            return Ok(false);
        }
        let shut = |s: &Self, i: usize| room(b.way[i - 1], b.way[i]).into_iter().find(|c| s.world.is_solid(c.0, c.1, c.2));
        if let Some(c) = shut(self, b.next) {
            if !holds_nothing_back(&self.world, c) {
                crate::ledger::emit(json!({"event":"break_out_end","worker":self.name,"pos":self.pose.xyz,"holds":c}));
                return Ok(false);
            }
            self.stepper.clear_path();
            self.break_out_cell = Some(c);
            let r = self.drive_break(tx, c).await;
            self.break_out_cell = None;
            let r = r?;
            if matches!(r, DigResult::Unbreakable | DigResult::Wet) {
                crate::ledger::emit(json!({"event":"break_out_end","worker":self.name,"pos":self.pose.xyz,"refused":c,"by":format!("{r:?}")}));
                return Ok(false);
            }
        } else if !self.stepper.has_path() {
            let to = b.way[b.next];
            let floats = self.world.is_water(to.0, to.1, to.2) || self.world.is_water(to.0, to.1 - 1, to.2);
            if !floats && !self.world.holds(to.0, to.1 - 1, to.2) {
                crate::ledger::emit(json!({"event":"break_out_end","worker":self.name,"pos":self.pose.xyz,"no_floor":to}));
                return Ok(false);
            }
            let open = (b.next..b.way.len()).take_while(|&i| shut(self, i).is_none()).map(|i| b.way[i]);
            let start = (!near(self.pose.block_pos(), last, false)).then_some(last);
            self.stepper.set_path(start.into_iter().chain(open).collect());
            self.path_target = None;
        }
        self.break_out = Some(b);
        Ok(true)
    }
}
