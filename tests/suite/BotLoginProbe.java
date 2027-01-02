import dev.manhattan.fleet.botlogin.BotProof;
import dev.manhattan.fleet.wire.FleetWire;

import javax.crypto.Cipher;
import javax.crypto.CipherInputStream;
import javax.crypto.CipherOutputStream;
import javax.crypto.KDF;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.HKDFParameterSpec;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.X509EncodedKeySpec;
import java.util.*;
import java.util.zip.*;

/**
 * A bare Minecraft client for bot_login_check.py: logs in as a Fleet bot in one of several honest or dishonest ways,
 * stays in the world and prints one line per event. Args: port name secret(base64) mode [hex answer].
 * Speaks protocol 777 (26.3), or the one of -Dprotocol: the login is another one since 778 (26.4).
 * Modes: ok, noanswer (says it does not know the channel), silent (never answers), replay (sends the given answer).
 */
public final class BotLoginProbe {
    private static InputStream in;
    private static OutputStream out;
    private static int compression = -1;
    private static final int PROTOCOL = Integer.getInteger("protocol", 777);
    private static final boolean MC_26_3 = PROTOCOL == 777;

    private static boolean answered;

    /** A server that just started drops some connections before the first login packet: try again, as the Engine does. */
    public static void main(String[] a) throws Exception {
        for (int i = 0; i < 5 && !answered; i++) {
            if (i > 0) Thread.sleep(500L * i);
            connect(a);
        }
        say("CLOSED");
    }

    private static void connect(String[] a) throws Exception {
        String name = a[1], mode = a[3];
        byte[] secret = Base64.getDecoder().decode(a[2]);
        try (Socket s = new Socket("127.0.0.1", Integer.parseInt(a[0]))) {
            s.setTcpNoDelay(true);
            in = new BufferedInputStream(s.getInputStream());
            out = s.getOutputStream();
            send(0, cat(var(PROTOCOL), str("127.0.0.1"), new byte[]{0, 1}, var(2)));
            send(0, cat(str(name), new byte[16]));
            login(name, secret, mode, a.length > 4 ? HexFormat.of().parseHex(a[4]) : null);
            send(0, cat(str("en_us"), new byte[]{4}, var(0), new byte[]{1, 0x7f}, var(1), new byte[]{0, 1}, var(0)));
            configure();
            say("JOINED");
            play();
        } catch (EOFException | java.net.SocketException e) {
            // main says so
        }
    }

