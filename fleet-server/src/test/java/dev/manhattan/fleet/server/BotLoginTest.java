package dev.manhattan.fleet.server;

import dev.manhattan.fleet.botlogin.BotProof;
import dev.manhattan.fleet.botlogin.BotRoster;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

/** The Fleet bot login proof and roster file. */
final class BotLoginTest {
    /** Also in the launcher's crypto.rs: both sides have to agree on it. */
    static final String VECTOR = "ab28aace1ec0a72640b1259b875535c525528f44e449bdef4f92def043be07f7";

    static final String VECTOR_26_4 = "f951a5f6fa654330c86cee96dfcdd3c4b1fb25d7c63832e4a0b5f42d1db2e0b9";

    private BotLoginTest() {}

    static int runAll() throws Exception {
        proof();
        rosterLifecycle();
        badFiles();
        return 3;
    }

    private static byte[] seq(int from, int n) {
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) (from + i);
        return b;
    }

    private static void proof() {
        byte[] secret = seq(0, 32), nonce = seq(32, 32), hash = seq(64, 20);
        byte[] p = BotProof.compute(secret, "+bot001", nonce, hash);
        check(HexFormat.of().formatHex(p).equals(VECTOR), "test vector, was " + HexFormat.of().formatHex(p));
        check(BotProof.verify(secret, "+bot001", nonce, hash, p), "right answer");
        check(!BotProof.verify(secret, "+bot002", nonce, hash, p), "another bot's answer");
        check(!BotProof.verify(secret, "+bot001", seq(33, 32), hash, p), "replayed on another challenge");
        check(!BotProof.verify(secret, "+bot001", nonce, seq(65, 20), p), "relayed to another session");
        check(!BotProof.verify(seq(1, 32), "+bot001", nonce, hash, p), "wrong secret");
        check(!BotProof.verify(secret, "+bot001", nonce, hash, Arrays.copyOf(p, 31)), "short answer");
        byte[] p264 = BotProof.compute(secret, "+bot001", nonce, seq(64, 32));
        check(HexFormat.of().formatHex(p264).equals(VECTOR_26_4), "26.4 test vector, was " + HexFormat.of().formatHex(p264));
    }

    private static void rosterLifecycle() throws Exception {
        Path dir = Files.createTempDirectory("fleet-bots");
        Path file = dir.resolve("bots.json"), pairing = dir.resolve("pairing.json");
        BotRoster r = new BotRoster(file, pairing);
        check(!r.enabled() && r.error() == null && Files.notExists(file), "off and no file by default");
        check(r.add(2).equals(List.of("+bot001", "+bot002")), "first names");
        check(!r.enabled(), "adding bots does not turn it on");
        r.setEnabled(true);
        check(r.remove("+bot001") && !r.remove("+bot001"), "remove once");
        check(r.add(2).equals(List.of("+bot001", "+bot003")), "fills gaps");
        r.setCap(5);
        BotRoster again = new BotRoster(file, pairing);
        check(again.enabled() && again.cap() == 5 && again.bots().size() == 3, "survives a restart");

        byte[] nonce = seq(1, 32), hash = seq(2, 20);
        byte[] old = BotProof.compute(secretOf(pairing), "+bot002", nonce, hash);
        int gen = r.check("+bot002", nonce, hash, old);
        check(gen == r.generation(), "pairing file's secret works");
        check(r.check("+bot009", nonce, hash, BotProof.compute(secretOf(pairing), "+bot009", nonce, hash)) < 0, "not registered");
        r.rotate();
        check(r.generation() != gen && r.check("+bot002", nonce, hash, old) < 0, "old secret is dead");
        check(r.check("+bot002", nonce, hash, BotProof.compute(secretOf(pairing), "+bot002", nonce, hash)) >= 0, "new one works");
        r.setEnabled(false);
        check(r.check("+bot002", nonce, hash, BotProof.compute(secretOf(pairing), "+bot002", nonce, hash)) < 0, "off is off");
    }

    private static byte[] secretOf(Path pairing) throws IOException {
        return Base64.getDecoder().decode(com.google.gson.JsonParser.parseString(Files.readString(pairing))
                .getAsJsonObject().get("secret").getAsString());
    }

    private static void badFiles() throws Exception {
        String secret = Base64.getEncoder().encodeToString(seq(0, 32));
        for (String text : List.of("", "{ nonsense", "{\"enabled\":true,\"bots\":[]}",
                "{\"enabled\":true,\"secret\":\"c2hvcnQ=\",\"cap\":1,\"bots\":[]}",
                "{\"enabled\":true,\"secret\":\"" + secret + "\",\"cap\":1,\"bots\":[\"Notch\"]}",
                "{\"enabled\":true,\"secret\":\"" + secret + "\",\"cap\":1,\"bots\":[\"+a\",\"+a\"]}",
                "{\"enabled\":true,\"secret\":\"" + secret + "\",\"cap\":-1,\"bots\":[]}")) {
            Path file = Files.createTempDirectory("fleet-bots").resolve("bots.json");
            Files.writeString(file, text);
            BotRoster r = new BotRoster(file, file.resolveSibling("pairing.json"));
            check(!r.enabled() && r.error() != null, "off: " + text);
            check(!r.error().contains(secret), "the error does not show the secret");
            boolean threw = false;
            try { r.add(1); } catch (IOException e) { threw = true; }
            check(threw && Files.readString(file).equals(text), "never written over: " + text);
        }
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError("BotLoginTest: " + what);
    }
}
