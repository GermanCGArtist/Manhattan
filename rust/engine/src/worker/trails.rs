//! Ground the bots have walked, one map for all of them: the way back to a place too far off to see. A bot knows only the
//! chunks round it, and where it may neither dig nor build the way home can first lead hundreds of blocks the other way.

use std::cmp::Reverse;
use std::collections::{BinaryHeap, HashMap, HashSet};
use std::sync::{Mutex, OnceLock};

type Pos = (i32, i32, i32);

/// A start this far from a walked spot, sideways, is on it.
const NEAR: i32 = 8;
/// A walked spot this far off is still walked to, to get onto a way that leads there.
const OFF: i32 = 40;
/// A way that ends this near the place gets there.
const HOME: f64 = 48.0;

#[derive(Default)]
pub(super) struct Trails {
    /// One walked spot per cell of 4 by 4, and the spots walked to from it.
    at: Vec<Pos>,
    on: Vec<Vec<u32>>,
    cells: HashMap<Pos, u32>,
}

impl Trails {
    fn cell(p: Pos) -> Pos {
        (p.0 >> 2, p.1, p.2 >> 2)
    }

    fn node(&mut self, p: Pos) -> u32 {
        *self.cells.entry(Self::cell(p)).or_insert_with(|| {
            self.at.push(p);
            self.on.push(Vec::new());
            self.at.len() as u32 - 1
        })
    }

    /// A bot walked from `a` to `b`; `back` when it can walk it the other way too (no drop of 2 or more).
    pub(super) fn step(&mut self, a: Pos, b: Pos, back: bool) {
        let (i, j) = (self.node(a), self.node(b));
        if i == j {
            return;
        }
        for (from, to, ok) in [(i, j, true), (j, i, back)] {
            let on = &mut self.on[from as usize];
            if ok && !on.contains(&to) {
                on.push(to);
            }
        }
    }

    /// The way from `a` to `b` led nowhere (a pillar taken down, a hole dug across it).
    pub(super) fn forget(&mut self, a: Pos, b: Pos) {
        if let (Some(&i), Some(&j)) = (self.cells.get(&Self::cell(a)), self.cells.get(&Self::cell(b))) {
            self.on[i as usize].retain(|&n| n != j);
        }
    }

    /// The walked way from near `start` to `goal` (by the map alone), at least 32 nearer to it at its end. Only one that
    /// gets there: half a way led to a hilltop with nowhere on. With none from right here, from a walked spot a short walk
    /// off.
    pub(super) fn way(&self, start: Pos, goal: Pos) -> Option<Vec<Pos>> {
        self.way_within(start, goal, HOME)
    }

    /// The same to a section nobody has been to yet: one that ends at half the distance will do.
    pub(super) fn way_to_work(&self, start: Pos, goal: Pos) -> Option<Vec<Pos>> {
        let half = f64::from(start.0 - goal.0).hypot(f64::from(start.2 - goal.2)) / 2.0;
        self.way_within(start, goal, HOME).or_else(|| self.way_within(start, goal, half.max(HOME)))
    }

    fn way_within(&self, start: Pos, goal: Pos, ends: f64) -> Option<Vec<Pos>> {
        self.way_from(start, goal, NEAR, 2, ends).or_else(|| self.way_from(start, goal, OFF, 8, ends))
    }

    fn way_from(&self, start: Pos, goal: Pos, wide: i32, high: i32, ends: f64) -> Option<Vec<Pos>> {
        let off = |p: Pos| f64::from(p.0 - goal.0).hypot(f64::from(p.2 - goal.2));
        let mut from: HashMap<u32, u32> = HashMap::new();
        let mut open = BinaryHeap::new();
        let mut seen = HashSet::new();
        for (i, p) in self.at.iter().enumerate() {
            let d = (p.0 - start.0).abs().max((p.2 - start.2).abs());
            if d <= wide && (p.1 - start.1).abs() <= high {
                open.push(Reverse((d, i as u32, i as u32)));
            }
        }
        let mut best: Option<(f64, u32)> = None;
        while let Some(Reverse((g, i, via))) = open.pop() {
            if !seen.insert(i) {
                continue;
            }
            from.insert(i, via);
            let p = self.at[i as usize];
            if best.is_none_or(|b| off(p) < b.0) {
                best = Some((off(p), i));
                if off(p) < 4.0 {
                    break;
                }
            }
            for &n in &self.on[i as usize] {
                if !seen.contains(&n) {
                    let q = self.at[n as usize];
                    open.push(Reverse((g + (q.0 - p.0).abs().max((q.2 - p.2).abs()).max(1), n, i)));
                }
            }
        }
        let (_, mut i) = best.filter(|b| b.0 <= ends && b.0 + 32.0 < off(start))?;
        let mut way = vec![self.at[i as usize]];
        while from[&i] != i {
            i = from[&i];
            way.push(self.at[i as usize]);
        }
        way.reverse();
        Some(way)
    }
}

pub(super) fn trails() -> std::sync::MutexGuard<'static, Trails> {
    static TRAILS: OnceLock<Mutex<Trails>> = OnceLock::new();
    TRAILS.get_or_init(Default::default).lock().unwrap_or_else(|e| e.into_inner())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_way_home_leads_round_where_it_was_walked() {
        let mut t = Trails::default();
        // walked from home at x 0 east to 200, south, and back west to x 0 at z 100
        let mut path: Vec<Pos> = (0..=50).map(|i| (i * 4, 64, 0)).collect();
        path.extend((1..=25).map(|i| (200, 64, i * 4)));
        path.extend((1..=50).map(|i| (200 - i * 4, 64, 100)));
        for w in path.windows(2) {
            t.step(w[0], w[1], true);
        }
        let home = (0, 64, 0);
        let way = t.way((1, 64, 101), home).unwrap();
        assert_eq!(way.last(), Some(&home));
        assert!(way.iter().any(|p| p.0 == 200), "{way:?}");
        // a ledge it dropped down on the way out is not climbed back
        let mut t = Trails::default();
        t.step((0, 70, 0), (200, 64, 0), false);
        assert!(t.way((200, 64, 0), (0, 70, 0)).is_none());
        t.step((200, 64, 0), (0, 70, 0), true);
        assert!(t.way((200, 64, 0), (0, 70, 0)).is_some());
        // to a section 90 past its end: no way home, but one to work
        assert!(t.way((200, 64, 0), (-90, 70, 0)).is_none());
        assert!(t.way_to_work((200, 64, 0), (-90, 70, 0)).is_some());
        // not one that ends hardly nearer
        assert!(t.way_to_work((200, 64, 0), (-400, 70, 0)).is_none());
        t.forget((200, 64, 0), (0, 70, 0));
        assert!(t.way((200, 64, 0), (0, 70, 0)).is_none());
    }
}