    private static void login(String name, byte[] secret, String mode, byte[] replay) throws Exception {
        byte[] session = null;
        Cipher[] ciphers = null;
        int threshold = -1;
        while (true) {
            DataInputStream p = recv();
            answered = true;
            switch (readVar(p)) {
                case 0 -> { say("REFUSED " + readStr(p)); System.exit(0); }
                case 1 -> {
                    if (!MC_26_3) {
                        long salt = p.readLong();
                        String id = readStr(p);
                        byte[] key = readBytes(p);
                        boolean mojang = p.readBoolean();
                        say("ENCRYPT mojang=" + mojang);
                        KeyPair mine = KeyPairGenerator.getInstance("X25519").generateKeyPair();
                        byte[] own = mine.getPublic().getEncoded();
                        KeyAgreement agree = KeyAgreement.getInstance("X25519");
                        agree.init(mine.getPrivate());
                        agree.doPhase(KeyFactory.getInstance("X25519").generatePublic(new X509EncodedKeySpec(key)), true);
                        byte[] shared = agree.generateSecret();
                        byte[] salts = java.nio.ByteBuffer.allocate(32).putLong(salt).putLong(3195254534265565831L)
                                .putLong(8302438179253405948L).putLong(6794457759077931664L).array();
                        String names = "a=" + id + ";b=" + name, stream = names + ";protocol=" + PROTOCOL;
                        Mac sign = Mac.getInstance("HmacSHA256");
                        sign.init(new SecretKeySpec(derive(shared, salts, "verify;" + names, 32), "HmacSHA256"));
                        byte[] plus = {'+'};
                        session = sign.doFinal(cat(java.nio.ByteBuffer.allocate(4).putInt(PROTOCOL).array(), plus,
                                java.nio.ByteBuffer.allocate(8).putLong(salt).array(), plus, new byte[]{(byte) (mojang ? 1 : 2)}, plus,
                                id.getBytes(StandardCharsets.UTF_8), plus, key, plus, name.getBytes(StandardCharsets.UTF_8), plus, own));
                        Random ivs = new Random(Arrays.hashCode(session));
                        byte[] inIv = new byte[16], outIv = new byte[16];
                        ivs.nextBytes(inIv);
                        ivs.nextBytes(outIv);
                        ciphers = new Cipher[]{cfb(Cipher.DECRYPT_MODE, derive(shared, salts, "a_to_b;" + stream, 16), inIv),
                                cfb(Cipher.ENCRYPT_MODE, derive(shared, salts, "b_to_a;" + stream, 16), outIv)};
                        send(1, cat(var(own.length), own, session));
                        break;
                    }
                    String id = readStr(p);
                    byte[] key = readBytes(p), challenge = readBytes(p);
                    boolean mojang = p.readBoolean();
                    say("ENCRYPT mojang=" + mojang);
                    byte[] aes = new byte[16];
                    new SecureRandom().nextBytes(aes);
                    MessageDigest sha = MessageDigest.getInstance("SHA-1");
                    sha.update(id.getBytes(StandardCharsets.ISO_8859_1));
                    sha.update(aes);
                    sha.update(key);
                    session = sha.digest();
                    Cipher rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding");
                    rsa.init(Cipher.ENCRYPT_MODE, KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(key)));
                    byte[] k = rsa.doFinal(aes), c = rsa.doFinal(challenge);
                    send(1, cat(var(k.length), k, var(c.length), c));
                    in = new CipherInputStream(in, cfb(Cipher.DECRYPT_MODE, aes, aes));
                    out = new CipherOutputStream(out, cfb(Cipher.ENCRYPT_MODE, aes, aes));
                }
                case 2 -> {
                    send(3);
                    byte[] rest = p.readAllBytes();
                    if (!MC_26_3 && (rest[rest.length - 1] & 2) != 0) compression = threshold;
                    return;
                }
                case 3 -> {
                    threshold = readVar(p);
                    if (MC_26_3) compression = threshold;
                }
                case 6 -> {
                    int options = p.readUnsignedByte();
                    send(5);
                    if ((options & 1) != 0) {
                        in = new CipherInputStream(in, ciphers[0]);
                        out = new CipherOutputStream(out, ciphers[1]);
                    }
                    if ((options & 2) != 0) compression = threshold;
                }
                case 4 -> {
                    int tx = readVar(p);
                    String channel = readStr(p);
                    if (!channel.equals("manhattan:bot_login") || mode.equals("noanswer")) { send(2, cat(var(tx), new byte[]{0})); break; }
                    say("CHALLENGE");
                    if (mode.equals("silent")) break;
                    if (p.readByte() != 1) throw new IOException("challenge version");
                    byte[] nonce = new byte[32];
                    p.readFully(nonce);
                    byte[] answer = replay != null ? replay : BotProof.compute(secret, name, nonce, session);
                    say("ANSWER " + HexFormat.of().formatHex(answer));
                    send(2, cat(var(tx), new byte[]{1}, answer));
                }
                case 5 -> send(4, cat(p.readAllBytes(), new byte[]{0}));
                default -> throw new IOException("login packet");
            }
        }
    }

    private static void configure() throws Exception {
        while (true) {
            DataInputStream p = recv();
            switch (readVar(p)) {
                case 0 -> send(1, cat(p.readAllBytes(), new byte[]{0}));
                case 2 -> { say("KICKED " + printable(p.readAllBytes())); System.exit(0); }
                case 3 -> { send(3); return; }
                case 4 -> send(4, p.readAllBytes());
                case 5 -> send(5, p.readAllBytes());
                case 15 -> send(7, new byte[]{0});
                default -> { }
            }
        }
    }

    private static void play() throws Exception {
        boolean hello = false;
        while (true) {
            DataInputStream p = recv();
            int id = readVar(p);
            // 26.4 put a packet in as number 2
            switch (!MC_26_3 && id > 2 ? id - 1 : id) {
                case 11 -> send(11, new byte[]{0x41, 0, 0, 0});
                case 24 -> {
                    if (!readStr(p).equals("manhattan_fleet:msg")) break;
                    String json = readStr(p);
                    if (json.contains("\"editorAllowed\"")) say("WELCOME editor=" + json.contains("\"editorAllowed\":true"));
                }
                case 32 -> { say("KICKED " + printable(p.readAllBytes())); System.exit(0); }
                case 45 -> send(28, p.readAllBytes());
                case 62 -> send(45, p.readAllBytes());
                case 73 -> {
                    // id, position, (velocity: not confirmed), angles; the join teleport is absolute
                    int teleport = readVar(p);
                    byte[] t = p.readAllBytes();
                    send(0, cat(var(teleport), Arrays.copyOfRange(t, 0, 24), Arrays.copyOfRange(t, 48, 56)));
                    if (!hello) {
                        hello = true;
                        send(44);
                        send(22, cat(str("minecraft:register"), "manhattan_fleet:msg".getBytes(StandardCharsets.US_ASCII)));
                        send(22, cat(str("manhattan_fleet:msg"), str("{\"v\":" + FleetWire.PROTOCOL_VERSION
                                + ",\"type\":\"hello\",\"body\":{\"mode\":\"WORKER\",\"tags\":[],\"release\":\"" + FleetWire.RELEASE
                                + "\",\"policy\":\"" + FleetWire.POLICY + "\",\"schema\":\"" + FleetWire.SCHEMA + "\"}}")));
                    }
                }
                default -> { }
            }
        }
    }

    private static byte[] derive(byte[] shared, byte[] salt, String info, int length) throws GeneralSecurityException {
        return KDF.getInstance("HKDF-SHA256").deriveData(HKDFParameterSpec.ofExtract().addIKM(shared).addSalt(salt)
                .thenExpand(info.getBytes(StandardCharsets.UTF_8), length));
    }

    private static Cipher cfb(int mode, byte[] key, byte[] iv) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/CFB8/NoPadding");
        c.init(mode, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return c;
    }

    private static DataInputStream recv() throws IOException {
        DataInputStream d = new DataInputStream(in);
        byte[] raw = new byte[readVar(d)];
        d.readFully(raw);
        DataInputStream p = new DataInputStream(new ByteArrayInputStream(raw));
        if (compression < 0) return p;
        int n = readVar(p);
        return n == 0 ? p : new DataInputStream(new InflaterInputStream(p));
    }

    private static void send(int id, byte[]... body) throws IOException {
        byte[] data = cat(var(id), cat(body));
        if (compression >= 0) {
            if (data.length < compression) data = cat(var(0), data);
            else {
                ByteArrayOutputStream z = new ByteArrayOutputStream();
                try (DeflaterOutputStream d = new DeflaterOutputStream(z)) { d.write(data); }
                data = cat(var(data.length), z.toByteArray());
            }
        }
        out.write(cat(var(data.length), data));
        out.flush();
    }

    private static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (byte[] p : parts) b.writeBytes(p);
        return b.toByteArray();
    }

    private static byte[] var(int v) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        while ((v & ~0x7f) != 0) { b.write(v & 0x7f | 0x80); v >>>= 7; }
        b.write(v);
        return b.toByteArray();
    }

    private static byte[] str(String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        return cat(var(b.length), b);
    }

    private static int readVar(DataInputStream d) throws IOException {
        int v = 0;
        for (int shift = 0; shift < 35; shift += 7) {
            int b = d.readUnsignedByte();
            v |= (b & 0x7f) << shift;
            if ((b & 0x80) == 0) return v;
        }
        throw new IOException("varint");
    }

    private static byte[] readBytes(DataInputStream d) throws IOException {
        byte[] b = new byte[readVar(d)];
        d.readFully(b);
        return b;
    }

    private static String readStr(DataInputStream d) throws IOException {
        return new String(readBytes(d), StandardCharsets.UTF_8);
    }

    private static String printable(byte[] b) {
        return new String(b, StandardCharsets.UTF_8).replaceAll("[^\\x20-\\x7e]", "");
    }

    private static void say(String s) {
        System.out.println(s);
        System.out.flush();
    }
}
