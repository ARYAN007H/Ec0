use ec0_engine::ContinuityHub;
use ec0_protocol::{generate_qr_matrix, CallState, CaptureKind};
use egui::{Color32, CornerRadius, Frame, Margin, RichText, Stroke, Vec2};
use std::sync::Arc;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum NavTab { Home, Sync, Share, Transfers, Files, Settings }

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum StudioTheme { ObsidianDark, CrispWhite }

pub struct Ec0AppUi {
    pub hub: Arc<ContinuityHub>,
    pub active_tab: NavTab,
    pub theme: StudioTheme,
    pub is_android: bool,
    pub clipboard_draft: String,
    pub handoff_url_draft: String,
    pub command_query: String,
    qr_cache: Option<(String, Vec<Vec<bool>>)>,
}

impl Ec0AppUi {
    pub fn new(hub: Arc<ContinuityHub>, is_android: bool) -> Self {
        Self {
            hub,
            active_tab: NavTab::Home,
            theme: StudioTheme::ObsidianDark,
            is_android,
            clipboard_draft: String::new(),
            handoff_url_draft: String::new(),
            command_query: String::new(),
            qr_cache: None,
        }
    }

    pub fn render(&mut self, ctx: &egui::Context) {
        self.apply_theme(ctx);
        if ctx.input(|i| i.modifiers.command && i.key_pressed(egui::Key::K)) {
            let cur = self.hub.is_command_palette_open();
            self.hub.set_command_palette_open(!cur);
        }

        let snap = self.hub.snapshot();
        let (bg_panel, bg_card, border, text_primary, text_muted, accent) = self.palette();

        egui::TopBottomPanel::top("ec0_top")
            .frame(Frame::NONE.fill(bg_panel).inner_margin(Margin::symmetric(16, 12)).stroke(Stroke::new(1.0, border)))
            .show(ctx, |ui| {
                ui.horizontal(|ui| {
                    ui.label(RichText::new("ec0").size(18.0).strong().color(text_primary));
                    ui.label(RichText::new("PURE RUST").size(10.0).strong().color(accent));
                    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                        let theme_lbl = if self.theme == StudioTheme::ObsidianDark { "Light" } else { "Dark" };
                        if ui.button(theme_lbl).clicked() {
                            self.theme = if self.theme == StudioTheme::ObsidianDark {
                                StudioTheme::CrispWhite
                            } else {
                                StudioTheme::ObsidianDark
                            };
                        }
                        if ui.button("Ctrl+K").clicked() {
                            self.hub.set_command_palette_open(true);
                        }
                        let dot_color = if snap.peer_connected { accent } else { Color32::GRAY };
                        ui.label(
                            RichText::new(format!(
                                "● {} · {}%{}",
                                snap.peer_alias,
                                snap.peer_battery_pct,
                                if snap.peer_charging { " +" } else { "" }
                            ))
                            .size(12.0)
                            .color(dot_color),
                        );
                    });
                });
            });

        if self.is_android {
            egui::TopBottomPanel::bottom("ec0_mobile_nav")
                .frame(Frame::NONE.fill(bg_panel).inner_margin(Margin::symmetric(8, 8)).stroke(Stroke::new(1.0, border)))
                .show(ctx, |ui| {
                    ui.horizontal_wrapped(|ui| {
                        self.nav_button(ui, NavTab::Home, "Home");
                        self.nav_button(ui, NavTab::Sync, "Sync");
                        self.nav_button(ui, NavTab::Share, "Share");
                        self.nav_button(ui, NavTab::Transfers, "Queue");
                        self.nav_button(ui, NavTab::Files, "Files");
                        self.nav_button(ui, NavTab::Settings, "Setup");
                    });
                });
        } else {
            egui::SidePanel::left("ec0_desktop_rail")
                .exact_width(168.0)
                .frame(Frame::NONE.fill(bg_panel).inner_margin(Margin::symmetric(12, 14)).stroke(Stroke::new(1.0, border)))
                .show(ctx, |ui| {
                    ui.spacing_mut().item_spacing.y = 6.0;
                    self.nav_button(ui, NavTab::Home, "Overview");
                    self.nav_button(ui, NavTab::Sync, "Clipboard & Sync");
                    self.nav_button(ui, NavTab::Share, "Capture & Mirror");
                    self.nav_button(ui, NavTab::Transfers, "Transfers");
                    self.nav_button(ui, NavTab::Files, "Phone Files");
                    self.nav_button(ui, NavTab::Settings, "Security & OS");
                    ui.add_space(16.0);
                    ui.separator();
                    ui.add_space(6.0);
                    ui.label(RichText::new("PQ SECURITY").size(10.0).color(text_muted));
                    ui.label(RichText::new("ML-KEM-768 + X25519").size(11.0).color(accent));
                    ui.label(RichText::new(format!("Ratchet epoch #{}", snap.pq_ratchet_epoch)).size(11.0).color(text_muted));
                });
        }

        egui::CentralPanel::default()
            .frame(Frame::NONE.fill(bg_panel).inner_margin(Margin::same(18)))
            .show(ctx, |ui| {
                egui::ScrollArea::vertical().show(ui, |ui| {
                    if let Some(otp) = &snap.latest_otp {
                        studio_card(ui, bg_card, accent, |ui| {
                            ui.horizontal(|ui| {
                                ui.label(RichText::new(format!("2FA CODE: {}", otp.code)).size(15.0).strong().color(accent));
                                if ui.button("Auto-Type").clicked() || ui.button("Dismiss").clicked() {
                                    self.hub.dismiss_otp();
                                }
                            });
                        });
                        ui.add_space(10.0);
                    }
                    if let Some(call) = &snap.active_call {
                        studio_card(ui, bg_card, accent, |ui| {
                            ui.horizontal(|ui| {
                                let state_txt = match call.state {
                                    CallState::Ringing => "Incoming Call",
                                    CallState::Active => "Active Call · PipeWire Audio",
                                    _ => "Call",
                                };
                                ui.label(RichText::new(format!("{state_txt} — {}", call.caller)).strong().color(text_primary));
                                if call.state == CallState::Ringing && ui.button("Answer on PC").clicked() {
                                    self.hub.answer_or_end_call(true);
                                }
                                if ui.button("End").clicked() {
                                    self.hub.answer_or_end_call(false);
                                }
                            });
                        });
                        ui.add_space(10.0);
                    }

                    match self.active_tab {
                        NavTab::Home => self.render_home(ui, &snap, bg_card, border, text_primary, text_muted, accent),
                        NavTab::Sync => self.render_sync(ui, &snap, bg_card, border, text_primary, text_muted, accent),
                        NavTab::Share => self.render_share(ui, &snap, bg_card, border, text_primary, text_muted),
                        NavTab::Transfers => self.render_transfers(ui, &snap, bg_card, border, text_primary, text_muted, accent),
                        NavTab::Files => self.render_files(ui, &snap, bg_card, border, text_primary, text_muted, accent),
                        NavTab::Settings => self.render_settings(ui, &snap, bg_card, border, text_primary, text_muted, accent),
                    }

                    if let Some(toast) = &snap.last_toast {
                        ui.add_space(12.0);
                        ui.label(RichText::new(format!("Status: {toast}")).size(12.0).color(text_muted));
                    }
                });
            });

        if self.hub.is_command_palette_open() {
            egui::Window::new("Quick Command Palette")
                .collapsible(false)
                .resizable(false)
                .anchor(egui::Align2::CENTER_TOP, Vec2::new(0.0, 64.0))
                .show(ctx, |ui| {
                    ui.set_min_width(340.0);
                    ui.text_edit_singleline(&mut self.command_query);
                    ui.add_space(8.0);
                    if ui.button("Toggle Focus / Do Not Disturb").clicked() {
                        self.hub.toggle_focus_mode();
                        self.hub.set_command_palette_open(false);
                    }
                    if ui.button("Mount / Unmount Phone Storage (~/Ec0-Phone)").clicked() {
                        self.hub.toggle_webdav_mount();
                        self.hub.set_command_palette_open(false);
                    }
                    if ui.button("Start Continuity Camera (v4l2loopback)").clicked() {
                        self.hub.trigger_capture(CaptureKind::CameraWebcam);
                        self.hub.set_command_palette_open(false);
                    }
                    if ui.button("Launch Zero-ADB Screen Mirror").clicked() {
                        self.hub.trigger_capture(CaptureKind::ScreenMirrorZeroAdb);
                        self.hub.set_command_palette_open(false);
                    }
                    if ui.button("Simulate Incoming Call HUD").clicked() {
                        self.hub.simulate_incoming_call("Maya Chen");
                        self.hub.set_command_palette_open(false);
                    }
                    if ui.button("Close").clicked() {
                        self.hub.set_command_palette_open(false);
                    }
                });
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn render_home(&mut self, ui: &mut egui::Ui, snap: &ec0_engine::HubSnapshot, bg_card: Color32, border: Color32, text_primary: Color32, text_muted: Color32, accent: Color32) {
        studio_card(ui, bg_card, border, |ui| {
            ui.label(RichText::new(&snap.peer_alias).size(22.0).strong().color(text_primary));
            ui.label(RichText::new(format!("Connected via {:?} · {} · Battery {}%", snap.transport, snap.pq_cipher_suite, snap.peer_battery_pct)).size(12.5).color(text_muted));
            ui.add_space(10.0);
            ui.horizontal_wrapped(|ui| {
                if ui.button(if snap.focus_mode { "Focus: ON" } else { "Focus: OFF" }).clicked() { self.hub.toggle_focus_mode(); }
                if ui.button(if snap.universal_control_active { "Universal Control: ACTIVE" } else { "Enable Universal Control" }).clicked() { self.hub.toggle_universal_control(); }
                if ui.button("Screen Mirror").clicked() { self.hub.trigger_capture(CaptureKind::ScreenMirrorZeroAdb); }
                if ui.button("Continuity Camera").clicked() { self.hub.trigger_capture(CaptureKind::CameraWebcam); }
                if ui.button(if snap.webdav_mount_url.is_some() { "Unmount ~/Phone" } else { "Mount ~/Phone" }).clicked() { self.hub.toggle_webdav_mount(); }
            });
        });
        ui.add_space(12.0);
        if let Some(ho) = &snap.active_handoff {
            studio_card(ui, bg_card, border, |ui| {
                ui.label(RichText::new("HANDOFF READY").size(10.5).strong().color(accent));
                ui.label(RichText::new(&ho.title).size(14.0).strong().color(text_primary));
                ui.label(RichText::new(&ho.url).size(12.0).color(text_muted));
            });
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn render_sync(&mut self, ui: &mut egui::Ui, snap: &ec0_engine::HubSnapshot, bg_card: Color32, border: Color32, text_primary: Color32, text_muted: Color32, accent: Color32) {
        studio_card(ui, bg_card, border, |ui| {
            ui.label(RichText::new("Universal Clipboard & 2FA OTP Sniffer").size(16.0).strong().color(text_primary));
            ui.add_space(6.0);
            ui.horizontal(|ui| {
                ui.text_edit_singleline(&mut self.clipboard_draft);
                if ui.button("Sync Now").clicked() && !self.clipboard_draft.trim().is_empty() {
                    let txt = std::mem::take(&mut self.clipboard_draft);
                    self.hub.push_clipboard_text(txt, &snap.local_alias);
                }
                if ui.button("Undo").clicked() { self.hub.undo_clipboard(); }
            });
            ui.add_space(8.0);
            for item in &snap.clipboard_items {
                ui.horizontal(|ui| {
                    let badge = if item.sensitive { "[SENSITIVE] " } else { "" };
                    ui.label(RichText::new(format!("{badge}{}", item.text)).color(text_primary));
                    ui.label(RichText::new(format!("· {}", item.source_device)).size(11.0).color(text_muted));
                });
            }
        });
        ui.add_space(12.0);
        studio_card(ui, bg_card, border, |ui| {
            ui.label(RichText::new("Browser & Video Handoff").size(15.0).strong().color(text_primary));
            ui.horizontal(|ui| {
                ui.text_edit_singleline(&mut self.handoff_url_draft);
                if ui.button("Push Tab").clicked() && !self.handoff_url_draft.trim().is_empty() {
                    let u = std::mem::take(&mut self.handoff_url_draft);
                    self.hub.set_handoff_url(u, "Handoff Tab");
                }
            });
        });
        ui.add_space(12.0);
        studio_card(ui, bg_card, border, |ui| {
            ui.label(RichText::new("Relayed Notifications").size(15.0).strong().color(text_primary));
            for n in &snap.notifications {
                ui.label(RichText::new(format!("{} · {}", n.app_name, n.title)).strong().color(accent));
                ui.label(RichText::new(&n.body).color(text_muted));
            }
        });
    }

    fn render_share(&mut self, ui: &mut egui::Ui, snap: &ec0_engine::HubSnapshot, bg_card: Color32, border: Color32, text_primary: Color32, text_muted: Color32) {
        studio_card(ui, bg_card, border, |ui| {
            ui.label(RichText::new("Continuity Capture, Mirror & Direct Share").size(16.0).strong().color(text_primary));
            ui.label(RichText::new("Encrypted TCP bulk plane + LocalSend v2 + KDE Connect LAN compatibility").size(12.0).color(text_muted));
            ui.add_space(10.0);
            ui.horizontal_wrapped(|ui| {
                if ui.button("Take Photo").clicked() { self.hub.trigger_capture(CaptureKind::Photo); }
                if ui.button("Scan Document").clicked() { self.hub.trigger_capture(CaptureKind::DocumentScan); }
                if ui.button("Insert Sketch").clicked() { self.hub.trigger_capture(CaptureKind::Sketch); }
                if ui.button(if snap.camera_webcam_active { "Stop Webcam" } else { "Start Webcam" }).clicked() { self.hub.trigger_capture(CaptureKind::CameraWebcam); }
                if ui.button("Send Sample 16 MB Asset").clicked() { self.hub.enqueue_file_transfer("design-export.zip", 16 * 1024 * 1024); }
            });
        });
    }

    #[allow(clippy::too_many_arguments)]
    fn render_transfers(&mut self, ui: &mut egui::Ui, snap: &ec0_engine::HubSnapshot, bg_card: Color32, border: Color32, text_primary: Color32, text_muted: Color32, accent: Color32) {
        studio_card(ui, bg_card, border, |ui| {
            ui.label(RichText::new("Resumable SHA-256 Verified Transfers").size(16.0).strong().color(text_primary));
            ui.add_space(8.0);
            for tx in &snap.transfers {
                ui.horizontal(|ui| {
                    ui.label(RichText::new(&tx.file_name).strong().color(text_primary));
                    ui.label(
                        RichText::new(format!("{:.1} MB · {:.1} MB/s · {:?}", tx.size_bytes as f64 / (1024.0 * 1024.0), tx.mbps, tx.state))
                            .size(12.0)
                            .color(if tx.sha256_verified { accent } else { text_muted }),
                    );
                });
            }
        });
    }

    #[allow(clippy::too_many_arguments)]
    fn render_files(&mut self, ui: &mut egui::Ui, snap: &ec0_engine::HubSnapshot, bg_card: Color32, border: Color32, text_primary: Color32, text_muted: Color32, accent: Color32) {
        studio_card(ui, bg_card, border, |ui| {
            ui.horizontal(|ui| {
                ui.label(RichText::new("Phone Storage (Loopback WebDAV)").size(16.0).strong().color(text_primary));
                if ui.button(if snap.webdav_mount_url.is_some() { "Unmount" } else { "Mount ~/Ec0-Phone" }).clicked() {
                    self.hub.toggle_webdav_mount();
                }
            });
            if let Some(url) = &snap.webdav_mount_url {
                ui.label(RichText::new(format!("Mounted at {url}")).size(12.0).color(accent));
            }
            ui.add_space(8.0);
            for f in &snap.vfs_entries {
                let kind = if f.is_dir { "[DIR]" } else { "[FILE]" };
                ui.label(
                    RichText::new(format!(
                        "{kind} {} ({})",
                        f.name,
                        if f.is_dir { "Folder".into() } else { format!("{} KB", f.size_bytes / 1024) }
                    ))
                    .color(if f.is_dir { text_primary } else { text_muted }),
                );
            }
        });
    }

    #[allow(clippy::too_many_arguments)]
    fn render_settings(&mut self, ui: &mut egui::Ui, snap: &ec0_engine::HubSnapshot, bg_card: Color32, border: Color32, text_primary: Color32, text_muted: Color32, accent: Color32) {
        studio_card(ui, bg_card, border, |ui| {
            ui.label(RichText::new("Post-Quantum Identity & Pairing").size(16.0).strong().color(text_primary));
            ui.label(RichText::new(format!("Safety Number: {}", snap.safety_number)).size(14.0).strong().color(accent));
            ui.label(RichText::new(format!("Cipher: {}", snap.pq_cipher_suite)).size(12.0).color(text_muted));
            ui.add_space(8.0);
            self.draw_qr(ui, &snap.pairing_uri);
        });
        ui.add_space(12.0);
        studio_card(ui, bg_card, border, |ui| {
            ui.label(RichText::new("Invisible System Integration").size(15.0).strong().color(text_primary));
            if self.is_android {
                ui.label(RichText::new("Android zero-UI presence active: Share sheet, 'Send to PC' text selection, Quick Settings tiles, Boot auto-start, and quiet notification shade.").size(12.0).color(text_muted));
            } else {
                ui.label(RichText::new("Linux invisible presence active: Login --tray autostart, Single-Instance Unix IPC, Dock quick actions, Nautilus/Dolphin/Nemo right-click send, and ec0:// URI handler.").size(12.0).color(text_muted));
            }
        });
    }

    fn draw_qr(&mut self, ui: &mut egui::Ui, uri: &str) {
        let needs_rebuild = self.qr_cache.as_ref().map(|(u, _)| u != uri).unwrap_or(true);
        if needs_rebuild {
            if let Ok(m) = generate_qr_matrix(uri) {
                self.qr_cache = Some((uri.to_string(), m));
            }
        }
        if let Some((_, matrix)) = &self.qr_cache {
            let cell = 4.0;
            let side = matrix.len() as f32 * cell + 16.0;
            let (rect, _) = ui.allocate_exact_size(Vec2::splat(side), egui::Sense::hover());
            let painter = ui.painter();
            painter.rect_filled(rect, CornerRadius::same(6), Color32::WHITE);
            for (y, row) in matrix.iter().enumerate() {
                for (x, &dark) in row.iter().enumerate() {
                    if dark {
                        let min = rect.min + Vec2::new(8.0 + x as f32 * cell, 8.0 + y as f32 * cell);
                        painter.rect_filled(egui::Rect::from_min_size(min, Vec2::splat(cell)), CornerRadius::ZERO, Color32::BLACK);
                    }
                }
            }
        }
    }

    fn nav_button(&mut self, ui: &mut egui::Ui, tab: NavTab, label: &str) {
        if ui.selectable_label(self.active_tab == tab, RichText::new(label).size(13.5)).clicked() {
            self.active_tab = tab;
        }
    }



    fn palette(&self) -> (Color32, Color32, Color32, Color32, Color32, Color32) {
        match self.theme {
            StudioTheme::ObsidianDark => (
                Color32::from_rgb(11, 12, 14),
                Color32::from_rgb(20, 23, 27),
                Color32::from_rgb(35, 39, 46),
                Color32::from_rgb(243, 244, 246),
                Color32::from_rgb(142, 149, 162),
                Color32::from_rgb(91, 224, 149),
            ),
            StudioTheme::CrispWhite => (
                Color32::from_rgb(250, 250, 252),
                Color32::from_rgb(255, 255, 255),
                Color32::from_rgb(226, 230, 236),
                Color32::from_rgb(17, 20, 24),
                Color32::from_rgb(100, 108, 120),
                Color32::from_rgb(16, 148, 92),
            ),
        }
    }

    fn apply_theme(&self, ctx: &egui::Context) {
        match self.theme {
            StudioTheme::ObsidianDark => ctx.set_visuals(egui::Visuals::dark()),
            StudioTheme::CrispWhite => ctx.set_visuals(egui::Visuals::light()),
        }
    }
}

fn studio_card(
    ui: &mut egui::Ui,
    fill: Color32,
    stroke: Color32,
    add_contents: impl FnOnce(&mut egui::Ui),
) {
    Frame::NONE
        .fill(fill)
        .stroke(Stroke::new(1.0, stroke))
        .corner_radius(CornerRadius::same(10))
        .inner_margin(Margin::same(14))
        .show(ui, add_contents);
}
