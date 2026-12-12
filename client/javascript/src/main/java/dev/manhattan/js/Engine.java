package dev.manhattan.js;

import org.graalvm.polyglot.*;
import org.graalvm.polyglot.io.IOAccess;
import java.nio.charset.StandardCharsets;
import java.io.*;

/** Single invocation, no host objects. Only a string crosses the process boundary. */
public final class Engine {
    static String compile(String source) {
        try (Context ctx = Context.newBuilder("js")
                .allowHostAccess(HostAccess.NONE).allowHostClassLookup(n -> false)
                .allowCreateThread(false).allowCreateProcess(false).allowNativeAccess(false)
                .allowIO(IOAccess.NONE).allowEnvironmentAccess(EnvironmentAccess.NONE)
                .allowPolyglotAccess(PolyglotAccess.NONE).allowValueSharing(false)
                .option("engine.WarnInterpreterOnly","false")
                .resourceLimits(ResourceLimits.newBuilder().statementLimit(200000,null).build())
                .out(OutputStream.nullOutputStream()).err(OutputStream.nullOutputStream())
                .in(InputStream.nullInputStream()).build()) {
            ctx.eval("js", """
                const result = (() => {
                  let plan;
                  globalThis.manhattan = Object.freeze({
                    createJob(name) {
                      if (plan) throw Error("One folder per script");
                      plan = {name, operations:[], run:false};
                      const add = (kind,options) => {
                        if (plan.operations.length>=64) throw Error("Too many operations");
                        const id=plan.operations.length;
                        plan.operations.push({...options,kind});
                        return id;
                      };
                      return Object.freeze({
                        useBase: name => plan.base=name,
                        excavate: o=>add("CLEAR_AREA",o), mine: o=>add("MINE",o),
                        trees: o=>add("CLEAR_TREES",o), build: o=>add("SCHEM_BUILD",o),
                        flood: o=>add("FLOOD",o), drain: o=>add("DRAIN",o),
                        run: ()=>plan.run=true
                      });
                    }
                  });
                  return ()=>JSON.stringify(plan);
                })();
                """);
            ctx.eval(Source.newBuilder("js",source,"job.js").buildLiteral());
            String result = ctx.eval("js","result()").asString();
            if (result == null || result.length()>65536) throw new IllegalArgumentException("Invalid job output");
            return result;
        }
    }
    public static void main(String[] args) throws IOException {
        try {
            byte[] data = System.in.readNBytes(65537);
            if (data.length>65536) throw new IllegalArgumentException("Script exceeds 64 KiB");
            System.out.write(compile(new String(data,StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            System.err.println(e.getMessage());
            System.exit(1);
        }
    }
}
