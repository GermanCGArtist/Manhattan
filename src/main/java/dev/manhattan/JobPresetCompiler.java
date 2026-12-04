package dev.manhattan;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Compiles a {@link JobPreset} into an executable Manhattan script.
 */
public final class JobPresetCompiler {

    public record CompileResult(List<String> lines, List<String> errors, List<String> warnings) {
        public boolean ok() {
            return errors == null || errors.isEmpty();
        }

        public String text() {
            return lines == null ? "" : String.join("\n", lines);
        }
    }

    private JobPresetCompiler() {}

    public static CompileResult compile(JobPreset preset) {
        List<String> lines = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        if (preset == null) {
            errors.add("No preset selected.");
            return new CompileResult(lines, errors, warnings);
        }
        preset.ensureInitialized();

        lines.add("// Manhattan Job Preset: " + preset.name + " [" + preset.template.shortTag + "]");
        if (preset.description != null && !preset.description.isBlank()) {
            lines.add("// " + preset.description.replace('\n', ' ').trim());
        }
        lines.add("");

        switch (preset.template) {
            case VILLAGER_TRADE -> compileVillagerTrade(preset, lines, errors, warnings);
            case AREA_MINE -> compileAreaMine(preset, lines, errors, warnings);
            case FILL_WATER -> compileFillWater(preset, lines, errors, warnings);
            case CLEAR_TREES -> compileClearTrees(preset, lines, errors, warnings);
            case CRAFT -> compileCraft(preset, lines, errors, warnings);
        }

        return new CompileResult(List.copyOf(lines), List.copyOf(errors), List.copyOf(warnings));
    }

    private static void emitCommonHeader(JobPreset preset, String workAreaName, List<String> lines, List<String> warnings) {
        JobPreset.SafetyConfig s = preset.safety;

        if (s.protectArea != null && s.protectArea.isSet()) {
            lines.add("// --- protected area");
            emitBoxes("protect", "safe_zone", s.protectArea, lines);
            lines.add("");
        }

        if (s.confineToWorkArea && workAreaName != null && !workAreaName.isBlank()) {
            lines.add("confine(" + q(workAreaName) + ")");
        }

        lines.add("set(\"allowBreak\", " + s.allowBreak + ")");
        lines.add("set(\"allowPlace\", " + s.allowPlace + ")");
        lines.add("set(\"collectXp\", " + s.collectXp + ")");
        lines.add("option(\"queue.logoffOnDone\", " + s.logoffOnDone + ")");
        lines.add("option(\"queue.logoffOnError\", " + s.logoffOnError + ")");
        String roads = dev.harlem.route.HarlemRouter.Mode.parse(s.roads).name().toLowerCase(java.util.Locale.ROOT);
        lines.add("option(\"roads.mode\", " + q(roads) + ")");
        lines.add("option(\"roads.autobahn\", " + s.roadsAutobahn + ")");
        lines.add("option(\"roads.bundesstrasse\", " + s.roadsBundesstrasse + ")");
        lines.add("option(\"roads.strasse\", " + s.roadsStrasse + ")");

        if (s.autoEat) {
            lines.add("option(\"survival.eatBelow\", " + Math.max(1, Math.min(20, s.eatBelow)) + ")");
        }
        if (s.autoSleep) {
            if (s.bed != null && s.bed.set) {
                lines.add("option(\"survival.bed\", " + posExpr(s.bed) + ")");
                lines.add("option(\"survival.bedLead\", " + Math.max(0, s.bedLead) + ")");
            } else {
                warnings.add("Auto-sleep is enabled, but no bed position is set.");
            }
        }
        lines.add("");

        if (s.defendMobs) {
            int minHp = Math.max(1, Math.min(20, s.defendMinHealth));
            int rad = Math.max(1, s.defendRadius);
            lines.add("on mobs_near(" + rad + ") > 0 and health >= " + minHp);
            lines.add("  defend()");
            lines.add("end");
            lines.add("");
        }

        if (s.autoEat) {
            int eatBelow = Math.max(1, Math.min(20, s.eatBelow));
            if (s.foodChest != null && s.foodChest.set) {
                String foodItem = s.foodItem == null || s.foodItem.isBlank() || s.foodItem.trim().equalsIgnoreCase("food")
                        ? "food" : cleanItem(s.foodItem, "food");
                int takeCount = Math.max(1, s.foodTakeCount);
                lines.add("let food_chest = " + posExpr(s.foodChest));
                lines.add("on food < " + eatBelow);
                lines.add("  if count(\"food\") == 0 then");
                lines.add("    try");
                lines.add("      take(food_chest, " + q(foodItem) + ", " + takeCount + ")");
                lines.add("    catch err");
                if (!foodItem.equals("food")) {
                    // the chosen food ran out: any other good food in the chest will do
                    lines.add("      try");
                    lines.add("        take(food_chest, \"food\", " + takeCount + ")");
                    lines.add("      catch err2");
                    lines.add("        print(\"No food in the food chest: {err2}\")");
                    lines.add("      end");
                } else {
                    lines.add("      print(\"No food in the food chest: {err}\")");
                }
                lines.add("    end");
                lines.add("  end");
                lines.add("  try");
                lines.add("    eat()");
                lines.add("  catch err");
                lines.add("    print(\"Could not eat: {err}\")");
                lines.add("  end");
                lines.add("end");
            } else {
                lines.add("on food < " + eatBelow);
                lines.add("  eat()");
                lines.add("end");
            }
            lines.add("");
        }

        if (s.autoSleep && s.bed != null && s.bed.set) {
            lines.add("on bed_time");
            lines.add("  sleep()");
            lines.add("end");
            lines.add("");
        }
    }

