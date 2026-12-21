//! BuildTools module: `DRAIN`, `FLOOD`, `Escape`, and `Zones` / `Avoid` helpers.
//!
//! Ported from Java `dev.buildtools.*` (`DrainProcess`, `FillProcess`, `EscapeProcess`, `Zones`, `Avoid`).

use crate::protocol::Pose;
use crate::world::World;
use manhattan_core::work::Box3;
use std::collections::HashSet;

fn dist_sq_block(pose: &Pose, x: i32, y: i32, z: i32) -> f64 {
    let dx = (x as f64 + 0.5) - pose.xyz[0];
    let dy = (y as f64 + 0.5) - (pose.xyz[1] + 1.62);
    let dz = (z as f64 + 0.5) - pose.xyz[2];
    dx * dx + dy * dy + dz * dz
}

fn in_any_box(boxes: &[Box3], x: i32, y: i32, z: i32) -> bool {
    boxes.iter().any(|b| {
        x >= b.x && x <= b.east && y >= b.y && y <= b.top && z >= b.z && z <= b.south
    })
}

/// A named avoidance or safe zone (`dev.buildtools.Zones` / `Avoid`).
#[derive(Debug, Clone, Default)]
pub struct ZoneSet {
    pub avoid: Vec<Box3>,
    pub safe: Vec<Box3>,
}

impl ZoneSet {
    pub fn is_avoided(&self, x: i32, y: i32, z: i32) -> bool {
        if in_any_box(&self.safe, x, y, z) {
            return false;
        }
        in_any_box(&self.avoid, x, y, z)
    }

    pub fn add_avoid(&mut self, b: Box3) {
        self.avoid.push(b);
    }

    pub fn add_safe(&mut self, b: Box3) {
        self.safe.push(b);
    }
}

/// Next action for draining fluids (`DRAIN`, ported from `dev.buildtools.DrainProcess`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DrainAction {
    /// Place a solid filler block into a fluid cell (source preferred, top-down).
    PlaceFiller((i32, i32, i32)),
    /// Break a temporary filler block we previously placed once fluids around it are gone.
    BreakFiller((i32, i32, i32)),
}

/// Pick the next `DRAIN` action inside `boxes`.
///
/// Strategy:
/// 1. Fill fluid source blocks first (top-down, closest to player) so flowing fluid disappears.
/// 2. Then fill any remaining flowing fluid blocks inside `boxes`.
/// 3. Once no fluids remain in `boxes`, dig out any temporary filler blocks recorded in `placed_fillers`.
pub fn pick_drain_action(
    world: &World,
    boxes: &[Box3],
    pose: &Pose,
    placed_fillers: &[(i32, i32, i32)],
    skipped: &HashSet<(i32, i32, i32)>,
) -> Option<DrainAction> {
    let mut best_source: Option<(i32, f64, (i32, i32, i32))> = None;
    let mut best_flow: Option<(i32, f64, (i32, i32, i32))> = None;
    for b in boxes {
        for y in (b.y..=b.top).rev() {
            for z in b.z..=b.south {
                for x in b.x..=b.east {
                    if skipped.contains(&(x, y, z)) {
                        continue;
                    }
                    if !world.is_fluid(x, y, z) {
                        continue;
                    }
                    let d2 = dist_sq_block(pose, x, y, z);
                    let entry = (y, d2, (x, y, z));
                    if world.is_fluid_source(x, y, z) {
                        if best_source
                            .is_none_or(|(by, bd, _)| y > by || (y == by && d2 < bd))
                        {
                            best_source = Some(entry);
                        }
                    } else if best_flow
                        .is_none_or(|(by, bd, _)| y > by || (y == by && d2 < bd))
                    {
                        best_flow = Some(entry);
                    }
                }
            }
        }
    }
    if let Some((_, _, p)) = best_source.or(best_flow) {
        return Some(DrainAction::PlaceFiller(p));
    }
    // No fluid left inside boxes: break any temporary fillers still standing.
    let mut best_break: Option<(i32, f64, (i32, i32, i32))> = None;
    for &(x, y, z) in placed_fillers {
        if skipped.contains(&(x, y, z)) || !in_any_box(boxes, x, y, z) {
            continue;
        }
        if world.is_air(x, y, z) || world.is_fluid(x, y, z) {
            continue;
        }
        let d2 = dist_sq_block(pose, x, y, z);
        if best_break.is_none_or(|(by, bd, _)| y > by || (y == by && d2 < bd)) {
            best_break = Some((y, d2, (x, y, z)));
        }
    }
    best_break.map(|(_, _, p)| DrainAction::BreakFiller(p))
}

