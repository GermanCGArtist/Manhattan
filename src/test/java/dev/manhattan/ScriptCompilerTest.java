package dev.manhattan;

public final class ScriptCompilerTest {
    public static void main(String[] args) throws Exception {
        String source = "const job = manhattan.createJob('Test'); job.mine({area:'pit'}); job.run();";
        String trusted = ScriptCompiler.digest(source);
        try {
            ScriptCompiler.compile(source+" ",trusted);
            throw new AssertionError("Trust survived source change");
        } catch (SecurityException expected) {}
        String json = ScriptCompiler.compile(source,trusted);
        if (!json.startsWith("{") || !json.contains("MINE")) throw new AssertionError(json);
    }
}
