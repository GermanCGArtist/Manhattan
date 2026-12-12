package dev.manhattan;

import imgui.ImDrawList;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.Heightmap;
import java.util.LinkedHashMap;
import java.util.Map;

/** Client-thread samples only. Never request a chunk from the server. */
final class Terrain {
    private record Sample(int color, long tick) {}
    private static final Map<Long,Sample> samples = new LinkedHashMap<>(4096,.75f,true) {
        protected boolean removeEldestEntry(Map.Entry<Long,Sample> e) { return size() > 65536; }
    };
    private static java.lang.ref.WeakReference<ClientLevel> last = new java.lang.ref.WeakReference<>(null);
    private static int slice;
    static void draw(ClientLevel level, ImDrawList dl, float ox, float oz, float w, float h,
                     double cx, double cz, float scale, int height) {
        if (level == null || scale <= 0) return;
        if (last.get() != level || slice != height) {
            samples.clear();
            last = new java.lang.ref.WeakReference<>(level);
            slice = height;
        }
        int step = Math.max(1, (int)Math.ceil(Math.max(w,h)/(100*scale)));
        int budget = 256;
        long tick = level.getGameTime();
        int left = (int)Math.floor((cx-w/(2*scale))/step)*step;
        int north = (int)Math.floor((cz-h/(2*scale))/step)*step;
        for (int i=0; i<=101 && i*step*scale<=w+step*scale; i++)
            for (int j=0; j<=101 && j*step*scale<=h+step*scale; j++) {
                int x = left+i*step, z = north+j*step;
                long key = ((long)x<<32) ^ (z & 0xffffffffL);
                Sample s = samples.get(key);
                if (budget>0 && (s == null || tick-s.tick > 100) && level.hasChunkAt(new BlockPos(x,0,z))) {
                    budget--;
                    int y = height == Integer.MAX_VALUE
                            ? level.getHeight(Heightmap.Types.WORLD_SURFACE,x,z)-1 : height;
                    BlockPos p = new BlockPos(x,y,z);
                    int rgb = level.getBlockState(p).getMapColor(level,p).col;
                    s = new Sample(0xcc000000 | (rgb&255)<<16 | (rgb&0xff00) | (rgb>>16&255),tick);
                    samples.put(key,s);
                }
                float px = ox+(float)(x-cx)*scale, pz = oz+(float)(z-cz)*scale;
                if (s != null) dl.addRectFilled(px,pz,px+step*scale+.1f,pz+step*scale+.1f,s.color);
                else dl.addLine(px,pz,px+step*scale,pz+step*scale,0x353c536a);
            }
    }
}
