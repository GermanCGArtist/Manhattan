package dev.manhattan;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Offline unit tests for JobPreset, VillagerTradeCatalog, JobPresetStore, and JobPresetCompiler.
 */
public class JobPresetTest {

    private static int passes = 0;

    private static void assertTrue(String name, boolean cond) {
        if (!cond) throw new AssertionError("FAIL [" + name + "]: expected true");
        passes++;
    }

    private static void assertEquals(String name, Object actual, Object expected) {
        if (!java.util.Objects.equals(actual, expected)) {
            throw new AssertionError("FAIL [" + name + "]: expected <" + expected + "> but got <" + actual + ">");
        }
        passes++;
    }

    private static void testCatalog() {
        List<String> profs = VillagerTradeCatalog.professions();
        assertEquals("13 vanilla professions", profs.size(), 13);
        for (String prof : profs) {
            assertTrue("tradesFor " + prof + " non-empty", !VillagerTradeCatalog.tradesFor(prof).isEmpty());
        }
        assertTrue("tradesFor all >= 13", VillagerTradeCatalog.tradesFor("all").size() >= 13);
        assertTrue("byId armorer", VillagerTradeCatalog.byId("armorer:iron_ingot->emerald") != null);
        assertEquals("storageBlockOf iron_ingot", VillagerTradeCatalog.storageBlockOf("iron_ingot"), "iron_block");
        assertEquals("storageBlockOf emerald", VillagerTradeCatalog.storageBlockOf("emerald"), "emerald_block");
        assertEquals("itemOfBlock emerald_block", VillagerTradeCatalog.itemOfBlock("emerald_block"), "emerald");
        assertEquals("storageBlockOf bread null", VillagerTradeCatalog.storageBlockOf("bread"), null);
    }

    private static void testDeepCopyAndLocations() {
        JobPreset a = JobPreset.newDefault(JobPreset.Template.VILLAGER_TRADE, "Iron Hall");
        a.safety.bed.setPos(10, 64, 20, "white_bed");
        a.safety.foodChest.setPos(12, 64, 20, "chest");
        a.safety.protectArea.setSingleBox(0, 60, 0, 30, 80, 30, "hall_safe");
        a.villager.tradeHall.setSingleBox(2, 64, 2, 20, 70, 20, "hall");
        a.villager.sourceChests.setSingleBox(21, 64, 2, 24, 68, 8, "src");
        a.villager.returnChests.setSingleBox(25, 64, 2, 28, 68, 8, "ret");
        a.villager.craftingTable.setPos(15, 64, 15, "crafting_table");

        JobPreset copy = a.deepCopy("iron_hall_copy", "Iron Hall Copy");
        assertEquals("copy id", copy.id, "iron_hall_copy");
        assertEquals("copy name", copy.name, "Iron Hall Copy");
        assertEquals("copy table x", copy.villager.craftingTable.x, 15);

        JobPreset b = JobPreset.newDefault(JobPreset.Template.VILLAGER_TRADE, "Toolsmith Buy");
        b.copyLocationsAndSafetyFrom(a);
        assertTrue("copied tradeHall", b.villager.tradeHall.isSet());
        assertEquals("copied bed x", b.safety.bed.x, 10);
        assertEquals("copied foodChest z", b.safety.foodChest.z, 20);
        assertEquals("copied table y", b.villager.craftingTable.y, 64);
        assertEquals("primaryIconItem", a.primaryIconItem(), "emerald");
    }

    private static void testStoreRoundtrip() throws Exception {
        Path tmp = Files.createTempDirectory("mpreset-test-");
        try {
            JobPresetStore.setLocalDirOverrideForTests(tmp);
            JobPreset p = JobPreset.newDefault(JobPreset.Template.VILLAGER_TRADE, "My Iron Trader");
            p.villager.tradeHall.setSingleBox(1, 64, 1, 10, 70, 10, "hall");
            p.villager.sourceChests.setSingleBox(11, 64, 1, 12, 66, 2, "src");
            p.villager.returnChests.setSingleBox(13, 64, 1, 14, 66, 2, "ret");
            p.villager.craftingTable.setPos(5, 64, 5, "table");

            JobPresetStore.saveLocal(p);
            List<JobPreset> local = JobPresetStore.listLocal();
            assertEquals("local count", local.size(), 1);
            JobPreset loaded = local.get(0);
            assertEquals("loaded name", loaded.name, "My Iron Trader");
            assertEquals("loaded tradeHall blocks", loaded.villager.tradeHall.totalBlocks(), 10L * 7L * 10L);
            assertEquals("loaded table x", loaded.villager.craftingTable.x, 5);

            assertTrue("delete local", JobPresetStore.delete(loaded));
            assertEquals("local count after delete", JobPresetStore.listLocal().size(), 0);
        } finally {
            JobPresetStore.setLocalDirOverrideForTests(null);
        }
    }

