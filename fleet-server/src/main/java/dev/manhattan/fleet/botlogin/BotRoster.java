package dev.manhattan.fleet.botlogin;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * The bots that may join without a Mojang account, and the secret they prove they know:
 * {@code config/manhattan-fleet-bots.json}. Off until {@code /fleet bots enable}. A file that cannot be read turns bot
 * login off and is never written over. Read from network threads, changed from the server thread.
 */
public final class BotRoster {
    /** Mojang names have only letters, digits and _, so a name with + never belongs to a real player. */
    public static final char PREFIX = '+';
    public static final int MAX_BOTS = 256;
    public static final int DEFAULT_CAP = 16;
    private static final int SECRET_BYTES = 32;
    private static final Pattern NAME = Pattern.compile("\\+[a-z0-9_]{1,15}");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    /** The file's shape. */
    private static final class Data {
        boolean enabled;
        String secret;
        int cap = DEFAULT_CAP;
        List<String> bots = new ArrayList<>();
    }

    private record State(boolean enabled, byte[] secret, int cap, TreeSet<String> bots, String error, int generation) {}

    private final Path file;
    private final Path pairingFile;
    private volatile State state = new State(false, null, DEFAULT_CAP, new TreeSet<>(), null, 0);

    public BotRoster(Path file, Path pairingFile) {
        this.file = file;
        this.pairingFile = pairingFile;
        reload();
    }

    public static boolean isBotName(String name) {
        return name != null && !name.isEmpty() && name.charAt(0) == PREFIX;
    }

    public synchronized void reload() {
        int gen = state.generation + 1;
        if (Files.notExists(file)) {
            state = new State(false, null, DEFAULT_CAP, new TreeSet<>(), null, gen);
            return;
        }
        try {
            Data d = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), Data.class);
            if (d == null) throw new IOException("the file is empty");
            byte[] secret = null;
            if (d.secret != null) {
                secret = Base64.getDecoder().decode(d.secret);
                if (secret.length != SECRET_BYTES) throw new IOException("the secret must be " + SECRET_BYTES + " bytes");
            }
            TreeSet<String> bots = new TreeSet<>();
            for (String b : d.bots == null ? List.<String>of() : d.bots) {
                if (b == null || !NAME.matcher(b).matches()) throw new IOException("bad bot name " + b);
                if (!bots.add(b)) throw new IOException("bot " + b + " is listed twice");
            }
            if (bots.size() > MAX_BOTS) throw new IOException("more than " + MAX_BOTS + " bots");
            if (d.cap < 0 || d.cap > MAX_BOTS) throw new IOException("cap must be 0 to " + MAX_BOTS);
            if (d.enabled && secret == null) throw new IOException("enabled without a secret");
            state = new State(d.enabled, secret, d.cap, bots, null, gen);
        } catch (IOException | RuntimeException e) {
            // Only the kind of error for parse failures: Gson's message can quote the file, secret included.
            String why = e instanceof IOException ? e.getMessage() : "not valid (" + e.getClass().getSimpleName() + ")";
            state = new State(false, null, 0, new TreeSet<>(), why, gen);
        }
    }

    public boolean enabled() {
        State s = state;
        return s.enabled && s.secret != null && s.error == null;
    }

    /** Why the file could not be used, or null. */
    public String error() {
        return state.error;
    }

    public int cap() {
        return state.cap;
    }

    public List<String> bots() {
        return List.copyOf(state.bots);
    }

    public boolean isRegistered(String name) {
        return name != null && state.bots.contains(name);
    }

    /** Goes up with every new secret or reload: a login proven under an older one no longer counts. */
    public int generation() {
        return state.generation;
    }

    /** Checks an answer; returns the generation it was proven under, or -1. */
    public int check(String name, byte[] nonce, byte[] sessionHash, byte[] answer) {
        State s = state;
        if (!s.enabled || s.secret == null || !s.bots.contains(name)) return -1;
        return BotProof.verify(s.secret, name, nonce, sessionHash, answer) ? s.generation : -1;
    }

    public synchronized void setEnabled(boolean on) throws IOException {
        State s = usable();
        byte[] secret = on && s.secret == null ? newSecret() : s.secret;
        commit(new State(on, secret, s.cap, s.bots, null, s.generation));
    }

    public synchronized void setCap(int cap) throws IOException {
        if (cap < 0 || cap > MAX_BOTS) throw new IOException("the cap must be 0 to " + MAX_BOTS);
        State s = usable();
        commit(new State(s.enabled, s.secret, cap, s.bots, null, s.generation));
    }

    /** Registers the next {@code count} free names (+bot001, ...) and writes the pairing file. */
    public synchronized List<String> add(int count) throws IOException {
        State s = usable();
        if (count < 1 || s.bots.size() + count > MAX_BOTS) throw new IOException("the roster holds up to " + MAX_BOTS + " bots");
        TreeSet<String> bots = new TreeSet<>(s.bots);
        List<String> added = new ArrayList<>();
        for (int i = 1; added.size() < count; i++) {
            String name = String.format("%cbot%03d", PREFIX, i);
            if (bots.add(name)) added.add(name);
        }
        commit(new State(s.enabled, s.secret == null ? newSecret() : s.secret, s.cap, bots, null, s.generation));
        writePairing();
        return added;
    }

    public synchronized boolean remove(String name) throws IOException {
        State s = usable();
        TreeSet<String> bots = new TreeSet<>(s.bots);
        if (!bots.remove(name)) return false;
        commit(new State(s.enabled, s.secret, s.cap, bots, null, s.generation));
        return true;
    }

    /** A new secret: every bot has to be paired again. */
    public synchronized void rotate() throws IOException {
        State s = usable();
        commit(new State(s.enabled, newSecret(), s.cap, s.bots, null, s.generation + 1));
        writePairing();
    }

    private State usable() throws IOException {
        State s = state;
        if (s.error != null) throw new IOException(file.getFileName() + " cannot be used: " + s.error
                + ". Fix or delete it, then /fleet reload");
        return s;
    }

    /** Saves first: a change that could not be written is not applied. */
    private void commit(State s) throws IOException {
        Data d = new Data();
        d.enabled = s.enabled;
        d.secret = s.secret == null ? null : Base64.getEncoder().encodeToString(s.secret);
        d.cap = s.cap;
        d.bots = new ArrayList<>(s.bots);
        write(file, GSON.toJson(d));
        state = s;
    }

    private void writePairing() throws IOException {
        State s = state;
        write(pairingFile, GSON.toJson(new Pairing(1, Base64.getEncoder().encodeToString(s.secret), new ArrayList<>(s.bots))));
    }

    /** What the launcher imports. */
    private record Pairing(int format, String secret, List<String> bots) {}

    private static byte[] newSecret() {
        byte[] b = new byte[SECRET_BYTES];
        new SecureRandom().nextBytes(b);
        return b;
    }

    private static void write(Path path, String text) throws IOException {
        if (path.getParent() != null) Files.createDirectories(path.getParent());
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        Files.deleteIfExists(tmp);
        if (path.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.createFile(tmp, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        }
        Files.writeString(tmp, text, StandardCharsets.UTF_8);
        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