    private static void compileVillagerTrade(JobPreset preset, List<String> lines, List<String> errors, List<String> warnings) {
        JobPreset.VillagerTradeConfig v = preset.villager;
        String payItem = cleanItem(v.payItem, "");
        String payItemB = cleanItem(v.payItemB, "");
        List<String> receiveItems = v.allReceiveItems();
        String receiveItem = receiveItems.isEmpty() ? "" : receiveItems.get(0);
        boolean multi = receiveItems.size() > 1;
        String receiveLabel = multi ? String.join(", ", receiveItems) : receiveItem;
        String reqEnchant = cleanItem(v.requiredEnchant, "");

        if (payItem.isEmpty()) errors.add("Pay item is required.");
        if (receiveItems.isEmpty()) errors.add("Receive item is required.");
        if (!v.tradeHall.isSet()) errors.add("Trade hall area is required.");
        if (!v.sourceChests.isSet()) errors.add("Source chests area is required.");
        if (!v.returnChests.isSet()) errors.add("Return chests area is required.");

        String compactItem = null;
        if (v.compactResult) {
            for (String r : receiveItems) {
                if (VillagerTradeCatalog.storageBlockOf(r) != null) {
                    compactItem = r;
                    break;
                }
            }
        }
        boolean doCompact = v.compactResult && compactItem != null;
        if (doCompact && !v.craftingTable.set) {
            errors.add("Crafting table position is required when Compact Result is enabled for " + compactItem + ".");
        }
        if (!payItemB.isEmpty() && !v.secondarySourceChests.isSet()) {
            warnings.add("Secondary source chests area is not set; will look for " + payItemB + " in primary source chests.");
        }

        if (v.tradeHall.isSet()) {
            emitBoxes("area_box", "trade_hall", v.tradeHall, lines);
        }
        if (v.sourceChests.isSet()) {
            emitBoxes("area_box", "source_chests", v.sourceChests, lines);
        }
        if (v.secondarySourceChests.isSet()) {
            emitBoxes("area_box", "secondary_chests", v.secondarySourceChests, lines);
        }
        if (v.returnChests.isSet()) {
            emitBoxes("area_box", "return_chests", v.returnChests, lines);
        }
        lines.add("");

        emitCommonHeader(preset, v.tradeHall.isSet() ? "trade_hall" : null, lines, warnings);

        lines.add("let pay_src = storage(\"source_chests\")");
        if (v.secondarySourceChests.isSet()) {
            lines.add("let sec_src = storage(\"secondary_chests\")");
        }
        lines.add("let ret_dst = storage(\"return_chests\")");
        if (doCompact && v.craftingTable.set) {
            lines.add("let table_pos = " + posExpr(v.craftingTable));
        }
        lines.add("");

        lines.add("if len(pay_src) == 0 then error(\"No storage chests found in source_chests.\") end");
        lines.add("if len(ret_dst) == 0 then error(\"No storage chests found in return_chests.\") end");
        lines.add("if len(villagers(\"trade_hall\")) == 0 then error(\"No villagers found in trade_hall.\") end");
        lines.add("");

        lines.add("let ret_idx = 0");
        lines.add("func stash(item)");
        lines.add("  let n = len(ret_dst)");
        lines.add("  let tries = 0");
        lines.add("  while count(item) > 0 and tries < n");
        lines.add("    let c = ret_dst[ret_idx]");
        lines.add("    try");
        lines.add("      put(c, item)");
        lines.add("    catch err");
        lines.add("      print(\"Skipped return chest {c}: {err}\")");
        lines.add("    end");
        lines.add("    if count(item) > 0 then ret_idx = (ret_idx + 1) % n end");
        lines.add("    tries += 1");
        lines.add("  end");
        lines.add("  if count(item) > 0 then print(\"Return chests full or unreachable: {count(item)} {item} stayed in inventory.\") end");
        lines.add("end");
        lines.add("");

        lines.add("func flush_output()");
        for (String r : receiveItems) {
            String blk = v.compactResult ? VillagerTradeCatalog.storageBlockOf(r) : null;
            if (blk != null && v.craftingTable.set) {
                // A failed compact must not end the job: store the loose items instead and try again next round.
                lines.add("  if count(" + q(r) + ") >= 9 then");
                lines.add("    try");
                lines.add("      compact(" + q(r) + ", table_pos)");
                lines.add("    catch err");
                lines.add("      print(\"Compacting failed, storing loose " + r + " instead: {err}\")");
                lines.add("      stash(" + q(r) + ")");
                lines.add("    end");
                lines.add("  end");
                lines.add("  if count(" + q(blk) + ") > 0 then stash(" + q(blk) + ") end");
            } else {
                lines.add("  if count(" + q(r) + ") > 0 then stash(" + q(r) + ") end");
            }
        }
        lines.add("end");
        lines.add("");

        boolean simpleSellMode = !multi
                && "emerald".equals(receiveItem)
                && payItemB.isEmpty()
                && reqEnchant.isEmpty()
                && !"emerald".equals(payItem);

        String recvExpr = multi ? "recv_item" : q(receiveItem);
        String villagersCall = simpleSellMode
                ? "villagers(\"trade_hall\", " + q(payItem) + ")"
                : "villagers(\"trade_hall\", " + q(payItem) + ", " + recvExpr + ", " + q(payItemB) + ", " + q(reqEnchant) + ")";
        String tradeCall = simpleSellMode
                ? "trade(v, " + q(payItem) + ")"
                : "trade(v, " + q(payItem) + ", " + recvExpr + ", " + q(payItemB) + ", " + q(reqEnchant) + ")";
        String soldOutCall;
        if (multi) {
            List<String> parts = new ArrayList<>();
            for (String r : receiveItems) {
                parts.add("all_sold_out(\"trade_hall\", " + q(payItem) + ", " + q(r) + ", " + q(payItemB) + ", " + q(reqEnchant) + ")");
            }
            lines.add("func all_trades_sold_out()");
            lines.add("  return " + String.join(" and ", parts));
            lines.add("end");
            lines.add("");
            soldOutCall = "all_trades_sold_out()";
        } else {
            soldOutCall = simpleSellMode
                    ? "all_sold_out(\"trade_hall\", " + q(payItem) + ")"
                    : "all_sold_out(\"trade_hall\", " + q(payItem) + ", " + q(receiveItem) + ", " + q(payItemB) + ", " + q(reqEnchant) + ")";
        }

        String payBlock = VillagerTradeCatalog.storageBlockOf(payItem);
        int lowPay = Math.max(1, v.lowPayThreshold);
        int minPay = Math.max(1, v.minPayPerTrade);
        boolean forever = v.repeatForever;
        int stopTarget = forever ? 0 : Math.max(0, v.stopAfterReceived);
        // "Out of pay": stop the job, or (repeat forever) wait for the source chests to be refilled.
        String outOf = forever ? "starved" : null;

        if (stopTarget > 0) {
            lines.add("let total_got = 0");
        }
        if (forever) {
            lines.add("let starved = false");
            lines.add("print(\"Repeating forever: press Stop to end the job.\")");
        }
        if (multi) {
            List<String> qItems = new ArrayList<>();
            for (String r : receiveItems) qItems.add(q(r));
            lines.add("let recv_items = [" + String.join(", ", qItems) + "]");
        }
        lines.add("let need_more = false");
        lines.add("loop");
        List<String> body = new ArrayList<>();
        body.add("  if " + soldOutCall + " then");
        body.add("    flush_output()");
        if (v.waitOnSoldOut || forever) {
            body.add("    print(\"Every villager is sold out: waiting for a restock.\")");
            body.add("    wait until not " + soldOutCall);
            body.add("    continue");
        } else {
            body.add("    print(\"Every villager is sold out: stopping.\")");
            body.add("    stop(\"All villagers sold out.\")");
        }
        body.add("  end");
        body.add("");

        if (v.unpackPayFromBlock && payBlock != null) {
            body.add("  if count(" + q(payItem) + ") < " + lowPay + " or need_more then");
            body.add("    let before_pay = count(" + q(payItem) + ")");
            body.add("    let blocks = int(room_for(" + q(payItem) + ") / 9 / 2)");
            body.add("    if blocks > 0 then take_upto(pay_src, " + q(payBlock) + ", blocks) end");
            body.add("    if has(" + q(payBlock) + ") then craft(" + q(payItem) + ", \"all\") end");
            body.add("    if count(" + q(payItem) + ") < " + lowPay + " or need_more then");
            emitLooseRefill(body, payItem, lowPay, "      ");
            body.add("    end");
            body.add("    if need_more and count(" + q(payItem) + ") <= before_pay then");
            emitOutOf(body, payItem, outOf);
            body.add("    end");
            body.add("    if count(" + q(payItem) + ") > before_pay then need_more = false end");
            body.add("  end");
            body.add("  if count(" + q(payItem) + ") < " + minPay + " and count(" + q(payBlock) + ") == 0 then");
            emitOutOf(body, payItem, outOf);
            body.add("  end");
        } else {
            body.add("  if count(" + q(payItem) + ") < " + lowPay + " or need_more then");
            body.add("    let before_pay = count(" + q(payItem) + ")");
            emitLooseRefill(body, payItem, lowPay, "    ");
            body.add("    if need_more and count(" + q(payItem) + ") <= before_pay then");
            emitOutOf(body, payItem, outOf);
            body.add("    end");
            body.add("    if count(" + q(payItem) + ") > before_pay then need_more = false end");
            body.add("  end");
            body.add("  if count(" + q(payItem) + ") < " + minPay + " then");
            emitOutOf(body, payItem, outOf);
            body.add("  end");
        }

        if (!payItemB.isEmpty()) {
            String secList = v.secondarySourceChests.isSet() ? "sec_src" : "pay_src";
            body.add("  if count(" + q(payItemB) + ") < 1 then");
            body.add("    take_upto(" + secList + ", " + q(payItemB) + ", 64)");
            body.add("  end");
            body.add("  if count(" + q(payItemB) + ") == 0 then");
            emitOutOf(body, payItemB, outOf);
            body.add("  end");
        }
        if (forever) {
            body.add("  starved = false");
        }
        body.add("");

        body.add("  let visited = 0");
        body.add("  let round_traded = 0");
        body.add("  let cant_afford = false");
        String ind = multi ? "    " : "  ";
        if (multi) {
            body.add("  for recv_item in recv_items");
            body.add("    if count(" + q(payItem) + ") < " + minPay + " then break end");
            if (!payItemB.isEmpty()) {
                body.add("    if count(" + q(payItemB) + ") == 0 then break end");
            }
            if (stopTarget > 0) {
                body.add("    if total_got >= " + stopTarget + " then break end");
            }
        }
        body.add(ind + "let targets = " + villagersCall);
        body.add(ind + "for v in targets");
        body.add(ind + "  if count(" + q(payItem) + ") < " + minPay + " then break end");
        if (!payItemB.isEmpty()) {
            body.add(ind + "  if count(" + q(payItemB) + ") == 0 then break end");
        }
        if (stopTarget > 0) {
            body.add(ind + "  if total_got >= " + stopTarget + " then break end");
        }
        body.add(ind + "  if free_slots < 2 or room_for(" + recvExpr + ") == 0 then");
        body.add(ind + "    flush_output()");
        body.add(ind + "    if room_for(" + recvExpr + ") == 0 then");
        if (forever) {
            body.add(ind + "      print(\"Inventory and return chests full: waiting for space.\")");
            body.add(ind + "      wait 30");
            body.add(ind + "      break");
        } else {
            body.add(ind + "      stop(\"Inventory and return chests are full.\")");
        }
        body.add(ind + "    end");
        body.add(ind + "  end");
        body.add(ind + "  try");
        body.add(ind + "    let tr = " + tradeCall);
        if (stopTarget > 0) {
            body.add(ind + "    total_got += tr[\"got\"]");
        }
        body.add(ind + "    round_traded += tr[\"traded\"]");
        body.add(ind + "    if tr[\"traded\"] == 0 and not tr[\"sold_out\"] and not tr[\"no_offer\"] then cant_afford = true end");
        body.add(ind + "  catch err");
        body.add(ind + "    print(\"Skipped a {v.profession}: {err}\")");
        body.add(ind + "  end");
        body.add(ind + "  visited += 1");
        body.add(ind + "  if full or room_for(" + recvExpr + ") == 0 then flush_output() end");
        body.add(ind + "end");
        if (multi) {
            body.add("  end");
        }
        body.add("  if round_traded == 0 and cant_afford then need_more = true end");
        body.add("  if visited == 0 then wait 10 end");
        body.add("  flush_output()");
        if (stopTarget > 0) {
            body.add("  if total_got >= " + stopTarget + " then stop(\"Reached target: {total_got} " + receiveLabel + ".\") end");
        }

        if (forever) {
            // A failed restock, craft or stash must not end an endless job: log it, wait, go round again.
            lines.add("  try");
            for (String l : body) lines.add(l.isEmpty() ? l : "  " + l);
            lines.add("  catch err");
            lines.add("    print(\"Trade round failed, retrying in 10s: {err}\")");
            lines.add("    wait 10");
            lines.add("  end");
        } else {
            lines.addAll(body);
        }
        lines.add("end");
    }

