package dev.manhattan;

import java.util.List;

/** Offline tests for the crafting grid planning of {@link CraftProcess} (gradlew craftRecipeTest). */
public class CraftRecipeTest {
    private static int passes = 0;

    private static void eq(String name, int actual, int expected) {
        if (actual != expected) throw new AssertionError("FAIL [" + name + "]: expected <" + expected + "> but got <" + actual + ">");
        passes++;
    }

    public static void main(String[] args) {
        // one kind of item: spread evenly
        eq("192 planks, 3 slots", CraftProcess.maxPer(List.of(64, 64, 64), 64, 3), 64);
        eq("100 planks, 3 slots", CraftProcess.maxPer(List.of(100), 64, 3), 33);
        eq("256 cobblestone, 4 slots", CraftProcess.maxPer(List.of(256), 64, 4), 64);
        // a slot holds one kind: 100 oak + 100 spruce in 3 slots is 50 each, not 66
        eq("mixed wood", CraftProcess.maxPer(List.of(100, 100), 64, 3), 50);
        eq("mixed wood, uneven", CraftProcess.maxPer(List.of(130, 2), 64, 3), 43);
        eq("too little", CraftProcess.maxPer(List.of(1, 1), 64, 3), 0);
        eq("exactly one craft", CraftProcess.maxPer(List.of(1, 1, 1), 64, 3), 1);
        eq("nothing", CraftProcess.maxPer(List.of(), 64, 1), 0);
        eq("capped by the stack size", CraftProcess.maxPer(List.of(500), 64, 1), 64);
        eq("16-stack items", CraftProcess.maxPer(List.of(100), 16, 2), 16);
        System.out.println("CraftRecipeTest: " + passes + " checks passed");
    }
}