/// Pick the next water/fluid source cell to place for a `FLOOD` task.
///
/// Places bottom-up, prioritizing cells that already have a solid support below or adjacent,
/// and prefers checkerboard source coordinates `(x + z) % 2 == 0` so infinite water sources form
/// naturally across the plane.
pub fn pick_flood_cell(
    world: &World,
    boxes: &[Box3],
    pose: &Pose,
    skipped: &HashSet<(i32, i32, i32)>,
) -> Option<(i32, i32, i32)> {
    let mut best: Option<(i32, u8, f64, (i32, i32, i32))> = None;
    for b in boxes {
        for y in b.y..=b.top {
            for z in b.z..=b.south {
                for x in b.x..=b.east {
                    if skipped.contains(&(x, y, z)) {
                        continue;
                    }
                    if world.is_fluid_source(x, y, z) {
                        continue;
                    }
                    // Only flood air or flowing water cells (never break solid walls).
                    if !(world.is_air(x, y, z) || (world.is_water(x, y, z) && !world.is_fluid_source(x, y, z))) {
                        continue;
                    }
                    let has_support = world.find_place_support(x, y, z).is_some();
                    let checkerboard = (x + z).rem_euclid(2) == 0;
                    let prio = match (has_support, checkerboard) {
                        (true, true) => 0,
                        (true, false) => 1,
                        (false, true) => 2,
                        (false, false) => 3,
                    };
                    let d2 = dist_sq_block(pose, x, y, z);
                    if best.is_none_or(|(by, bp, bd, _)| {
                        y < by || (y == by && (prio < bp || (prio == bp && d2 < bd)))
                    }) {
                        best = Some((y, prio, d2, (x, y, z)));
                    }
                }
            }
        }
    }
    best.map(|(_, _, _, p)| p)
}

/// Escape plan for `dev.buildtools.EscapeProcess` when stuck in lava, drowning, or a 1x1 pit.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EscapeAction {
    /// Pillar straight up by placing a block under feet while jumping.
    PillarUp((i32, i32, i32)),
    /// Break an overhead block to create headroom to swim/climb out.
    BreakAbove((i32, i32, i32)),
    /// Move horizontally to an adjacent safer cell (out of lava/water).
    StepTo((i32, i32, i32)),
}

