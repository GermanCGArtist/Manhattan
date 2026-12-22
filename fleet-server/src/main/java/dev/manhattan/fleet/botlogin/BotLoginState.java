package dev.manhattan.fleet.botlogin;

/** What the login handler of one connection remembers about a Fleet bot (added to it by a mixin). */
public interface BotLoginState {
    /** The registered bot name this connection asked for, or null for everyone else. */
    String fleet$botName();

    byte[] fleet$sessionHash();

    byte[] fleet$nonce();

    void fleet$setNonce(byte[] nonce);

    void fleet$setProven();
}