    /** Fetches loose payment items from source chests, capping at {@code lowPay} unless {@code need_more} is set. */
    private static void emitLooseRefill(List<String> body, String payItem, int lowPay, String indent) {
        body.add(indent + "let loose = int(room_for(" + q(payItem) + ") / 2)");
        body.add(indent + "if loose > 0 then");
        body.add(indent + "  let want_n = count(" + q(payItem) + ") + loose");
        body.add(indent + "  if not need_more then want_n = min(" + lowPay + ", want_n) end");
        body.add(indent + "  if want_n > count(" + q(payItem) + ") then take_upto(pay_src, " + q(payItem) + ", want_n) end");
        body.add(indent + "end");
    }

    /** Body of an "out of pay item" branch: stop the job, or with repeat-forever wait for a refill. */
    private static void emitOutOf(List<String> body, String item, String starvedVar) {
        body.add("    flush_output()");
        if (starvedVar == null) {
            body.add("    stop(" + q("Out of " + item + ".") + ")");
        } else {
            body.add("    if not " + starvedVar + " then print(" + q("Out of " + item + ": waiting for the source chests to be refilled.") + ") end");
            body.add("    " + starvedVar + " = true");
            body.add("    wait 30");
            body.add("    continue");
        }
    }

    private static void compileAreaMine(JobPreset preset, List<String> lines, List<String> errors, List<String> warnings) {
        JobPreset.AreaMineConfig m = preset.areaMine;
        if (!m.workArea.isSet()) errors.add("Mine work area is required.");
        if (m.dumpOnFull && !m.dumpChest.set) {
            warnings.add("Dump on full is enabled, but no dump chest is set.");
        }

        if (m.workArea.isSet()) {
            emitBoxes("area_box", "mine_area", m.workArea, lines);
            lines.add("area(\"mine_area\")");
            if (m.insetHorizontal != 0) {
                int d = -Math.abs(m.insetHorizontal);
                lines.add("expand_selection(" + d + ", 0, " + d + ")");
            }
            lines.add("");
        }

        emitCommonHeader(preset, m.workArea.isSet() ? "mine_area" : null, lines, warnings);

        if (m.toolChest.set) {
            lines.add("option(\"survival.supply\", " + posExpr(m.toolChest) + ")");
        }
        if (m.returnChest.set) {
            lines.add("option(\"survival.returnChest\", " + posExpr(m.returnChest) + ")");
        }
        if (m.pickupDrops) {
            lines.add("enable(\"pickup\")");
        }
        if (m.dumpChest.set) {
            lines.add("let dump_chest = " + posExpr(m.dumpChest));
            if (m.dumpOnFull) {
                lines.add("on full");
                lines.add("  dump(dump_chest)");
                lines.add("end");
            }
        }
        if (m.restockTools) {
            lines.add("on restock_needed");
            lines.add("  restock()");
            lines.add("end");
        }
        lines.add("");

        int layers = Math.max(1, m.layersPerPass);
        lines.add("job \"area_mine\"");
        lines.add("  clear_area(" + layers + ")");
        if (m.dumpChest.set) {
            lines.add("  dump(dump_chest)");
        }
        lines.add("end");
    }

