package dev.manhattan.jobs;

import java.util.*;
import dev.manhattan.fleet.wire.FleetWire;
import dev.manhattan.jobs.Work.*;

public final class WorkTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }
    public static void main(String[] args) {
        check(FleetWire.matches(FleetWire.RELEASE, FleetWire.POLICY, FleetWire.SCHEMA));
        check(!FleetWire.matches("2.37.4", FleetWire.POLICY, FleetWire.SCHEMA));
        check(!FleetWire.matches(FleetWire.RELEASE, "", FleetWire.SCHEMA));
        check(!FleetWire.isCompatible(4));
        World w = new World("base","overworld");
        Box area = new Box(-17,-8,-2,32,12,16);
        Box hole = new Box(-1,0,0,1,1,1);
        var plan = Work.plan(List.of(area,area),List.of(hole),4,4);
        check(plan.size() == 4);
        Set<Tile> seen = new HashSet<>();
        long volume = 0;
        for (var phase : plan) for (var chunk : phase.chunks()) {
            check(seen.add(chunk.position()));
            for (Box b : chunk.pieces()) {
                check(!b.covers(0,0,0));
                volume += (b.east()-b.x()+1L)*(b.top()-b.y()+1)*(b.south()-b.z()+1);
            }
        }
        check(volume == 50*21*19-12);
        check(Work.plan(List.of(hole),List.of(),1,1).getFirst().overlaps(plan.get(2)));
        var zone = new Protection.Zone("phase","end",List.of(hole));
        var locks = Protection.empty().update(0,zone,true);
        check(locks.locked("end",0,0) && !locks.locked("overworld",0,0));
        check(!locks.update(1,zone,false).locked("end",0,0));
        try {
            locks.update(0,zone,false);
            throw new AssertionError("A stale unlock was accepted");
        } catch (IllegalStateException expected) {}
        UUID id = UUID.randomUUID();
        Assignment a = new Assignment(w,id,3,100,Set.of(Action.BREAK),List.of(area),List.of(hole));
        check(a.permits(w,id,3,99,Action.BREAK,0,-8,0,List.of()));
        check(!a.permits(w,id,3,99,Action.BREAK,0,-9,0,List.of()));
        check(!a.permits(w,id,3,99,Action.PLACE,0,-8,0,List.of()));
        check(!a.permits(w,id,3,99,Action.BREAK,0,0,0,List.of()));
        check(!a.permits(w,id,3,99,Action.BREAK,0,-8,0,List.of(new Lock(w,hole))));
        check(!a.permits(w,id,4,99,Action.BREAK,0,-8,0,List.of()));
        check(!a.permits(w,id,3,100,Action.BREAK,0,-8,0,List.of()));
        check(!a.permits(new World("base","end"),id,3,99,Action.BREAK,0,-8,0,List.of()));
    }
}
