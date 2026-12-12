package dev.manhattan;

import java.io.*;
import java.util.concurrent.TimeUnit;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipInputStream;
import java.security.*;
import java.util.HexFormat;

/** A disposable JVM provides separate heap and wall clock limits for explicitly trusted code. */
public final class ScriptCompiler {
    private ScriptCompiler() {}
    public static String digest(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
    public static String compile(String source, String trustedHash) throws IOException, InterruptedException {
        if (!digest(source).equals(trustedHash)) throw new SecurityException("Trust this exact script first");
        if (source.getBytes(StandardCharsets.UTF_8).length>65536) throw new IOException("Limit: 64 KiB");
        Path dir = Files.createTempDirectory("manhattan-js-");
        try {
            var stream = ScriptCompiler.class.getResourceAsStream("/manhattan-js.zip");
            if (stream == null) throw new IOException("JavaScript engine unavailable");
            try (var zip = new ZipInputStream(stream)) {
                for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                    if (!entry.getName().matches("[a-zA-Z0-9._+-]+[.]jar")) throw new IOException("Unexpected engine entry");
                    Files.copy(zip,dir.resolve(entry.getName()));
                }
            }
            boolean windows = File.separatorChar == 92;
            String java = Path.of(System.getProperty("java.home"),"bin",windows?"java.exe":"java").toString();
            Path input = Files.writeString(dir.resolve("job.js"),source);
            Path output = dir.resolve("result.txt"), errors = dir.resolve("errors.txt");
            var builder = new ProcessBuilder(java,"-Xmx128m","-XX:MaxDirectMemorySize=16m",
                    "-XX:ActiveProcessorCount=2","-cp",dir.toString()+File.separator+"*","dev.manhattan.js.Engine")
                    .directory(dir.toFile()).redirectInput(input.toFile()).redirectError(errors.toFile())
                    .redirectOutput(output.toFile());
            for (String key : new String[]{"JAVA_TOOL_OPTIONS","JDK_JAVA_OPTIONS","_JAVA_OPTIONS"})
                builder.environment().remove(key);
            Process process = builder.start();
            try {
                if (!process.waitFor(12,TimeUnit.SECONDS)) throw new IOException("JavaScript exceeded 12 seconds");
                String result = Files.readString(output);
                if (process.exitValue()!=0) {
                    String error = Files.readString(errors);
                    throw new IOException(error.substring(Math.max(0,error.length()-1024)));
                }
                return result;
            } finally {
                if (process.isAlive()) process.destroyForcibly().waitFor();
            }
        } finally {
            try (var files = Files.list(dir)) {
                for (Path file : files.toList()) Files.deleteIfExists(file);
            }
            Files.deleteIfExists(dir);
        }
    }
}