    private static void compileFillWater(JobPreset preset, List<String> lines, List<String> errors, List<String> warnings) {
        JobPreset.FillWaterConfig f = preset.fillWater;
        String fillBlock = cleanItem(f.fillBlock, "");
        if (!f.workArea.isSet()) errors.add("Fill water work area is required.");
        if (fillBlock.isEmpty()) errors.add("Fill block is required.");

        if (f.workArea.isSet()) {
            emitBoxes("area_box", "fill_area", f.workArea, lines);
            lines.add("area(\"fill_area\")");
            if (f.expandHorizontal != 0) {
                lines.add("expand_selection(" + f.expandHorizontal + ", 0, " + f.expandHorizontal + ")");
            }
            lines.add("");
        }

        emitCommonHeader(preset, f.workArea.isSet() ? "fill_area" : null, lines, warnings);

        lines.add("job \"fill_water\"");
        if (f.materialChest.set) {
            lines.add("  let material_chest = " + posExpr(f.materialChest));
            lines.add("  fill_water(" + q(fillBlock) + ", material_chest)");
            if (f.putLeftoverBack) {
                lines.add("  if has(" + q(fillBlock) + ") then");
                lines.add("    put(material_chest, " + q(fillBlock) + ")");
                lines.add("  end");
            }
        } else {
            lines.add("  fill_water(" + q(fillBlock) + ")");
        }
        lines.add("end");
    }

