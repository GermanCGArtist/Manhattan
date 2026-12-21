use eframe::egui::{self, Color32, RichText};
use manhattan_core::{
    fleet::submit_job_msg,
    project::{split_box_sections, SectionSpec},
    work::Box3,
};
use serde_json::{json, Value};

const TASK_KINDS: &[&str] = &[
    "CLEAR_AREA",
    "CLEAR_TREES",
    "FILL_WATER",
    "MINE",
    "FLOOD",
    "DRAIN",
    "SCHEM_BUILD",
    "DUMP",
    "RESTOCK",
    "SCRIPT",
];

struct Studio {
    name: String,
    kind: String,
    block: String,
    inline_script: String,
    corners: [[i32; 3]; 2],
    size: i32,
    workers: u32,
    sleep_enabled: bool,
    return_tools: bool,
    auto_armor: bool,
    pickup_drops: bool,
    use_harlem_roads: bool,
    status: String,
}
impl Default for Studio {
    fn default() -> Self {
        Self {
            name: "Deming excavation".into(),
            kind: "CLEAR_AREA".into(),
            block: "dirt".into(),
            inline_script: String::new(),
            corners: [[0, 64, 0], [47, 66, 47]],
            size: 16,
            workers: 4,
            sleep_enabled: true,
            return_tools: true,
            auto_armor: true,
            pickup_drops: true,
            use_harlem_roads: true,
            status: String::new(),
        }
    }
}
impl Studio {
    fn bounds(&self) -> [i32; 6] {
        let [a, b] = self.corners;
        std::array::from_fn(|i| {
            if i < 3 {
                a[i].min(b[i])
            } else {
                a[i - 3].max(b[i - 3])
            }
        })
    }
    fn sections(&self) -> Result<Vec<SectionSpec>, String> {
        let box3 = Box3::from_bounds(self.bounds());
        split_box_sections("clear", box3, self.size, Some(4096)).map_err(|e| e.to_string())
    }
    fn project(&self) -> Value {
        let mut task = json!({
            "id": "clear",
            "kind": self.kind,
            "enabled": true,
            "label": format!("{} job", self.kind),
            "areaName": "excavation"
        });
        if !self.block.trim().is_empty() && matches!(self.kind.as_str(), "FILL_WATER" | "FLOOD" | "DRAIN") {
            task["block"] = json!(self.block.trim());
        }
        if !self.inline_script.trim().is_empty() && self.kind == "SCRIPT" {
            task["inlineScript"] = json!(self.inline_script);
        }
        json!({
            "version": 1,
            "id": uuid::Uuid::new_v4().to_string(),
            "name": self.name.trim(),
            "world": "manhattan-benchmark",
            "chunkSize": self.size,
            "chunkSizeY": 0,
            "places": {"areas": {"excavation": [self.bounds()]}},
            "tasks": [task],
            "survival": {
                "sleepEnabled": self.sleep_enabled,
                "returnTools": self.return_tools,
                "autoArmor": self.auto_armor,
                "pickupDrops": self.pickup_drops,
                "useHarlemRoads": self.use_harlem_roads
            }
        })
    }
    fn export(&mut self, sections: &[SectionSpec], fleet: bool) {
        let p = self.project();
        let value = if fleet {
            submit_job_msg(&p, "minecraft:overworld", self.workers, sections)
        } else {
            p
        };
        let filename = if fleet {
            "excavation.fleet.json"
        } else {
            "excavation.json"
        };
        if let Some(path) = rfd::FileDialog::new().set_file_name(filename).save_file() {
            self.status = match std::fs::write(&path, serde_json::to_vec_pretty(&value).unwrap()) {
                Ok(()) => format!("Saved {}", path.display()),
                Err(e) => format!("Save failed — {e}"),
            };
        }
    }
}
impl eframe::App for Studio {
    fn update(&mut self, ctx: &egui::Context, _: &mut eframe::Frame) {
        egui::CentralPanel::default().show(ctx, |ui| {
            ui.spacing_mut().item_spacing = egui::vec2(12., 10.);
            ui.add_space(12.);
            ui.horizontal(|ui| {
                ui.heading("Manhattan Studio");
                ui.colored_label(Color32::LIGHT_BLUE, "OFFLINE   /   DEMING");
            });
            ui.separator();
            ui.heading("New excavation");
            ui.label("Project name");
            ui.text_edit_singleline(&mut self.name);
            ui.horizontal(|ui| {
                ui.label("Task kind");
                egui::ComboBox::from_id_salt("task_kind")
                    .selected_text(&self.kind)
                    .show_ui(ui, |ui| {
                        for k in TASK_KINDS {
                            ui.selectable_value(&mut self.kind, (*k).to_string(), *k);
                        }
                    });
                if matches!(self.kind.as_str(), "FILL_WATER" | "FLOOD" | "DRAIN") {
                    ui.label("Block");
                    ui.add(egui::TextEdit::singleline(&mut self.block).desired_width(120.));
                }
            });
            if self.kind == "SCRIPT" {
                ui.label("Inline Midtown script");
                ui.add(
                    egui::TextEdit::multiline(&mut self.inline_script)
                        .desired_rows(3)
                        .code_editor(),
                );
            }
            ui.horizontal_wrapped(|ui| {
                ui.checkbox(&mut self.sleep_enabled, "Sleep at night");
                ui.checkbox(&mut self.return_tools, "Return worn tools");
                ui.checkbox(&mut self.auto_armor, "Auto armor");
                ui.checkbox(&mut self.pickup_drops, "Pick up drops");
                ui.checkbox(&mut self.use_harlem_roads, "Use Harlem roads");
            });
            egui::Grid::new("coordinates").show(ui, |ui| {
                for h in ["Inclusive corners", "X", "Y", "Z"] {
                    ui.strong(h);
                }
                ui.end_row();
                for (row, corner) in self.corners.iter_mut().enumerate() {
                    ui.label(if row == 0 { "From" } else { "To" });
                    for (i, c) in corner.iter_mut().enumerate() {
                        let range = if i == 1 {
                            -64..=319
                        } else {
                            -29999984..=29999984
                        };
                        ui.add(egui::DragValue::new(c).range(range));
                    }
                    ui.end_row();
                }
            });
            ui.horizontal(|ui| {
                ui.label("Grid size");
                ui.add(
                    egui::DragValue::new(&mut self.size)
                        .range(8..=128)
                        .suffix(" blocks"),
                );
                ui.label("Worker limit");
                ui.add(egui::DragValue::new(&mut self.workers).range(1..=64));
            });
            ui.separator();
            let [x, y, z, a, b, c] = self.bounds();
            let volume = i64::from(a - x + 1) * i64::from(b - y + 1) * i64::from(c - z + 1);
            match self.sections() {
                Err(e) => {
                    ui.colored_label(Color32::LIGHT_RED, e);
                }
                Ok(sections) => {
                    ui.label(
                        RichText::new(format!(
                            "{volume} blocks     /     {} sections",
                            sections.len()
                        ))
                        .size(20.)
                        .color(Color32::LIGHT_GREEN),
                    );
                    ui.label("Overworld   ·   Automatic worker pool   ·   Clear area");
                    egui::ScrollArea::vertical()
                        .max_height(130.)
                        .show(ui, |ui| {
                            for section in &sections {
                                ui.monospace(format!(
                                    "{:<26} center  {}, {}",
                                    section.chunk_key, section.center_x, section.center_z
                                ));
                            }
                        });
                    ui.add_enabled_ui(!self.name.trim().is_empty(), |ui| {
                        ui.horizontal(|ui| {
                            if ui.button("Save project JSON").clicked() {
                                self.export(&sections, false)
                            }
                            if ui.button("Export Fleet request").clicked() {
                                self.export(&sections, true)
                            }
                        });
                    });
                }
            }
            ui.label("Exports are local files. No job is sent to a server.");
            ui.label(&self.status);
        });
    }
}
fn main() -> eframe::Result {
    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default().with_inner_size([630., 600.]),
        ..Default::default()
    };
    eframe::run_native(
        "Manhattan Studio",
        options,
        Box::new(|_| Ok(Box::new(Studio::default()))),
    )
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn benchmark() {
        let s = Studio::default();
        let v = s.sections().unwrap();
        assert_eq!(v.len(), 9);
        assert_eq!(v[8].chunk_key, "clear/32,32");
        assert_eq!(
            s.project()["places"]["areas"]["excavation"][0],
            json!([0, 64, 0, 47, 66, 47])
        );
    }
    #[test]
    fn reversed_negative_partial() {
        let mut s = Studio::default();
        s.corners = [[0, 69, 0], [-16, 64, -1]];
        let v = s.sections().unwrap();
        assert_eq!(v.len(), 2);
        assert_eq!(v[0].center_x, -9);
        assert_eq!(v[1].center_z, -1);
    }
}
