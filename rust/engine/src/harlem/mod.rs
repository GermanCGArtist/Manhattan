//! Harlem's roads in the Engine: the road database, the router and the copy every bot of this process shares.
//!
//! `model` and `router` are ports of Java's `dev.harlem.model.RoadDb` and `dev.harlem.route.HarlemRouter`. Both sides must
//! plan the same trips: `testdata/roads.json` (written by Java's `RoadGolden`) is read by the tests of both.
pub mod model;
pub mod router;
pub mod shared;

#[cfg(test)]
mod tests;