    private static void testCompileAndParseAllTemplates() {
        // 1. Villager Trade: sell iron blocks -> compacted emerald blocks (2-arg simple mode)
        JobPreset ironSell = JobPreset.newDefault(JobPreset.Template.VILLAGER_TRADE, "Sell Iron");
        ironSell.villager.payItem = "iron_ingot";
        ironSell.villager.receiveItem = "emerald";
        ironSell.villager.unpackPayFromBlock = true;
        ironSell.villager.compactResult = true;
        ironSell.villager.tradeHall.setSingleBox(0, 64, 0, 10, 70, 10, "hall");
        ironSell.villager.sourceChests.setSingleBox(12, 64, 0, 14, 66, 2, "src");
        ironSell.villager.returnChests.setSingleBox(15, 64, 0, 17, 66, 2, "ret");
        ironSell.villager.craftingTable.setPos(5, 64, 5, "table");
        JobPresetCompiler.CompileResult r1 = JobPresetCompiler.compile(ironSell);
        assertTrue("ironSell compile ok: " + r1.errors(), r1.ok());
        assertTrue("ironSell indexes ret_dst via ret_idx", r1.text().contains("let ret_idx = 0") && r1.text().contains("let c = ret_dst[ret_idx]"));
        assertTrue("ironSell puts to c", r1.text().contains("put(c, item)"));
        assertTrue("ironSell defines flush_output", r1.text().contains("func flush_output()"));
        assertTrue("ironSell uses try/catch", r1.text().contains("try") && r1.text().contains("catch err"));
        assertTrue("ironSell uses safe room_for math", r1.text().contains("room_for(\"iron_ingot\") / 9 / 2"));
        assertTrue("ironSell waits until not all_sold_out", r1.text().contains("wait until not all_sold_out(\"trade_hall\", \"iron_ingot\")"));
        assertTrue("ironSell uses 2-arg trade", r1.text().contains("let tr = trade(v, \"iron_ingot\")"));
        assertTrue("ironSell unpacks iron_ingot", r1.text().contains("craft(\"iron_ingot\", \"all\")"));
        assertTrue("ironSell compacts emerald", r1.text().contains("compact(\"emerald\", table_pos)"));
        assertTrue("ironSell stores loose emeralds when compact fails", r1.text().contains("Compacting failed, storing loose emerald instead"));
        Parser.parse(r1.text());
        passes++;

        // 2. Villager Trade: buy diamond pickaxes with stopAfterReceived
        JobPreset buyPick = JobPreset.newDefault(JobPreset.Template.VILLAGER_TRADE, "Buy Pickaxe");
        buyPick.villager.profession = "toolsmith";
        buyPick.villager.payItem = "emerald";
        buyPick.villager.receiveItem = "diamond_pickaxe";
        buyPick.villager.compactResult = false;
        buyPick.villager.stopAfterReceived = 12;
        buyPick.villager.tradeHall.setSingleBox(0, 64, 0, 10, 70, 10, "hall");
        buyPick.villager.sourceChests.setSingleBox(12, 64, 0, 14, 66, 2, "src");
        buyPick.villager.returnChests.setSingleBox(15, 64, 0, 17, 66, 2, "ret");
        JobPresetCompiler.CompileResult r2 = JobPresetCompiler.compile(buyPick);
        assertTrue("buyPick compile ok: " + r2.errors(), r2.ok());
        assertTrue("buyPick uses extended trade", r2.text().contains("trade(v, \"emerald\", \"diamond_pickaxe\", \"\", \"\")"));
        assertTrue("buyPick tracks total_got", r2.text().contains("let total_got = 0") && r2.text().contains("total_got += tr[\"got\"]") && r2.text().contains("total_got >= 12"));
        assertTrue("buyPick tracks unaffordable rounds", r2.text().contains("let need_more = false") && r2.text().contains("let cant_afford = false") && r2.text().contains("if round_traded == 0 and cant_afford then need_more = true end"));
        assertTrue("buyPick refills when need_more is set", r2.text().contains("or need_more then") && r2.text().contains("if need_more and count(\"emerald\") <= before_pay then"));
        assertTrue("buyPick flushes before overflow", r2.text().contains("if free_slots < 2 or room_for(\"diamond_pickaxe\") == 0 then"));
        Parser.parse(r2.text());
        passes++;

        // 2a. Multi-item trade: buy shovels, axes and pickaxes simultaneously per villager in one pass
        JobPreset multiTool = buyPick.deepCopy("multi_tool", "Buy Tools");
        multiTool.villager.receiveItem = "diamond_shovel";
        multiTool.villager.extraReceiveItems = List.of("diamond_axe", "diamond_pickaxe");
        JobPresetCompiler.CompileResult rm = JobPresetCompiler.compile(multiTool);
        assertTrue("multiTool compile ok: " + rm.errors(), rm.ok());
        assertTrue("multiTool passes comma-separated spec to villagers", rm.text().contains("villagers(\"trade_hall\", \"emerald\", \"diamond_shovel,diamond_axe,diamond_pickaxe\", \"\", \"\")"));
        assertTrue("multiTool passes comma-separated spec to trade", rm.text().contains("trade(v, \"emerald\", \"diamond_shovel,diamond_axe,diamond_pickaxe\", \"\", \"\")"));
        assertTrue("multiTool passes comma-separated spec to all_sold_out", rm.text().contains("all_sold_out(\"trade_hall\", \"emerald\", \"diamond_shovel,diamond_axe,diamond_pickaxe\", \"\", \"\")"));
        assertTrue("multiTool flushes all items", rm.text().contains("stash(\"diamond_shovel\")") && rm.text().contains("stash(\"diamond_axe\")") && rm.text().contains("stash(\"diamond_pickaxe\")"));
        Parser.parse(rm.text());
        passes++;

        // 2b. Repeat infinitely: never stops on its own, ignores the receive target, survives errors
        JobPreset forever = ironSell.deepCopy("forever", "Forever");
        forever.villager.repeatForever = true;
        forever.villager.waitOnSoldOut = false;
        forever.villager.stopAfterReceived = 50;
        JobPresetCompiler.CompileResult rf = JobPresetCompiler.compile(forever);
        assertTrue("forever compile ok: " + rf.errors(), rf.ok());
        assertTrue("forever never calls stop()", !rf.text().contains("stop("));
        assertTrue("forever ignores receive target", !rf.text().contains("total_got"));
        assertTrue("forever waits for restock", rf.text().contains("wait until not all_sold_out("));
        assertTrue("forever waits for a refill", rf.text().contains("waiting for the source chests to be refilled") && rf.text().contains("wait 30"));
        assertTrue("forever wraps the round in try", rf.text().contains("Trade round failed, retrying in 10s"));
        assertTrue("forever survives deepCopy", forever.deepCopy("f2", "F2").villager.repeatForever);
        Parser.parse(rf.text());
        passes++;

        // 2c. Food: any food by default, a chosen food falls back to any food, eating never stops the job
        JobPreset fed = ironSell.deepCopy("fed", "Fed");
        fed.safety.autoEat = true;
        fed.safety.foodChest.setPos(1, 64, 1, "chest");
        assertEquals("new presets eat any food", JobPreset.newDefault(JobPreset.Template.VILLAGER_TRADE, "x").safety.foodItem, "food");
        fed.safety.foodItem = "food";
        String any = JobPresetCompiler.compile(fed).text();
        assertTrue("any food takes food", any.contains("take(food_chest, \"food\", 16)"));
        assertTrue("any food checks every food", any.contains("if count(\"food\") == 0 then"));
        assertTrue("eat() is wrapped", any.contains("Could not eat: {err}"));
        assertTrue("empty food chest does not stop", any.contains("No food in the food chest: {err}"));
        Parser.parse(any);
        fed.safety.foodItem = "bread";
        String bread = JobPresetCompiler.compile(fed).text();
        assertTrue("bread first", bread.contains("take(food_chest, \"bread\", 16)"));
        assertTrue("then any food", bread.contains("take(food_chest, \"food\", 16)"));
        Parser.parse(bread);
        passes++;

        // 3. Villager Trade: buy Mending book with emerald + book
        JobPreset buyMending = JobPreset.newDefault(JobPreset.Template.VILLAGER_TRADE, "Buy Mending");
        buyMending.villager.profession = "librarian";
        buyMending.villager.payItem = "emerald";
        buyMending.villager.payItemB = "book";
        buyMending.villager.receiveItem = "enchanted_book";
        buyMending.villager.requiredEnchant = "mending";
        buyMending.villager.tradeHall.setSingleBox(0, 64, 0, 10, 70, 10, "hall");
        buyMending.villager.sourceChests.setSingleBox(12, 64, 0, 14, 66, 2, "src");
        buyMending.villager.secondarySourceChests.setSingleBox(12, 64, 4, 14, 66, 6, "books");
        buyMending.villager.returnChests.setSingleBox(15, 64, 0, 17, 66, 2, "ret");
        JobPresetCompiler.CompileResult r3 = JobPresetCompiler.compile(buyMending);
        assertTrue("buyMending compile ok: " + r3.errors(), r3.ok());
        assertTrue("buyMending uses mending", r3.text().contains("\"mending\""));
        Parser.parse(r3.text());
        passes++;

        // 4. Area Mine
        JobPreset mine = JobPreset.newDefault(JobPreset.Template.AREA_MINE, "Mine Pit");
        mine.areaMine.workArea.setSingleBox(0, 50, 0, 15, 64, 15, "pit");
        mine.areaMine.dumpChest.setPos(-2, 64, 0, "dump");
        JobPresetCompiler.CompileResult r4 = JobPresetCompiler.compile(mine);
        assertTrue("mine compile ok: " + r4.errors(), r4.ok());
        Parser.parse(r4.text());
        passes++;

        // 5. Fill Water
        JobPreset fill = JobPreset.newDefault(JobPreset.Template.FILL_WATER, "Fill Lake");
        fill.fillWater.workArea.setSingleBox(0, 58, 0, 10, 63, 10, "lake");
        fill.fillWater.materialChest.setPos(-2, 64, 0, "dirt_chest");
        JobPresetCompiler.CompileResult r5 = JobPresetCompiler.compile(fill);
        assertTrue("fill compile ok: " + r5.errors(), r5.ok());
        Parser.parse(r5.text());
        passes++;

        // 6. Clear Trees
        JobPreset trees = JobPreset.newDefault(JobPreset.Template.CLEAR_TREES, "Clear Forest");
        trees.clearTrees.workArea.setSingleBox(0, 64, 0, 20, 80, 20, "forest");
        trees.clearTrees.woodChest.setPos(-2, 64, 0, "wood_chest");
        JobPresetCompiler.CompileResult r6 = JobPresetCompiler.compile(trees);
        assertTrue("trees compile ok: " + r6.errors(), r6.ok());
        Parser.parse(r6.text());
        passes++;

        // 7. Crafting: the drawn piston chain, 5000 into the output chests
        JobPreset craft = JobPreset.newDefault(JobPreset.Template.CRAFT, "Sticky Pistons");
        craft.craft.target = "sticky_piston";
        craft.craft.chain = new java.util.ArrayList<>(List.of("iron_block", "redstone_block", "iron_ingot", "redstone",
                "oak_planks", "cobblestone", "piston", "slime_ball"));
        craft.craft.supplyChests.setSingleBox(0, 64, 0, 4, 65, 0, "supply");
        craft.craft.outputChests.setSingleBox(0, 64, 4, 4, 65, 4, "out");
        craft.craft.craftingTable.setPos(2, 64, 2, "crafting_table");
        craft.ensureInitialized();
        assertTrue("target joins the chain", craft.craft.chain.contains("sticky_piston"));
        JobPresetCompiler.CompileResult r7 = JobPresetCompiler.compile(craft);
        assertTrue("craft compile ok: " + r7.errors(), r7.ok());
        assertTrue("craft chain emitted", r7.text().contains("craft_chain([\"iron_block\""));
        assertTrue("craft goal", r7.text().contains("if made >= 5000"));
        Parser.parse(r7.text());
        passes++;
        for (JobPreset.CraftConfig.Goal g : JobPreset.CraftConfig.Goal.values()) {
            craft.craft.goal = g;
            craft.craft.waitForSupply = g == JobPreset.CraftConfig.Goal.FILL;
            JobPresetCompiler.CompileResult rg = JobPresetCompiler.compile(craft);
            assertTrue("craft " + g + " ok: " + rg.errors(), rg.ok());
            Parser.parse(rg.text());
            passes++;
        }
        JobPreset copy = craft.deepCopy("c2", "Copy");
        assertEquals("craft deep copy chain", copy.craft.chain, craft.craft.chain);
        craft.craft.outputChests.clear();
        craft.craft.goal = JobPreset.CraftConfig.Goal.FILL;
        assertTrue("fill needs an output", !JobPresetCompiler.compile(craft).ok());
    }

    public static void main(String[] args) throws Exception {
        testCatalog();
        testDeepCopyAndLocations();
        testStoreRoundtrip();
        testCompileAndParseAllTemplates();
        System.out.println("JobPresetTest: " + passes + " checks passed.");
    }
}
