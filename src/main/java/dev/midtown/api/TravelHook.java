package dev.midtown.api;

/**
 * A layer above the engine that may take a long trip over (Harlem, the road engine). The engine asks it on every
 * {@link PathEngine#goTo}; when it takes the trip, it drives the engine leg by leg through
 * {@link PathEngine#goToDirect}, which never comes back here.
 */
public interface TravelHook {

    /** The hook in use, or null. */
    static TravelHook current() {
        return Holder.hook;
    }

    static void install(TravelHook hook) {
        Holder.hook = hook;
    }

    /** Called by {@link PathEngine#goTo}: true when the hook takes the trip over (the engine then does nothing). */
    boolean onGoTo(PathEngine engine, GoalSpec goal);

    /** True while a trip is running. */
    boolean active();

    /** What the engine reports while a trip runs, given the current leg's status. */
    EngineStatus status(EngineStatus legStatus);

    /** Once per client tick after the engine's own tick, while {@link #active()} and not paused. */
    void tick(PathEngine engine);

    /** The trip ends (cancel, mine, a new goal elsewhere): give back everything the hook changed. */
    void onCancel(PathEngine engine);

    final class Holder {
        private static volatile TravelHook hook;

        private Holder() {}
    }
}
