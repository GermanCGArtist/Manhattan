package dev.midtown.api;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;

import java.util.Collection;
import java.util.List;

/**
 * Abstraction over terrain navigation, mining, pause/resume lifecycle, and safety/setting hooks.
 * <p>
 * Implementations include {@code MidtownEngine}.
 */
public interface PathEngine {

    /** Canonical engine identifier (e.g. {@code "midtown"}). */
    String name();

    /** Starts navigating to {@code goal}, replacing any active goal or mining task. */
    void goTo(GoalSpec goal);

    /**
     * Like {@link #goTo}, but never handed to the {@link TravelHook} (the road engine uses it for its legs).
     */
    default void goToDirect(GoalSpec goal) {
        goTo(goal);
    }

    /**
     * Starts mining blocks matching {@code filter}, optionally bounded to {@code box}.
     *
     * @param filter block filter to match
     * @param box    optional bounding area, or {@code null} for unbounded search
     */
    void mine(BlockFilter filter, Area box);

    /** Starts mining blocks matching {@code filter} without an area bound. */
    default void mine(BlockFilter filter) {
        mine(filter, null);
    }

    /** Suspends the active task and releases movement/input overrides. */
    void pause();

    /** Resumes a previously paused task if one exists. */
    void resume();

    /** Cancels any active task and returns to {@link EngineStatus#IDLE}. */
    void cancel();

    /** Current lifecycle status of this engine. */
    EngineStatus status();

    /** The status of the engine's own current goal, also while a {@link TravelHook} runs a trip. */
    default EngineStatus rawStatus() {
        return status();
    }

    /** True while the engine is planning, moving, or stuck on an active task. */
    default boolean isBusy() {
        EngineStatus s = status();
        return s == EngineStatus.PLANNING || s == EngineStatus.MOVING || s == EngineStatus.STUCK;
    }

    /** Optional per-client-tick update hook for status tracking and local execution. */
    default void tick() {}

    // ------------------------------------------------------------------ safety & setting hooks

    default void setAllowBreak(boolean allow) {}

    default boolean allowBreak() {
        return true;
    }

    default void setAllowPlace(boolean allow) {}

    default boolean allowPlace() {
        return true;
    }

    default void setAllowParkourPlace(boolean allow) {}

    default boolean allowParkourPlace() {
        return true;
    }

    default void addProtectedArea(String name, Area area) {}

    default void setProtectedArea(String name, List<Area> boxes) {
        removeProtectedArea(name);
        if (boxes != null) {
            for (Area a : boxes) addProtectedArea(name, a);
        }
    }

    default void removeProtectedArea(String name) {}

    /**
     * Boxes nothing may be placed into (breaking stays allowed), under a name; null or empty removes them.
     * Used to keep a just-cleared area clear while the bot climbs out of it.
     */
    default void setNoPlaceArea(String name, List<Area> boxes) {}

    /**
     * Grants navigation writes (breaking with allowBreak, placing with allowPlace) inside {@code boxes} under
     * {@code name}; null or empty withdraws the grant. Without any grant navigation never breaks or places.
     */
    default void setWriteArea(String name, List<Area> boxes) {}

    /**
     * Boxes nothing should be placed into when there is another way: a path is first planned without placing in
     * them, and only when none reaches the goal is it planned again without them. Null or empty removes them.
     * Used for areas the bot has cleared, so a later trip walks out by their stair instead of pillaring up
     * inside them (a pillar there is a block left in a finished dig).
     */
    default void setSoftNoPlaceArea(String name, List<Area> boxes) {}

    /** Boxes nothing may be broken in (placing stays allowed), under a name; null or empty removes them. */
    default void setNoBreakArea(String name, List<Area> boxes) {}

    default void clearProtectedAreas() {}

    /**
     * A walk boundary: the bot may only stand inside these boxes (it never steps out, a goal outside fails).
     * Null or empty removes it.
     */
    default void setConfineArea(List<Area> boxes) {}

    /** The walk boundary, empty when there is none. */
    default List<Area> confineArea() {
        return List.of();
    }

    default boolean isProtectedAt(BlockPos pos) {
        return false;
    }

    default void setDisallowedBreakBlocks(Collection<Block> blocks) {}

    /** Applies a named engine setting; returns true if accepted. */
    default boolean setSetting(String name, String value) {
        return false;
    }

    /** Reads a named engine setting as text, or {@code null} if unknown. */
    default String getSetting(String name) {
        return null;
    }
}
