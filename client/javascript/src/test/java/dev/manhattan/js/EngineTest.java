package dev.manhattan.js;

public final class EngineTest {
    public static void main(String[] args) {
        String plan = Engine.compile("const j=manhattan.createJob('Test'); j.excavate({area:'A'});j.run()");
        if (!plan.contains("CLEAR_AREA") || !plan.contains("\"run\":true")) throw new AssertionError(plan);
        for (String code : new String[]{"Java.type('java.lang.Runtime')","load('file:///unavailable')",
                "while(true){let i=1;}","process.exit()","require('fs')"}) {
            try {
                Engine.compile("manhattan.createJob('Test');"+code);
                throw new AssertionError(code);
            } catch (org.graalvm.polyglot.PolyglotException expected) {}
        }
    }
}
