package dev.manhattan.replay;

import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Pure soft-reflection bridge over {@code com.moulberry.flashback.*} (Flashback 0.43.6–0.50.0 / MC 26.3).
 *
 * <p>Has zero compile-time dependency on Flashback and degrades cleanly to a safe no-op
 * when Flashback is absent or running offline in unit tests.
 */
public final class FlashbackBridge {
    private static final Logger LOG = LoggerFactory.getLogger("manhattan-replay");
    private static final String FLASHBACK_MOD_ID = "flashback";

    private static final ExecutorService EXPORT_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "manhattan-replay-export");
        t.setDaemon(true);
        return t;
    });
    private static final Set<CompletableFuture<Void>> IN_FLIGHT_EXPORTS = ConcurrentHashMap.newKeySet();
    private static final Object DETACH_LOCK = new Object();

    private static volatile boolean initialized;
    private static volatile boolean available;
    private static volatile String version = "";

    private static Field recorderField;
    private static Method startRecordingReplayMethod;
    private static Method getDataDirectoryMethod;
    private static Method getReplayFolderMethod;

    private static Method endTickWithContextMethod;
    private static Method finishMethod;
    private static Method addMarkerMethod;
    private static Field asyncReplaySaverField;
    private static Field recordFolderField;
    private static Field writtenTicksField;

    private static Method exportMethod;
    private static Constructor<?> replayMarkerCtor;
    private static int replayMarkerCtorParamCount;

    public record ExportOutcome(boolean ok, Path outZip, int ticks, String error) {}

    private FlashbackBridge() {}

    private static void ensureInit() {
        if (initialized) return;
        synchronized (FlashbackBridge.class) {
            if (initialized) return;
            try {
                FabricLoader loader = FabricLoader.getInstance();
                if (loader == null || !loader.isModLoaded(FLASHBACK_MOD_ID)) {
                    available = false;
                    version = "";
                    initialized = true;
                    return;
                }
                Optional<ModContainer> mod = loader.getModContainer(FLASHBACK_MOD_ID);
                version = mod.map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("");

                Class<?> flashbackCls = Class.forName("com.moulberry.flashback.Flashback");
                recorderField = findField(flashbackCls, "RECORDER");
                startRecordingReplayMethod = findMethod(flashbackCls, "startRecordingReplay");
                getDataDirectoryMethod = findMethodOptional(flashbackCls, "getDataDirectory");
                getReplayFolderMethod = findMethodOptional(flashbackCls, "getReplayFolder");

                Class<?> recorderCls = Class.forName("com.moulberry.flashback.record.Recorder");
                endTickWithContextMethod = findMethod(recorderCls, "endTickWithContext", boolean.class);
                finishMethod = findMethod(recorderCls, "finish");
                writtenTicksField = findFieldOptional(recorderCls, "writtenTicks");
                asyncReplaySaverField = findFieldOptional(recorderCls, "asyncReplaySaver");
                if (asyncReplaySaverField != null) {
                    recordFolderField = findFieldOptional(asyncReplaySaverField.getType(), "recordFolder");
                }

                Class<?> exporterCls = Class.forName("com.moulberry.flashback.record.ReplayExporter");
                exportMethod = findMethod(exporterCls, "export", Path.class, Path.class, String.class);

                try {
                    Class<?> markerCls = Class.forName("com.moulberry.flashback.record.ReplayMarker");
                    addMarkerMethod = findMethodOptional(recorderCls, "addMarker", markerCls);
                    for (Constructor<?> ctor : markerCls.getDeclaredConstructors()) {
                        Class<?>[] params = ctor.getParameterTypes();
                        if (params.length == 3 && params[0] == int.class && params[2] == String.class) {
                            ctor.setAccessible(true);
                            replayMarkerCtor = ctor;
                            replayMarkerCtorParamCount = 3;
                            break;
                        } else if (params.length == 2 && params[0] == int.class && params[1] == String.class) {
                            ctor.setAccessible(true);
                            replayMarkerCtor = ctor;
                            replayMarkerCtorParamCount = 2;
                        }
                    }
                } catch (Throwable t) {
                    LOG.debug("[Replay] Optional ReplayMarker reflection unavailable: {}", t.toString());
                }

                available = true;
                LOG.info("[Replay] Detected Flashback {} via reflection bridge.", version);
            } catch (Throwable t) {
                available = false;
                version = "";
                LOG.debug("[Replay] Flashback unavailable ({}).", t.toString());
            }
            initialized = true;
        }
    }

    public static boolean isAvailable() {
        ensureInit();
        return available;
    }

    public static String flashbackVersion() {
        ensureInit();
        return version;
    }

    public static boolean isRecording() {
        return getRecorder() != null;
    }

    public static int currentWrittenTicks() {
        Object rec = getRecorder();
        return rec == null ? 0 : readWrittenTicks(rec);
    }

    public static Path currentTempFolder() {
        Object rec = getRecorder();
        if (rec == null || asyncReplaySaverField == null || recordFolderField == null) return null;
        try {
            Object saver = asyncReplaySaverField.get(rec);
            if (saver == null) return null;
            Object folder = recordFolderField.get(saver);
            return folder instanceof Path p ? p : null;
        } catch (Throwable t) {
            return null;
        }
    }

    public static Path dataDirectory() {
        if (!isAvailable() || getDataDirectoryMethod == null) return null;
        try {
            Object res = getDataDirectoryMethod.invoke(null);
            return res instanceof Path p ? p : null;
        } catch (Throwable t) {
            return null;
        }
    }

    public static Path replayFolder() {
        if (!isAvailable() || getReplayFolderMethod == null) return null;
        try {
            Object res = getReplayFolderMethod.invoke(null);
            return res instanceof Path p ? p : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Starts a Flashback recording on the client thread if none is currently active.
     *
     * @return {@code true} if {@code Flashback.RECORDER != null} after the call.
     */
    public static boolean startRecording() {
        if (!isAvailable()) return false;
        try {
            if (getRecorder() == null) {
                startRecordingReplayMethod.invoke(null);
            }
            return getRecorder() != null;
        } catch (Throwable t) {
            LOG.error("[Replay] Failed to start Flashback recording: {}", rootMessage(t), t);
            return false;
        }
    }

    /**
     * Safely attaches a marker to the currently active Flashback recorder, ignoring failures.
     */
    public static void addMarker(int rgb, String description) {
        Object rec = getRecorder();
        if (rec == null || addMarkerMethod == null || replayMarkerCtor == null) return;
        try {
            String desc = description == null ? "" : description;
            Object marker = replayMarkerCtorParamCount == 3
                    ? replayMarkerCtor.newInstance(rgb, null, desc)
                    : replayMarkerCtor.newInstance(rgb, desc);
            addMarkerMethod.invoke(rec, marker);
        } catch (Throwable t) {
            LOG.debug("[Replay] Could not add ReplayMarker: {}", rootMessage(t));
        }
    }

    /**
     * Atomically detaches {@code Flashback.RECORDER}, ends the current tick on the caller (client) thread,
     * and finishes + exports the zip asynchronously on {@code manhattan-replay-export}.
     */
    public static void finishAndExportAsync(Path outZip, String displayName, Consumer<ExportOutcome> callback) {
        if (!isAvailable()) {
            notifyOutcome(callback, new ExportOutcome(false, outZip, 0, "Flashback mod is not loaded"));
            return;
        }
        Object rec;
        synchronized (DETACH_LOCK) {
            rec = getRecorder();
            if (rec != null) {
                try {
                    recorderField.set(null, null);
                } catch (Throwable t) {
                    notifyOutcome(callback, new ExportOutcome(false, outZip, 0, "Failed to detach RECORDER: " + rootMessage(t)));
                    return;
                }
            }
        }
        if (rec == null) {
            notifyOutcome(callback, new ExportOutcome(false, outZip, 0, "No active Flashback recorder"));
            return;
        }

        int ticksBeforeFinish = readWrittenTicks(rec);
        try {
            endTickWithContextMethod.invoke(rec, Boolean.TRUE);
            ticksBeforeFinish = Math.max(ticksBeforeFinish, readWrittenTicks(rec));
        } catch (Throwable t) {
            LOG.error("[Replay] endTickWithContext(true) failed: {}", rootMessage(t), t);
            notifyOutcome(callback, new ExportOutcome(false, outZip, ticksBeforeFinish, "endTickWithContext failed: " + rootMessage(t)));
            return;
        }

        final int preFinishTicks = ticksBeforeFinish;
        final String safeName = (displayName == null || displayName.isBlank()) ? "Manhattan Replay" : displayName;
        CompletableFuture<Void> task = new CompletableFuture<>();
        IN_FLIGHT_EXPORTS.add(task);
        EXPORT_EXECUTOR.submit(() -> {
            int ticks = preFinishTicks;
            try {
                if (outZip.getParent() != null) {
                    Files.createDirectories(outZip.getParent());
                }
                Object folderObj = finishMethod.invoke(rec);
                ticks = Math.max(ticks, readWrittenTicks(rec));
                if (!(folderObj instanceof Path folder)) {
                    throw new IllegalStateException("Recorder.finish() returned non-Path: " + folderObj);
                }
                exportMethod.invoke(null, folder, outZip, safeName);
                notifyOutcome(callback, new ExportOutcome(true, outZip, ticks, null));
            } catch (Throwable t) {
                String msg = rootMessage(t);
                LOG.error("[Replay] Async replay export to {} failed: {}", outZip, msg, t);
                notifyOutcome(callback, new ExportOutcome(false, outZip, ticks, msg));
            } finally {
                IN_FLIGHT_EXPORTS.remove(task);
                task.complete(null);
            }
        });
    }

    /**
     * Waits up to {@code timeoutMs} for any in-flight async exports to finish (used on disconnect).
     */
    public static void shutdownFlush(long timeoutMs) {
        List<CompletableFuture<Void>> pending = new ArrayList<>(IN_FLIGHT_EXPORTS);
        if (pending.isEmpty()) return;
        try {
            long waitMs = Math.max(1L, timeoutMs);
            CompletableFuture.allOf(pending.toArray(new CompletableFuture[0]))
                    .get(waitMs, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            LOG.warn("[Replay] Timed out or interrupted waiting for replay export flush: {}", rootMessage(t));
        }
    }

    private static Object getRecorder() {
        if (!isAvailable() || recorderField == null) return null;
        try {
            return recorderField.get(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static int readWrittenTicks(Object rec) {
        if (rec == null || writtenTicksField == null) return 0;
        try {
            return writtenTicksField.getInt(rec);
        } catch (Throwable t) {
            return 0;
        }
    }

    private static void notifyOutcome(Consumer<ExportOutcome> callback, ExportOutcome outcome) {
        if (callback == null) return;
        try {
            callback.accept(outcome);
        } catch (Throwable t) {
            LOG.error("[Replay] Export callback threw: {}", t.toString(), t);
        }
    }

    private static String rootMessage(Throwable t) {
        Throwable cur = t;
        while (cur instanceof InvocationTargetException && cur.getCause() != null) {
            cur = cur.getCause();
        }
        String m = cur.getMessage();
        return (m != null && !m.isBlank()) ? m : cur.getClass().getSimpleName();
    }

    private static Field findField(Class<?> cls, String name) throws NoSuchFieldException {
        Field f = findFieldOptional(cls, name);
        if (f == null) throw new NoSuchFieldException(cls.getName() + "." + name);
        return f;
    }

    private static Field findFieldOptional(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... params) throws NoSuchMethodException {
        Method m = findMethodOptional(cls, name, params);
        if (m == null) throw new NoSuchMethodException(cls.getName() + "." + name);
        return m;
    }

    private static Method findMethodOptional(Class<?> cls, String name, Class<?>... params) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }
}
