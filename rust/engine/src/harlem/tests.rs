//! The trips of `testdata/roads.json`, which Java's `RoadGolden` writes and checks as well.
use super::model::*;
use super::router::*;
use serde_json::Value;
use std::sync::Arc;

fn text(r: &Ride) -> String {
    let mut s = format!("R {} {}", r.name, r.points[0].text());
    for (i, p) in r.pieces.iter().enumerate() {
        s += &format!(" [{}#{} {}x{}", p.carriageway, p.segment, p.width, p.headroom);
        for (on, c) in [(p.flags.allow_break, 'b'), (p.flags.allow_fighting, 'f'), (p.exit_here, 'e'), (p.closed_off, 'c')] {
            if on {
                s.push(c);
            }
        }
        s += &format!("] {}", r.points[i + 1].text());
    }
    s
}

fn at(v: &Value) -> P {
    let n = |i: usize| v[i].as_i64().unwrap() as i32;
    P::new(n(0), n(1), n(2))
}

#[test]
fn plans_what_the_client_plans() {
    let cases: Value = serde_json::from_str(include_str!("../../testdata/roads.json")).unwrap();
    let mut db = RoadDb::default();
    let (mut trips, mut wrong) = (0, Vec::new());
    let mut rides: Vec<Arc<Ride>> = Vec::new();
    for (n, c) in cases.as_array().unwrap().iter().enumerate() {
        db = if c["db"].is_object() { RoadDb::from_json(&c["db"]).unwrap() } else { db.merged(&c["delta"]).unwrap() };
        let router = Router::new(Arc::new(db.clone()));
        if let Some(want) = c["open"].as_str() {
            let open: String = rides.iter().map(|r| if router.still_open(r, 0) { '1' } else { '0' }).collect();
            assert_eq!(open, want, "network {n}: the rides of before that can go on");
        }
        rides.clear();
        for t in c["trips"].as_array().unwrap() {
            let no = t["no"].as_str().unwrap();
            let s = Settings {
                mode: match t["mode"].as_str().unwrap() {
                    "always" => Mode::Always,
                    "never" => Mode::Never,
                    _ => Mode::Auto,
                },
                autobahn: !no.contains('A'),
                strasse: !no.contains('S'),
                dimension: t["dim"].as_str().unwrap().into(),
                ..Settings::default()
            };
            let (from, to) = (at(&t["from"]), at(&t["to"]));
            let plan = router.route(from, to, &s);
            rides.extend(plan.legs.iter().filter_map(|l| if let Leg::Ride(r) = l { Some(r.clone()) } else { None }));
            let legs: String = plan.legs.iter().map(|l| match l {
                Leg::Walk(p) => format!("W {}; ", p.text()),
                Leg::Ride(r) => text(r) + "; ",
                Leg::Goal => "G".into(),
            }).collect();
            let mut off = String::new();
            if let Some(st) = router.closed_at(from, &s.dimension) {
                off += if router.beside_on_road(&st, to) { "beside; " } else { "on; " };
                for e in router.escapes(&st) {
                    off += &format!("{}{}; ", if e.with_traffic { '+' } else { '-' }, text(&e.ride));
                }
            }
            let cost = if plan.use_road { plan.road_cost } else { -1.0 };
            trips += 1;
            if legs != t["plan"] || off != t["off"] || (cost - t["cost"].as_f64().unwrap()).abs() > 1e-6 {
                wrong.push(format!("network {n}: {t}\n  here {cost} {legs}\n  off {off}\n  {}", plan.reason));
            }
        }
    }
    assert!(trips > 500);
    assert!(wrong.is_empty(), "{} of {trips} trips differ:\n{}", wrong.len(), wrong[..wrong.len().min(3)].join("\n"));
}