/// Decide the best immediate escape action from the player's current cell, if trapped.
pub fn pick_escape_action(world: &World, pose: &Pose) -> Option<EscapeAction> {
    let bx = pose.xyz[0].floor() as i32;
    let by = pose.xyz[1].floor() as i32;
    let bz = pose.xyz[2].floor() as i32;

    let in_lava = world.is_lava(bx, by, bz) || world.is_lava(bx, by + 1, bz);
    let in_water_head = world.is_water(bx, by + 1, bz);

    if in_lava || in_water_head {
        // First look for an adjacent dry standable cell at feet or +1.
        for (dx, dz) in [(1, 0), (-1, 0), (0, 1), (0, -1)] {
            for dy in [0, 1] {
                let nx = bx + dx;
                let ny = by + dy;
                let nz = bz + dz;
                if world.is_solid(nx, ny - 1, nz)
                    && world.is_passable(nx, ny, nz)
                    && world.is_passable(nx, ny + 1, nz)
                    && !world.is_lava(nx, ny, nz)
                    && !world.is_lava(nx, ny + 1, nz)
                {
                    return Some(EscapeAction::StepTo((nx, ny, nz)));
                }
            }
        }
        // Otherwise break ceiling if blocked so we can swim/pillar up.
        if world.is_solid(bx, by + 2, bz) && !world.is_unbreakable(bx, by + 2, bz) {
            return Some(EscapeAction::BreakAbove((bx, by + 2, bz)));
        }
        if !world.is_solid(bx, by + 2, bz) {
            return Some(EscapeAction::PillarUp((bx, by, bz)));
        }
    }

    // Check 1x1 pit: surrounded on all 4 horizontal sides at +1 (cannot step up out).
    let blocked_sides = [(1, 0), (-1, 0), (0, 1), (0, -1)]
        .iter()
        .filter(|(dx, dz)| {
            world.is_solid(bx + dx, by, bz + dz) && world.is_solid(bx + dx, by + 1, bz + dz)
        })
        .count();
    if blocked_sides == 4 && world.is_passable(bx, by + 2, bz) {
        return Some(EscapeAction::PillarUp((bx, by, bz)));
    }

    None
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::registry;
    use crate::world::{ChunkColumn, SectionStorage};

    fn make_world() -> World {
        let mut world = World::default();
        for cx in -1..=0 {
            for cz in -1..=0 {
                world.chunks.insert(
                    (cx, cz),
                    ChunkColumn {
                        min_y: 0,
                        sections: vec![SectionStorage::Uniform(0); 8],
                    },
                );
            }
        }
        world
    }

    #[test]
    fn drain_fills_sources_before_breaking_fillers() {
        let mut world = make_world();
        let water_state = registry::find_block_by_name("water").unwrap().start_id;
        let stone_state = registry::find_block_by_name("stone").unwrap().start_id;
        world.set_block(0, 64, 0, water_state);
        world.set_block(1, 64, 0, stone_state);

        let b = Box3::new(0, 64, 0, 2, 64, 0).unwrap();
        let pose = Pose { xyz: [0.5, 64.0, 0.5], ..Default::default() };
        let skipped = HashSet::new();

        // Water still present -> place filler first.
        let act = pick_drain_action(&world, &[b], &pose, &[(1, 64, 0)], &skipped);
        assert_eq!(act, Some(DrainAction::PlaceFiller((0, 64, 0))));

        // Once water is replaced -> break filler.
        world.set_block(0, 64, 0, stone_state);
        let act2 = pick_drain_action(&world, &[b], &pose, &[(1, 64, 0)], &skipped);
        assert_eq!(act2, Some(DrainAction::BreakFiller((1, 64, 0))));
    }

    #[test]
    fn flood_picks_bottom_supported_checkerboard_first() {
        let mut world = make_world();
        let stone = registry::find_block_by_name("stone").unwrap().start_id;
        for x in 0..=2 {
            world.set_block(x, 63, 0, stone);
        }
        let b = Box3::new(0, 64, 0, 2, 65, 0).unwrap();
        let pose = Pose { xyz: [0.5, 64.0, 0.5], ..Default::default() };
        let skipped = HashSet::new();

        let cell = pick_flood_cell(&world, &[b], &pose, &skipped);
        assert_eq!(cell, Some((0, 64, 0)));
    }

    #[test]
    fn escape_detects_lava_and_one_by_one_pit() {
        let mut world = make_world();
        let stone = registry::find_block_by_name("stone").unwrap().start_id;
        let lava = registry::find_block_by_name("lava").unwrap().start_id;
        world.set_block(0, 64, 0, lava);
        world.set_block(1, 63, 0, stone);
        let pose = Pose { xyz: [0.5, 64.0, 0.5], ..Default::default() };
        assert_eq!(pick_escape_action(&world, &pose), Some(EscapeAction::StepTo((1, 64, 0))));

        let mut pit = make_world();
        for (dx, dz) in [(1, 0), (-1, 0), (0, 1), (0, -1)] {
            pit.set_block(dx, 64, dz, stone);
            pit.set_block(dx, 65, dz, stone);
        }
        assert_eq!(pick_escape_action(&pit, &pose), Some(EscapeAction::PillarUp((0, 64, 0))));
    }

    #[test]
    fn zone_set_safe_overrides_avoid() {
        let mut zones = ZoneSet::default();
        zones.add_avoid(Box3::new(0, 0, 0, 10, 10, 10).unwrap());
        zones.add_safe(Box3::new(4, 4, 4, 6, 6, 6).unwrap());
        assert!(zones.is_avoided(2, 2, 2));
        assert!(!zones.is_avoided(5, 5, 5));
    }
}
