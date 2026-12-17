//! Live player inventory, enchantment/mob-effect tracking, tool selection, and block supply lookup.

use crate::protocol::{MOB_EFFECT_HASTE, MOB_EFFECT_MINING_FATIGUE};
use crate::registry::{break_ticks, item_info};
use crate::wire::{num, read_i16, read_u8};
use anyhow::{ensure, Result};

const COMP_MAX_STACK_SIZE: usize = 1;
const COMP_MAX_DAMAGE: usize = 2;
const COMP_DAMAGE: usize = 3;
const COMP_UNBREAKABLE: usize = 4;
const COMP_ENCHANTMENTS: usize = 13;
const COMP_REPAIR_COST: usize = 19;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SlotItem {
    pub item_id: u32,
    pub count: u32,
    pub efficiency: u8,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SlotChoice {
    Hotbar(u8),
    SwapFromInv { inv_slot: u8, hotbar_slot: u8 },
}

#[derive(Debug, Clone)]
pub struct Inventory {
    /// Player container slots `0..=45` (`36..=44` are hotbar `0..=8`, `9..=35` main, `45` offhand).
    pub slots: [Option<SlotItem>; 46],
    pub state_id: i32,
    pub held_hotbar: u8,
    pub haste_amp: Option<u8>,
    pub fatigue_amp: Option<u8>,
    pub efficiency_ench_id: Option<usize>,
}

impl Default for Inventory {
    fn default() -> Self {
        Self {
            slots: [None; 46],
            state_id: 0,
            held_hotbar: 0,
            haste_amp: None,
            fatigue_amp: None,
            efficiency_ench_id: None,
        }
    }
}

impl Inventory {
    pub fn hotbar_item(&self, hotbar: u8) -> Option<&SlotItem> {
        let idx = 36 + usize::from(hotbar.min(8));
        self.slots.get(idx).and_then(|s| s.as_ref())
    }

    #[allow(dead_code)]
    pub fn held_item(&self) -> Option<&SlotItem> {
        self.hotbar_item(self.held_hotbar)
    }

    pub fn apply_set_held_slot(&mut self, mut data: &[u8]) -> Result<()> {
        let slot = num(&mut data)?;
        self.held_hotbar = (slot.min(8)) as u8;
        Ok(())
    }

    pub fn apply_set_content(&mut self, mut data: &[u8]) -> Result<()> {
        let cid = num(&mut data)?;
        let sid = num(&mut data)? as i32;
        if cid != 0 {
            return Ok(());
        }
        self.state_id = sid;
        let len = num(&mut data)?;
        let mut parsed_all = true;
        for i in 0..len {
            let (stack, patch_ok) = decode_item_stack(&mut data, self.efficiency_ench_id)?;
            if i < self.slots.len() {
                self.slots[i] = stack;
            }
            if !patch_ok {
                parsed_all = false;
                break;
            }
        }
        if !parsed_all {
            // Remaining stacks had an unknown un-delimited component type; earlier slots stay valid.
            return Ok(());
        }
        Ok(())
    }

    pub fn apply_set_slot(&mut self, mut data: &[u8]) -> Result<()> {
        let cid = num(&mut data)?;
        let sid = num(&mut data)? as i32;
        let slot = read_i16(&mut data)?;
        if cid != 0 {
            return Ok(());
        }
        self.state_id = sid;
        if slot >= 0 && (slot as usize) < self.slots.len() {
            let (stack, _patch_ok) = decode_item_stack(&mut data, self.efficiency_ench_id)?;
            self.slots[slot as usize] = stack;
        }
        Ok(())
    }

    pub fn apply_set_player_inventory(&mut self, mut data: &[u8]) -> Result<()> {
        let player_slot = num(&mut data)?;
        let (stack, _patch_ok) = decode_item_stack(&mut data, self.efficiency_ench_id)?;
        let container_slot = match player_slot {
            0..=8 => Some(36 + player_slot),
            9..=35 => Some(player_slot),
            40 => Some(45),
            _ => None,
        };
        if let Some(idx) = container_slot {
            self.slots[idx] = stack;
        }
        Ok(())
    }

    pub fn apply_update_mob_effect(&mut self, entity_id: i32, mut data: &[u8]) -> Result<()> {
        let eid = num(&mut data)? as i32;
        if eid != entity_id {
            return Ok(());
        }
        let effect_id = num(&mut data)?;
        let amp = num(&mut data)?.min(255) as u8;
        if effect_id == MOB_EFFECT_HASTE {
            self.haste_amp = Some(amp);
        } else if effect_id == MOB_EFFECT_MINING_FATIGUE {
            self.fatigue_amp = Some(amp);
        }
        Ok(())
    }

    pub fn apply_remove_mob_effect(&mut self, entity_id: i32, mut data: &[u8]) -> Result<()> {
        let eid = num(&mut data)? as i32;
        if eid != entity_id {
            return Ok(());
        }
        let effect_id = num(&mut data)?;
        if effect_id == MOB_EFFECT_HASTE {
            self.haste_amp = None;
        } else if effect_id == MOB_EFFECT_MINING_FATIGUE {
            self.fatigue_amp = None;
        }
        Ok(())
    }

    pub fn best_tool_for(
        &self,
        block_state: u32,
        on_ground: bool,
        in_water: bool,
    ) -> (Option<SlotChoice>, u64) {
        let hand_ticks = break_ticks(
            block_state,
            None,
            0,
            self.haste_amp,
            self.fatigue_amp,
            on_ground,
            in_water,
        );
        let mut best_ticks = hand_ticks;
        let mut best_choice = None;

        // First check held hotbar slot so ties keep the current selection.
        let held = self.held_hotbar.min(8);
        if let Some(item) = self.hotbar_item(held) {
            let t = break_ticks(
                block_state,
                Some(item.item_id),
                item.efficiency,
                self.haste_amp,
                self.fatigue_amp,
                on_ground,
                in_water,
            );
            if t < best_ticks {
                best_ticks = t;
                best_choice = Some(SlotChoice::Hotbar(held));
            }
        }

        // Check remaining hotbar slots 0..=8.
        for hb in 0u8..9 {
            if hb == held {
                continue;
            }
            if let Some(item) = self.hotbar_item(hb) {
                let t = break_ticks(
                    block_state,
                    Some(item.item_id),
                    item.efficiency,
                    self.haste_amp,
                    self.fatigue_amp,
                    on_ground,
                    in_water,
                );
                if t < best_ticks {
                    best_ticks = t;
                    best_choice = Some(SlotChoice::Hotbar(hb));
                }
            }
        }

        // Check main inventory 9..=35 if no hotbar slot beats it.
        let swap_target = self.pick_swap_hotbar_slot();
        for inv_idx in 9usize..=35 {
            if let Some(item) = &self.slots[inv_idx] {
                let t = break_ticks(
                    block_state,
                    Some(item.item_id),
                    item.efficiency,
                    self.haste_amp,
                    self.fatigue_amp,
                    on_ground,
                    in_water,
                );
                if t < best_ticks {
                    best_ticks = t;
                    best_choice = Some(SlotChoice::SwapFromInv {
                        inv_slot: inv_idx as u8,
                        hotbar_slot: swap_target,
                    });
                }
            }
        }

        (best_choice, best_ticks)
    }

    pub fn find_placeable_block(&self, preferred: Option<&str>) -> Option<SlotChoice> {
        let pref = preferred.map(|s| s.strip_prefix("minecraft:").unwrap_or(s));
        if let Some(p) = pref {
            if let Some(choice) = self.find_matching_slot(|name| name == p) {
                return Some(choice);
            }
        }
        // Fallback preference order avoids spending rare/structural blocks when dirt/cobble exist.
        for fallback in ["dirt", "cobblestone", "stone", "netherrack", "deepslate"] {
            if let Some(choice) = self.find_matching_slot(|name| name == fallback) {
                return Some(choice);
            }
        }
        self.find_matching_slot(|_| true)
    }

    pub fn find_item_named(&self, name: &str) -> Option<SlotChoice> {
        let target = name.strip_prefix("minecraft:").unwrap_or(name);
        let is_ok = |st: &SlotItem| item_info(st.item_id).is_some_and(|info| info.name == target);
        let held = self.held_hotbar.min(8);
        if self.hotbar_item(held).is_some_and(is_ok) {
            return Some(SlotChoice::Hotbar(held));
        }
        for hb in 0u8..9 {
            if self.hotbar_item(hb).is_some_and(is_ok) {
                return Some(SlotChoice::Hotbar(hb));
            }
        }
        let swap_target = self.pick_swap_hotbar_slot();
        for inv_idx in 9usize..=35 {
            if self.slots[inv_idx].as_ref().is_some_and(is_ok) {
                return Some(SlotChoice::SwapFromInv {
                    inv_slot: inv_idx as u8,
                    hotbar_slot: swap_target,
                });
            }
        }
        None
    }

    pub fn has_placeable_block(&self, preferred: Option<&str>) -> bool {
        self.find_placeable_block(preferred).is_some()
    }

    #[allow(dead_code)]
    pub fn count_item_named(&self, name: &str) -> u32 {
        let target = name.strip_prefix("minecraft:").unwrap_or(name);
        (9..=45)
            .filter_map(|idx| self.slots.get(idx).and_then(|s| s.as_ref()))
            .filter(|st| item_info(st.item_id).is_some_and(|i| i.name == target))
            .map(|st| st.count)
            .sum()
    }

    pub fn consume_one_hotbar(&mut self, hotbar_slot: u8) {
        let idx = 36 + usize::from(hotbar_slot.min(8));
        if let Some(st) = &mut self.slots[idx] {
            if st.count <= 1 {
                self.slots[idx] = None;
            } else {
                st.count -= 1;
            }
        }
    }

    pub fn apply_local_swap(&mut self, inv_slot: u8, hotbar_slot: u8) {
        let a = usize::from(inv_slot);
        let b = 36 + usize::from(hotbar_slot.min(8));
        if a < self.slots.len() && b < self.slots.len() {
            self.slots.swap(a, b);
        }
    }

    fn find_matching_slot(&self, pred: impl Fn(&str) -> bool) -> Option<SlotChoice> {
        let is_ok = |st: &SlotItem| {
            item_info(st.item_id)
                .is_some_and(|info| info.is_solid_placeable && pred(info.name))
        };
        let held = self.held_hotbar.min(8);
        if self.hotbar_item(held).is_some_and(is_ok) {
            return Some(SlotChoice::Hotbar(held));
        }
        for hb in 0u8..9 {
            if self.hotbar_item(hb).is_some_and(is_ok) {
                return Some(SlotChoice::Hotbar(hb));
            }
        }
        let swap_target = self.pick_swap_hotbar_slot();
        for inv_idx in 9usize..=35 {
            if self.slots[inv_idx].as_ref().is_some_and(is_ok) {
                return Some(SlotChoice::SwapFromInv {
                    inv_slot: inv_idx as u8,
                    hotbar_slot: swap_target,
                });
            }
        }
        None
    }

    fn pick_swap_hotbar_slot(&self) -> u8 {
        for hb in (0u8..9).rev() {
            if self.hotbar_item(hb).is_none() {
                return hb;
            }
        }
        for hb in (0u8..9).rev() {
            let is_tool = self
                .hotbar_item(hb)
                .and_then(|s| item_info(s.item_id))
                .is_some_and(|i| i.tool != crate::registry::ToolKind::None || i.is_food);
            if !is_tool {
                return hb;
            }
        }
        8
    }
}

fn decode_item_stack(
    b: &mut &[u8],
    efficiency_ench_id: Option<usize>,
) -> Result<(Option<SlotItem>, bool)> {
    let count = num(b)? as u32;
    if count == 0 {
        return Ok((None, true));
    }
    let item_id = num(b)? as u32;
    let added = num(b)?;
    let removed = num(b)?;
    let mut efficiency = 0u8;
    let mut patch_ok = true;

    for _ in 0..added {
        let comp_id = num(b)?;
        match comp_id {
            COMP_MAX_STACK_SIZE | COMP_MAX_DAMAGE | COMP_DAMAGE | COMP_REPAIR_COST => {
                let _ = num(b)?;
            }
            COMP_UNBREAKABLE => {}
            COMP_ENCHANTMENTS => {
                let n = num(b)?;
                for _ in 0..n {
                    let ench_id = num(b)?;
                    let lvl = num(b)?;
                    if efficiency_ench_id.is_some_and(|id| id == ench_id) {
                        efficiency = lvl.min(255) as u8;
                    }
                }
            }
            _ => {
                patch_ok = false;
                break;
            }
        }
    }
    if patch_ok {
        for _ in 0..removed {
            let _ = num(b)?;
        }
    }

    Ok((
        Some(SlotItem {
            item_id,
            count,
            efficiency,
        }),
        patch_ok,
    ))
}

pub fn decode_login_entity_id(mut data: &[u8]) -> Result<i32> {
    ensure!(data.len() >= 4, "truncated login packet");
    let raw = [data[0], data[1], data[2], data[3]];
    let _ = read_u8(&mut data)?;
    Ok(i32::from_be_bytes(raw))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::registry::find_block_by_name;
    use crate::registry::find_item_by_name;
    use crate::wire::var;

    #[test]
    fn picks_best_tool_and_swaps_from_main_inventory() {
        let mut inv = Inventory::default();
        let dirt = find_block_by_name("dirt").unwrap().start_id;
        let stone = find_block_by_name("stone").unwrap().start_id;
        let dpick = find_item_by_name("diamond_pickaxe").unwrap().id;
        let dshovel = find_item_by_name("diamond_shovel").unwrap().id;
        let bread = find_item_by_name("bread").unwrap().id;

        inv.slots[36] = Some(SlotItem {
            item_id: dpick,
            count: 1,
            efficiency: 5,
        });
        inv.slots[37] = Some(SlotItem {
            item_id: bread,
            count: 8,
            efficiency: 0,
        });
        inv.slots[12] = Some(SlotItem {
            item_id: dshovel,
            count: 1,
            efficiency: 5,
        });

        let (choice_stone, t_stone) = inv.best_tool_for(stone, true, false);
        assert_eq!(choice_stone, Some(SlotChoice::Hotbar(0)));
        assert_eq!(t_stone, 2);

        let (choice_dirt, t_dirt) = inv.best_tool_for(dirt, true, false);
        assert!(matches!(
            choice_dirt,
            Some(SlotChoice::SwapFromInv { inv_slot: 12, .. })
        ));
        assert_eq!(t_dirt, 1);
    }

    #[test]
    fn decodes_set_slot_with_unbreakable_and_enchantments() {
        let mut inv = Inventory {
            efficiency_ench_id: Some(7),
            ..Default::default()
        };
        let dpick = find_item_by_name("diamond_pickaxe").unwrap().id as usize;
        // container_id=0, state_id=4, slot=36, count=1, item=dpick, added=2 (UNBREAKABLE=4, ENCHANTMENTS=13), removed=0
        let mut pkt = Vec::new();
        pkt.extend(var(0));
        pkt.extend(var(4));
        pkt.extend(36i16.to_be_bytes());
        pkt.extend(var(1));
        pkt.extend(var(dpick));
        pkt.extend(var(2));
        pkt.extend(var(0));
        pkt.extend(var(COMP_UNBREAKABLE));
        pkt.extend(var(COMP_ENCHANTMENTS));
        pkt.extend(var(1));
        pkt.extend(var(7));
        pkt.extend(var(5));

        inv.apply_set_slot(&pkt).unwrap();
        let st = inv.hotbar_item(0).unwrap();
        assert_eq!(st.item_id, dpick as u32);
        assert_eq!(st.efficiency, 5);
    }
}