    private static void compileClearTrees(JobPreset preset, List<String> lines, List<String> errors, List<String> warnings) {
        JobPreset.ClearTreesConfig c = preset.clearTrees;
        if (!c.workArea.isSet()) errors.add("Clear trees work area is required.");

        if (c.workArea.isSet()) {
            emitBoxes("area_box", "tree_area", c.workArea, lines);
            lines.add("area(\"tree_area\")");
            lines.add("");
        }

        emitCommonHeader(preset, c.workArea.isSet() ? "tree_area" : null, lines, warnings);

        lines.add("job \"clear_trees\"");
        if (c.woodChest.set) {
            lines.add("  let wood_chest = " + posExpr(c.woodChest));
            lines.add("  clear_trees(wood_chest)");
        } else {
            lines.add("  clear_trees()");
        }
        lines.add("end");
    }

    /**
     * A Westside craft job: limit craft() to the drawn chain, fetch from the supply chests, store into the output
     * chests and go round until the goal is met (a count, full output chests, or a stock level kept up).
     */
    private static void compileCraft(JobPreset preset, List<String> lines, List<String> errors, List<String> warnings) {
        JobPreset.CraftConfig c = preset.craft;
        String target = cleanItem(c.target, "");
        if (target.isEmpty()) errors.add("Pick what to craft (the target item).");
        if (!c.supplyChests.isSet()) warnings.add("No supply area: only what the bot already owns is crafted.");
        boolean hasOut = c.outputChests.isSet();
        if (!hasOut && c.goal != JobPreset.CraftConfig.Goal.COUNT) {
            errors.add("\"" + c.goal.label + "\" needs an output area.");
        }
        if (!hasOut) warnings.add("No output area: what is made stays in the inventory.");
        if (!c.craftingTable.set) warnings.add("No crafting table: only 2x2 recipes can be made.");

        List<String> chain = new ArrayList<>();
        for (String s : c.chain) {
            String id = cleanItem(s, "");
            if (!id.isEmpty() && !chain.contains(id)) chain.add(id);
        }
        if (!target.isEmpty() && !chain.contains(target)) chain.add(target);
        if (!errors.isEmpty()) return;

        if (c.supplyChests.isSet()) emitBoxes("area_box", "craft_supply", c.supplyChests, lines);
        if (hasOut) emitBoxes("area_box", "craft_output", c.outputChests, lines);
        lines.add("");
        emitCommonHeader(preset, null, lines, warnings);

        lines.add("craft_storage(" + (c.supplyChests.isSet() ? "storage(\"craft_supply\")" : "[]") + ")");
        if (hasOut) {
            lines.add("let out = storage(\"craft_output\")");
            lines.add("craft_output(out)");
        }
        List<String> quoted = new ArrayList<>();
        for (String id : chain) quoted.add(q(id));
        lines.add("craft_chain([" + String.join(", ", quoted) + "])");
        lines.add("own_pickups(" + c.ownPickups + ")");
        String table = c.craftingTable.set ? posExpr(c.craftingTable) : "null";
        lines.add("let table = " + table);
        int goal = Math.max(1, c.goalCount);
        // one craft() call: it batches by inventory room and stores after each batch, so a round can be big
        int round = c.batchCap > 0 ? c.batchCap : 2304;
        int waitSec = Math.max(1, c.waitMinutes) * 60;
        lines.add("let made = 0");
        lines.add("let waiting = false");
        lines.add("");

        lines.add("loop");
        switch (c.goal) {
            case COUNT -> {
                lines.add("  if made >= " + goal + " then stop(" + q("Made " + goal + " " + target + ".") + ") end");
                lines.add("  let want = min(" + round + ", " + goal + " - made)");
            }
            case FILL -> lines.add("  let want = " + round);
            case KEEP -> {
                lines.add("  let have = stored(out, " + q(target) + ")");
                lines.add("  progress(min(have, " + goal + "), " + goal + ", " + q(target + " in stock") + ")");
                lines.add("  if have >= " + goal + " then");
                lines.add("    wait " + waitSec);
                lines.add("    continue");
                lines.add("  end");
                lines.add("  let want = min(" + round + ", " + goal + " - have)");
            }
        }
        lines.add("  let n = craft(" + q(target) + ", want, table)");
        lines.add("  made += n");
        if (c.goal == JobPreset.CraftConfig.Goal.COUNT) {
            lines.add("  progress(made, " + goal + ", " + q(target) + ")");
        } else if (c.goal == JobPreset.CraftConfig.Goal.FILL) {
            lines.add("  print(\"Made {made} so far.\")");
        }
        if (hasOut) {
            lines.add("  if craft_output_full() then");
            if (c.goal == JobPreset.CraftConfig.Goal.FILL) {
                lines.add("    stop(\"The output chests are full: made {made}.\")");
            } else if (c.goal == JobPreset.CraftConfig.Goal.KEEP) {
                lines.add("    print(\"The output chests are full: waiting.\")");
                lines.add("    wait " + waitSec);
                lines.add("    continue");
            } else {
                lines.add("    stop(\"The output chests are full: made {made}.\")");
            }
            lines.add("  end");
        }
        lines.add("  if n == 0 then");
        lines.add("    let miss = craft_missing()");
        if (c.waitForSupply || c.goal == JobPreset.CraftConfig.Goal.KEEP) {
            lines.add("    if not waiting then print(\"Out of ingredients, waiting for the supply chests: {miss}\") end");
            lines.add("    waiting = true");
            lines.add("    wait " + waitSec);
            lines.add("    continue");
        } else {
            lines.add("    stop(\"Out of ingredients after {made}: {miss}\")");
        }
        lines.add("  end");
        lines.add("  waiting = false");
        lines.add("end");
    }

    private static void emitBoxes(String fn, String name, JobPreset.AreaRef area, List<String> lines) {
        if (area == null || area.boxes == null) return;
        for (int[] b : area.boxes) {
            if (b == null || b.length < 6) continue;
            lines.add(fn + "(" + q(name) + ", pos(" + b[0] + ", " + b[1] + ", " + b[2] + "), pos(" + b[3] + ", " + b[4] + ", " + b[5] + "))");
        }
    }

    private static String posExpr(JobPreset.PosRef pos) {
        return "pos(" + pos.x + ", " + pos.y + ", " + pos.z + ")";
    }

    private static String cleanItem(String s, String fallback) {
        if (s == null) return fallback;
        String t = s.trim().toLowerCase(Locale.ROOT);
        if (t.startsWith("minecraft:")) t = t.substring("minecraft:".length());
        return t.isEmpty() ? fallback : t;
    }

    private static String q(String s) {
        return "\"" + (s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"")) + "\"";
    }
}
