package dev.manhattan;

import java.util.List;
import java.util.Objects;

/**
 * Offline unit tests for {@link TradeSpec} and parser support for 1-5 arg trading builtins.
 */
public class TradeSpecTest {

    private static int passes = 0;

    private static void assertTrue(String name, boolean cond) {
        if (!cond) throw new AssertionError("FAIL [" + name + "]: expected true");
        passes++;
    }

    private static void assertEquals(String name, Object actual, Object expected) {
        if (!Objects.equals(actual, expected)) {
            throw new AssertionError("FAIL [" + name + "]: expected <" + expected + "> but got <" + actual + ">");
        }
        passes++;
    }

    private static void testParseEnchantSpec() {
        assertEquals("null spec", TradeSpec.parseEnchantSpec(null), null);
        assertEquals("empty spec", TradeSpec.parseEnchantSpec(""), null);
        assertEquals("blank spec", TradeSpec.parseEnchantSpec("   "), null);

        assertEquals("mending", TradeSpec.parseEnchantSpec("mending"), new TradeSpec.EnchantReq("mending", 1));
        assertEquals("minecraft:Mending", TradeSpec.parseEnchantSpec("minecraft:Mending"), new TradeSpec.EnchantReq("mending", 1));
        assertEquals("efficiency:5", TradeSpec.parseEnchantSpec("efficiency:5"), new TradeSpec.EnchantReq("efficiency", 5));
        assertEquals("efficiency 5", TradeSpec.parseEnchantSpec("efficiency 5"), new TradeSpec.EnchantReq("efficiency", 5));
        assertEquals("trimmed minecraft:unbreaking 3",
                TradeSpec.parseEnchantSpec("  minecraft:unbreaking 3  "),
                new TradeSpec.EnchantReq("unbreaking", 3));
        assertEquals("minLevel clamped >= 1", TradeSpec.parseEnchantSpec("fortune:0"), new TradeSpec.EnchantReq("fortune", 1));
    }

    private static void testFormatCacheKey() {
        assertEquals("sell-only key",
                TradeSpec.formatCacheKey("iron_ingot", null, null, null, 0),
                "iron_ingot|||");
        assertEquals("book enchant key",
                TradeSpec.formatCacheKey("emerald", "book", "enchanted_book", "mending", 1),
                "emerald|book|enchanted_book|mending:1");
        assertEquals("gear enchant key",
                TradeSpec.formatCacheKey("emerald", "", "diamond_pickaxe", "efficiency", 5),
                "emerald||diamond_pickaxe|efficiency:5");
        assertEquals("deterministic",
                TradeSpec.formatCacheKey("emerald", "book", "enchanted_book", "mending", 1),
                TradeSpec.formatCacheKey("emerald", "book", "enchanted_book", "mending", 1));
    }

    private static void testParserTradingBuiltins() {
        String script = """
                let a = villagers("hall")
                let b = villagers("hall", "iron_ingot")
                let c = villagers("hall", "emerald", "diamond_pickaxe")
                let d = villagers("hall", "emerald", "enchanted_book", "book")
                let e = villagers("hall", "emerald", "enchanted_book", "book", "mending")
                let r1 = trade(a[0], "iron_ingot")
                let r2 = trade(a[0], "emerald", "diamond_pickaxe")
                let r3 = trade(a[0], "emerald", "enchanted_book", "book")
                let r4 = trade(a[0], "emerald", "enchanted_book", "book", "efficiency:5")
                let s1 = all_sold_out("hall", "iron_ingot")
                let s2 = all_sold_out("hall", "emerald", "diamond_pickaxe")
                let s3 = all_sold_out("hall", "emerald", "enchanted_book", "book")
                let s4 = all_sold_out("hall", "emerald", "enchanted_book", "book", "mending")
                """;
        List<Ast.Stmt> stmts = Parser.parse(script);
        assertEquals("parsed 13 statements", stmts.size(), 13);
        assertTrue("all statements non-null", stmts.stream().noneMatch(Objects::isNull));
    }

    public static void main(String[] args) {
        testParseEnchantSpec();
        testFormatCacheKey();
        testParserTradingBuiltins();
        System.out.println("TradeSpecTest: " + passes + " checks passed.");
    }
}
