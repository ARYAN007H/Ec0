//! ec0 Desktop — Native GPU-accelerated Rust + GPUI Continuity Suite (zero JVM).
//!
//! CLI modes (sub-millisecond startup without touching X11/Wayland):
//!   ec0 --version   Print version and architecture
//!   ec0 --help      Print CLI help
//!   ec0 --bench     Run live in-process Rust Hyper-Core benchmarks (JSON)
//!   ec0 --daemon    Run headless Continuity engine + WebDAV + 30-tool MCP bridge
//!   ec0             Launch native 120fps GPUI Control Center window

use ec0_crypto::{
    ml_kem_768_decaps, ml_kem_768_encaps, ml_kem_768_keygen, sha256_digest, CachedAeadSession,
    FRAME_BULK_CHUNK,
};
use ec0_protocol::{extract_otp_code, ws_encode_frame};
use ec0_runtime::{linux_ops, Ec0Runtime, RuntimeCommand, RuntimeConfig, RuntimeSnapshot};
use gpui::{
    div, prelude::*, px, rgb, size, App, Application, Bounds, ClipboardItem, Context, FontWeight,
    MouseButton, SharedString, Window, WindowBounds, WindowOptions,
};
use std::sync::Arc;
use std::time::{Duration, Instant};

#[derive(Clone, Copy, PartialEq, Eq)]
enum Tab {
    Control,
    Files,
    Engine,
}

#[derive(Clone, Copy)]
struct Palette {
    bg: u32,
    surface: u32,
    surface_alt: u32,
    border: u32,
    text: u32,
    muted: u32,
    accent: u32,
    accent_fg: u32,
    ok: u32,
    danger: u32,
}

const BLUEPRINT: Palette = Palette {
    bg: 0x0b213b,
    surface: 0x112b4a,
    surface_alt: 0x17365a,
    border: 0x264b75,
    text: 0xedf5ff,
    muted: 0x9bb7d6,
    accent: 0xe66b4c,
    accent_fg: 0xffffff,
    ok: 0x34d399,
    danger: 0xf87171,
};

const DAYLIGHT: Palette = Palette {
    bg: 0xf3eee2,
    surface: 0xfaf7f0,
    surface_alt: 0xebe4d4,
    border: 0xd4cbb8,
    text: 0x172e22,
    muted: 0x56695e,
    accent: 0xb84a2d,
    accent_fg: 0xffffff,
    ok: 0x059669,
    danger: 0xdc2626,
};

struct Ec0DesktopView {
    runtime: Arc<Ec0Runtime>,
    snap: RuntimeSnapshot,
    tab: Tab,
    dark_mode: bool,
    power_mode: bool,
}

impl Ec0DesktopView {
    fn new(runtime: Arc<Ec0Runtime>, cx: &mut Context<Self>) -> Self {
        let snap = runtime.snapshot();
        cx.spawn(async move |this, cx| loop {
            cx.background_executor()
                .timer(Duration::from_millis(300))
                .await;
            if this
                .update(cx, |view, cx| {
                    view.snap = view.runtime.snapshot();
                    cx.notify();
                })
                .is_err()
            {
                break;
            }
        })
        .detach();
        Self {
            runtime,
            snap,
            tab: Tab::Control,
            dark_mode: true,
            power_mode: false,
        }
    }

    fn pal(&self) -> Palette {
        if self.dark_mode {
            BLUEPRINT
        } else {
            DAYLIGHT
        }
    }

    fn run_cmd(&mut self, cmd: RuntimeCommand, cx: &mut Context<Self>) {
        self.snap = self.runtime.dispatch(cmd);
        cx.notify();
    }

    fn pill_button(
        &self,
        label: impl Into<SharedString>,
        active: bool,
        pal: Palette,
    ) -> gpui::Div {
        let (bg, fg) = if active {
            (pal.accent, pal.accent_fg)
        } else {
            (pal.surface_alt, pal.text)
        };
        div()
            .px_3()
            .py_1()
            .rounded_md()
            .bg(rgb(bg))
            .text_color(rgb(fg))
            .text_xs()
            .font_weight(FontWeight::SEMIBOLD)
            .cursor_pointer()
            .child(label.into())
    }

    fn render_topbar(&self, pal: Palette, cx: &mut Context<Self>) -> impl IntoElement {
        let status_dot = if self.snap.connected { pal.ok } else { pal.accent };
        let status_text = if let Some(peer) = &self.snap.peer_alias {
            format!("{} · {} · Epoch {}", peer, self.snap.transport_mode, self.snap.epoch)
        } else {
            format!(
                "Listening {}:{} · {} LAN peers",
                self.snap.lan_ip,
                self.snap.tcp_port,
                self.snap.discovered_peers.len()
            )
        };

        div()
            .w_full()
            .px_4()
            .py_3()
            .bg(rgb(pal.surface))
            .border_b_1()
            .border_color(rgb(pal.border))
            .flex()
            .flex_row()
            .items_center()
            .justify_between()
            .gap_3()
            .child(
                div()
                    .flex()
                    .flex_row()
                    .items_center()
                    .gap_3()
                    .child(
                        div()
                            .text_lg()
                            .font_weight(FontWeight::BOLD)
                            .text_color(rgb(pal.text))
                            .child("ec0"),
                    )
                    .child(
                        div()
                            .flex()
                            .flex_row()
                            .items_center()
                            .gap_2()
                            .child(div().w(px(8.)).h(px(8.)).rounded_md().bg(rgb(status_dot)))
                            .child(div().text_xs().text_color(rgb(pal.muted)).child(status_text)),
                    ),
            )
            .child(
                div()
                    .flex()
                    .flex_row()
                    .gap_2()
                    .child(
                        self.pill_button("Control", self.tab == Tab::Control, pal)
                            .on_mouse_down(
                                MouseButton::Left,
                                cx.listener(|this, _, _, cx| {
                                    this.tab = Tab::Control;
                                    cx.notify();
                                }),
                            ),
                    )
                    .child(
                        self.pill_button("Files & Clip", self.tab == Tab::Files, pal)
                            .on_mouse_down(
                                MouseButton::Left,
                                cx.listener(|this, _, _, cx| {
                                    this.tab = Tab::Files;
                                    cx.notify();
                                }),
                            ),
                    )
                    .child(
                        self.pill_button("Pair & Engine", self.tab == Tab::Engine, pal)
                            .on_mouse_down(
                                MouseButton::Left,
                                cx.listener(|this, _, _, cx| {
                                    this.tab = Tab::Engine;
                                    cx.notify();
                                }),
                            ),
                    ),
            )
            .child(
                div()
                    .flex()
                    .flex_row()
                    .gap_2()
                    .child(
                        self.pill_button(
                            if self.power_mode { "Power: On" } else { "Everyday" },
                            self.power_mode,
                            pal,
                        )
                        .on_mouse_down(
                            MouseButton::Left,
                            cx.listener(|this, _, _, cx| {
                                this.power_mode = !this.power_mode;
                                cx.notify();
                            }),
                        ),
                    )
                    .child(
                        self.pill_button(
                            if self.dark_mode { "Daylight" } else { "Blueprint" },
                            false,
                            pal,
                        )
                        .on_mouse_down(
                            MouseButton::Left,
                            cx.listener(|this, _, _, cx| {
                                this.dark_mode = !this.dark_mode;
                                cx.notify();
                            }),
                        ),
                    ),
            )
    }

    fn render_control_tab(&self, pal: Palette, cx: &mut Context<Self>) -> impl IntoElement {
        let uc_subtitle = match self.snap.uc_edge.as_str() {
            "right" => "Laptop RIGHT → Phone LEFT",
            "left" => "Laptop LEFT → Phone RIGHT",
            _ => "Off",
        };
        let cam_subtitle = if self.snap.camera_active {
            format!(
                "Live 1080p · {} · {}",
                if self.snap.camera_front { "Front" } else { "Rear" },
                if self.snap.camera_mic { "Mic On" } else { "Muted" }
            )
        } else {
            "Off (/dev/video10)".to_string()
        };

        let mut root = div().flex().flex_col().gap_3().w_full();

        // Active 2FA OTP Banner (60s TTL)
        if let Some(otp) = &self.snap.active_otp {
            let code_copy = otp.code.clone();
            root = root.child(
                div()
                    .w_full()
                    .p_3()
                    .rounded_lg()
                    .bg(rgb(pal.surface_alt))
                    .border_1()
                    .border_color(rgb(pal.ok))
                    .flex()
                    .flex_row()
                    .items_center()
                    .justify_between()
                    .child(
                        div()
                            .flex()
                            .flex_col()
                            .child(
                                div()
                                    .text_xs()
                                    .font_weight(FontWeight::SEMIBOLD)
                                    .text_color(rgb(pal.ok))
                                    .child(format!("2FA OTP Detected ({})", otp.source)),
                            )
                            .child(
                                div()
                                    .text_lg()
                                    .font_weight(FontWeight::BOLD)
                                    .text_color(rgb(pal.text))
                                    .child(otp.code.clone()),
                            ),
                    )
                    .child(
                        self.pill_button("Copy Code", true, pal).on_mouse_down(
                            MouseButton::Left,
                            cx.listener(move |_, _, _, cx| {
                                cx.write_to_clipboard(ClipboardItem::new_string(code_copy.clone()));
                            }),
                        ),
                    ),
            );
        }

        // Row 1: Screen Mirror · Extend Display (Sidecar) · Universal Control
        root = root.child(
            div()
                .flex()
                .flex_row()
                .gap_3()
                .w_full()
                .child(self.tile_card(
                    pal,
                    self.snap.mirror_active,
                    "Screen Mirror",
                    if self.snap.mirror_active {
                        "Live · H.264/AV1"
                    } else {
                        "Mirror phone to desktop"
                    },
                    self.pill_button(
                        if self.snap.mirror_active { "Stop Mirror" } else { "Start Mirror" },
                        self.snap.mirror_active,
                        pal,
                    )
                    .on_mouse_down(
                        MouseButton::Left,
                        cx.listener(|this, _, _, cx| {
                            this.run_cmd(RuntimeCommand::ToggleMirror, cx);
                        }),
                    ),
                ))
                .child(self.tile_card(
                    pal,
                    self.snap.sidecar_active,
                    "Extend Display (Sidecar)",
                    if self.snap.sidecar_active {
                        "Active · 1920x1080 2nd screen"
                    } else {
                        "Use phone as 2nd display"
                    },
                    self.pill_button(
                        if self.snap.sidecar_active { "Stop Sidecar" } else { "Extend Display" },
                        self.snap.sidecar_active,
                        pal,
                    )
                    .on_mouse_down(
                        MouseButton::Left,
                        cx.listener(|this, _, _, cx| {
                            this.run_cmd(RuntimeCommand::ToggleSidecar, cx);
                        }),
                    ),
                ))
                .child(self.tile_card(
                    pal,
                    self.snap.uc_edge != "off",
                    "Universal Control",
                    uc_subtitle,
                    div()
                        .flex()
                        .flex_row()
                        .gap_2()
                        .child(
                            self.pill_button("Off", self.snap.uc_edge == "off", pal)
                                .on_mouse_down(
                                    MouseButton::Left,
                                    cx.listener(|this, _, _, cx| {
                                        this.run_cmd(
                                            RuntimeCommand::SetUcEdge { edge: "off".into() },
                                            cx,
                                        );
                                    }),
                                ),
                        )
                        .child(
                            self.pill_button("Left", self.snap.uc_edge == "left", pal)
                                .on_mouse_down(
                                    MouseButton::Left,
                                    cx.listener(|this, _, _, cx| {
                                        this.run_cmd(
                                            RuntimeCommand::SetUcEdge { edge: "left".into() },
                                            cx,
                                        );
                                    }),
                                ),
                        )
                        .child(
                            self.pill_button("Right", self.snap.uc_edge == "right", pal)
                                .on_mouse_down(
                                    MouseButton::Left,
                                    cx.listener(|this, _, _, cx| {
                                        this.run_cmd(
                                            RuntimeCommand::SetUcEdge { edge: "right".into() },
                                            cx,
                                        );
                                    }),
                                ),
                        ),
                )),
        );

        // Row 2: Phone Webcam · Universal Clipboard · Focus / DND
        root = root.child(
            div()
                .flex()
                .flex_row()
                .gap_3()
                .w_full()
                .child(self.tile_card(
                    pal,
                    self.snap.camera_active,
                    "Phone Webcam",
                    cam_subtitle,
                    div()
                        .flex()
                        .flex_row()
                        .gap_2()
                        .child(
                            self.pill_button(
                                if self.snap.camera_active { "Stop" } else { "Start" },
                                self.snap.camera_active,
                                pal,
                            )
                            .on_mouse_down(
                                MouseButton::Left,
                                cx.listener(|this, _, _, cx| {
                                    this.run_cmd(RuntimeCommand::ToggleCamera, cx);
                                }),
                            ),
                        )
                        .child(self.pill_button("Flip", false, pal).on_mouse_down(
                            MouseButton::Left,
                            cx.listener(|this, _, _, cx| {
                                this.run_cmd(RuntimeCommand::FlipCamera, cx);
                            }),
                        ))
                        .child(
                            self.pill_button(
                                if self.snap.camera_mic { "Mic On" } else { "Muted" },
                                self.snap.camera_mic,
                                pal,
                            )
                            .on_mouse_down(
                                MouseButton::Left,
                                cx.listener(|this, _, _, cx| {
                                    this.run_cmd(RuntimeCommand::ToggleCameraMic, cx);
                                }),
                            ),
                        ),
                ))
                .child(self.tile_card(
                    pal,
                    self.snap.clipboard_auto,
                    "Universal Clipboard",
                    format!(
                        "{} · {} shelf items · 30s scrub",
                        if self.snap.clipboard_auto { "Auto-sync" } else { "Paused" },
                        self.snap.clipboard_shelf.len()
                    ),
                    div()
                        .flex()
                        .flex_row()
                        .gap_2()
                        .child(
                            self.pill_button("Push Clipboard", true, pal).on_mouse_down(
                                MouseButton::Left,
                                cx.listener(|this, _, _, cx| {
                                    let text = cx
                                        .read_from_clipboard()
                                        .and_then(|c| c.text())
                                        .or_else(linux_ops::read_system_clipboard)
                                        .unwrap_or_else(|| {
                                            "Synced from ec0 Rust+GPUI Desktop".to_string()
                                        });
                                    this.run_cmd(
                                        RuntimeCommand::PushClipboard { text, origin: None },
                                        cx,
                                    );
                                }),
                            ),
                        )
                        .child(
                            self.pill_button(
                                if self.snap.clipboard_auto { "Pause" } else { "Resume" },
                                false,
                                pal,
                            )
                            .on_mouse_down(
                                MouseButton::Left,
                                cx.listener(|this, _, _, cx| {
                                    let next = !this.snap.clipboard_auto;
                                    this.run_cmd(
                                        RuntimeCommand::SetClipboardAuto { enabled: next },
                                        cx,
                                    );
                                }),
                            ),
                        ),
                ))
                .child(self.tile_card(
                    pal,
                    self.snap.focus_mode != "off",
                    "Focus & DND",
                    format!("Mode: {}", self.snap.focus_mode.to_uppercase()),
                    div()
                        .flex()
                        .flex_row()
                        .gap_2()
                        .child(
                            self.pill_button("Off", self.snap.focus_mode == "off", pal)
                                .on_mouse_down(
                                    MouseButton::Left,
                                    cx.listener(|this, _, _, cx| {
                                        this.run_cmd(
                                            RuntimeCommand::SetFocus { mode: "off".into() },
                                            cx,
                                        );
                                    }),
                                ),
                        )
                        .child(
                            self.pill_button("Work", self.snap.focus_mode == "work", pal)
                                .on_mouse_down(
                                    MouseButton::Left,
                                    cx.listener(|this, _, _, cx| {
                                        this.run_cmd(
                                            RuntimeCommand::SetFocus { mode: "work".into() },
                                            cx,
                                        );
                                    }),
                                ),
                        )
                        .child(
                            self.pill_button("DND", self.snap.focus_mode == "dnd", pal)
                                .on_mouse_down(
                                    MouseButton::Left,
                                    cx.listener(|this, _, _, cx| {
                                        this.run_cmd(
                                            RuntimeCommand::SetFocus { mode: "dnd".into() },
                                            cx,
                                        );
                                    }),
                                ),
                        ),
                )),
        );

        // Quick Actions Bar (Ring · Audio · Capture · Phone Drive)
        root = root.child(
            div()
                .w_full()
                .p_3()
                .rounded_lg()
                .bg(rgb(pal.surface))
                .border_1()
                .border_color(rgb(pal.border))
                .flex()
                .flex_row()
                .items_center()
                .justify_between()
                .gap_2()
                .child(
                    div()
                        .flex()
                        .flex_row()
                        .gap_2()
                        .child(
                            self.pill_button(
                                if self.snap.ringing { "Stop Ring" } else { "Ring Phone" },
                                self.snap.ringing,
                                pal,
                            )
                            .on_mouse_down(
                                MouseButton::Left,
                                cx.listener(|this, _, _, cx| {
                                    this.run_cmd(RuntimeCommand::ToggleRing, cx);
                                }),
                            ),
                        )
                        .child(
                            self.pill_button(
                                if self.snap.audio_active { "Audio: On" } else { "Two-Way Audio" },
                                self.snap.audio_active,
                                pal,
                            )
                            .on_mouse_down(
                                MouseButton::Left,
                                cx.listener(|this, _, _, cx| {
                                    this.run_cmd(RuntimeCommand::ToggleAudio, cx);
                                }),
                            ),
                        )
                        .child(
                            self.pill_button("Capture Photo", false, pal).on_mouse_down(
                                MouseButton::Left,
                                cx.listener(|this, _, _, cx| {
                                    this.run_cmd(
                                        RuntimeCommand::RequestCapture {
                                            kind: "photo".into(),
                                        },
                                        cx,
                                    );
                                }),
                            ),
                        )
                        .child(
                            self.pill_button("Open Phone Drive", false, pal).on_mouse_down(
                                MouseButton::Left,
                                cx.listener(|this, _, _, _| {
                                    linux_ops::open_url_or_path(
                                        &this.runtime.config.vfs_root.to_string_lossy(),
                                    );
                                }),
                            ),
                        ),
                )
                .child(
                    div()
                        .text_xs()
                        .text_color(rgb(pal.muted))
                        .child(self.snap.status_banner.clone()),
                ),
        );

        // Mirrored Notifications Strip
        let mut notif_box = div()
            .w_full()
            .p_3()
            .rounded_lg()
            .bg(rgb(pal.surface))
            .border_1()
            .border_color(rgb(pal.border))
            .flex()
            .flex_col()
            .gap_2()
            .child(
                div()
                    .text_sm()
                    .font_weight(FontWeight::SEMIBOLD)
                    .text_color(rgb(pal.text))
                    .child(format!("Notifications & Calls ({})", self.snap.notifications.len())),
            );
        if self.snap.notifications.is_empty() {
            notif_box = notif_box.child(
                div()
                    .text_xs()
                    .text_color(rgb(pal.muted))
                    .child("Mirrored phone notifications, SMS, and incoming calls appear here."),
            );
        } else {
            for n in self.snap.notifications.iter().take(4) {
                notif_box = notif_box.child(
                    div()
                        .p_2()
                        .rounded_md()
                        .bg(rgb(pal.surface_alt))
                        .flex()
                        .flex_row()
                        .justify_between()
                        .child(
                            div()
                                .text_xs()
                                .text_color(rgb(pal.text))
                                .child(format!("[{}] {} — {}", n.app, n.title, n.body)),
                        ),
                );
            }
        }

        root.child(notif_box)
    }

    fn render_files_tab(&self, pal: Palette, cx: &mut Context<Self>) -> impl IntoElement {
        let mut shelf_box = div()
            .flex_1()
            .p_3()
            .rounded_lg()
            .bg(rgb(pal.surface))
            .border_1()
            .border_color(rgb(pal.border))
            .flex()
            .flex_col()
            .gap_2()
            .child(
                div()
                    .flex()
                    .flex_row()
                    .justify_between()
                    .items_center()
                    .child(
                        div()
                            .text_sm()
                            .font_weight(FontWeight::SEMIBOLD)
                            .text_color(rgb(pal.text))
                            .child(format!(
                                "Encrypted Clipboard Shelf ({}/20)",
                                self.snap.clipboard_shelf.len()
                            )),
                    )
                    .child(self.pill_button("Clear", false, pal).on_mouse_down(
                        MouseButton::Left,
                        cx.listener(|this, _, _, cx| {
                            this.run_cmd(RuntimeCommand::ClearClipboardShelf, cx);
                        }),
                    )),
            );

        if self.snap.clipboard_shelf.is_empty() {
            shelf_box = shelf_box.child(
                div()
                    .text_xs()
                    .text_color(rgb(pal.muted))
                    .child("Copied items sync across devices automatically. Sensitive tokens auto-scrub in 30s."),
            );
        } else {
            for item in self.snap.clipboard_shelf.iter().take(8) {
                let text_copy = item.text.clone();
                let tag = if item.sensitive {
                    format!("{} · 30s scrub", item.origin)
                } else {
                    item.origin.clone()
                };
                shelf_box = shelf_box.child(
                    div()
                        .p_2()
                        .rounded_md()
                        .bg(rgb(pal.surface_alt))
                        .cursor_pointer()
                        .flex()
                        .flex_row()
                        .justify_between()
                        .gap_2()
                        .on_mouse_down(
                            MouseButton::Left,
                            cx.listener(move |_, _, _, cx| {
                                cx.write_to_clipboard(ClipboardItem::new_string(text_copy.clone()));
                            }),
                        )
                        .child(div().text_xs().text_color(rgb(pal.text)).child(item.text.clone()))
                        .child(
                            div()
                                .text_xs()
                                .text_color(rgb(if item.sensitive { pal.danger } else { pal.muted }))
                                .child(tag),
                        ),
                );
            }
        }

        let mut xfer_box = div()
            .flex_1()
            .p_3()
            .rounded_lg()
            .bg(rgb(pal.surface))
            .border_1()
            .border_color(rgb(pal.border))
            .flex()
            .flex_col()
            .gap_2()
            .child(
                div()
                    .text_sm()
                    .font_weight(FontWeight::SEMIBOLD)
                    .text_color(rgb(pal.text))
                    .child("Phone Drive & SHA-256 Transfers"),
            )
            .child(
                div().text_xs().text_color(rgb(pal.muted)).child(format!(
                    "Loopback WebDAV: 127.0.0.1:{} · Root: {}",
                    self.snap.webdav_port,
                    self.runtime.config.vfs_root.display()
                )),
            );

        if self.snap.transfers.is_empty() {
            xfer_box = xfer_box.child(
                div()
                    .text_xs()
                    .text_color(rgb(pal.muted))
                    .child("Files transfer over AEAD bulk frames into .ec0part and promote atomically after SHA-256 match."),
            );
        } else {
            for x in self.snap.transfers.iter().take(6) {
                xfer_box = xfer_box.child(
                    div()
                        .p_2()
                        .rounded_md()
                        .bg(rgb(pal.surface_alt))
                        .flex()
                        .flex_row()
                        .justify_between()
                        .child(div().text_xs().text_color(rgb(pal.text)).child(x.filename.clone()))
                        .child(div().text_xs().text_color(rgb(pal.ok)).child(x.status.clone())),
                );
            }
        }

        div().flex().flex_row().gap_3().w_full().child(shelf_box).child(xfer_box)
    }

    fn render_engine_tab(&self, pal: Palette, cx: &mut Context<Self>) -> impl IntoElement {
        let qr_copy = self.snap.qr_uri.clone();
        let mut col = div().flex().flex_col().gap_3().w_full();

        // QR Pairing + Discovered LAN Peers row
        let mut qr_card = div()
            .flex_1()
            .p_3()
            .rounded_lg()
            .bg(rgb(pal.surface))
            .border_1()
            .border_color(rgb(pal.border))
            .flex()
            .flex_col()
            .gap_2()
            .child(
                div()
                    .text_sm()
                    .font_weight(FontWeight::SEMIBOLD)
                    .text_color(rgb(pal.text))
                    .child("Out-of-Band QR Pairing (Zero TOFU · 120s Nonce)"),
            )
            .child(
                div()
                    .p_2()
                    .rounded_md()
                    .bg(rgb(pal.surface_alt))
                    .text_xs()
                    .text_color(rgb(pal.text))
                    .child(self.snap.qr_uri.clone()),
            )
            .child(
                div()
                    .flex()
                    .flex_row()
                    .gap_2()
                    .child(
                        self.pill_button("Copy Pairing URI", true, pal).on_mouse_down(
                            MouseButton::Left,
                            cx.listener(move |_, _, _, cx| {
                                cx.write_to_clipboard(ClipboardItem::new_string(qr_copy.clone()));
                            }),
                        ),
                    )
                    .child(
                        self.pill_button("Rotate 120s Nonce", false, pal).on_mouse_down(
                            MouseButton::Left,
                            cx.listener(|this, _, _, cx| {
                                this.run_cmd(RuntimeCommand::RefreshQr, cx);
                            }),
                        ),
                    ),
            );

        if let Some(sas) = &self.snap.safety_number {
            qr_card = qr_card.child(
                div()
                    .flex()
                    .flex_row()
                    .items_center()
                    .justify_between()
                    .p_2()
                    .rounded_md()
                    .bg(rgb(pal.surface_alt))
                    .child(
                        div()
                            .text_xs()
                            .font_weight(FontWeight::SEMIBOLD)
                            .text_color(rgb(pal.ok))
                            .child(format!("Safety Number: {sas}")),
                    )
                    .child(
                        self.pill_button("Rekey Now", false, pal).on_mouse_down(
                            MouseButton::Left,
                            cx.listener(|this, _, _, cx| {
                                this.run_cmd(RuntimeCommand::RekeySession, cx);
                            }),
                        ),
                    ),
            );
        }

        let mut peers_card = div()
            .flex_1()
            .p_3()
            .rounded_lg()
            .bg(rgb(pal.surface))
            .border_1()
            .border_color(rgb(pal.border))
            .flex()
            .flex_col()
            .gap_2()
            .child(
                div()
                    .text_sm()
                    .font_weight(FontWeight::SEMIBOLD)
                    .text_color(rgb(pal.text))
                    .child(format!(
                        "Paired ({}) & Discovered LAN ({})",
                        self.snap.paired_peers.len(),
                        self.snap.discovered_peers.len()
                    )),
            );

        for p in &self.snap.paired_peers {
            let dev_id = p.device_id.clone();
            let host = p.last_host.clone().unwrap_or_else(|| "127.0.0.1".to_string());
            let port = p.last_port;
            peers_card = peers_card.child(
                div()
                    .p_2()
                    .rounded_md()
                    .bg(rgb(pal.surface_alt))
                    .flex()
                    .flex_row()
                    .items_center()
                    .justify_between()
                    .gap_2()
                    .child(
                        div()
                            .text_xs()
                            .text_color(rgb(pal.text))
                            .child(format!("{} · {}", p.alias, p.safety_number)),
                    )
                    .child(
                        div()
                            .flex()
                            .flex_row()
                            .gap_2()
                            .child(self.pill_button("Connect", true, pal).on_mouse_down(
                                MouseButton::Left,
                                cx.listener(move |this, _, _, cx| {
                                    this.run_cmd(
                                        RuntimeCommand::ConnectPeer {
                                            host: host.clone(),
                                            port,
                                        },
                                        cx,
                                    );
                                }),
                            ))
                            .child(self.pill_button("Revoke", false, pal).on_mouse_down(
                                MouseButton::Left,
                                cx.listener(move |this, _, _, cx| {
                                    this.run_cmd(
                                        RuntimeCommand::RevokePeer {
                                            device_id: dev_id.clone(),
                                        },
                                        cx,
                                    );
                                }),
                            )),
                    ),
            );
        }

        for d in &self.snap.discovered_peers {
            let host = d.host.clone();
            let port = d.port;
            peers_card = peers_card.child(
                div()
                    .p_2()
                    .rounded_md()
                    .bg(rgb(pal.surface_alt))
                    .flex()
                    .flex_row()
                    .items_center()
                    .justify_between()
                    .child(
                        div()
                            .text_xs()
                            .text_color(rgb(pal.muted))
                            .child(format!("LAN: {} ({}:{}) [{}]", d.alias, d.host, d.port, d.platform)),
                    )
                    .child(self.pill_button("Connect", false, pal).on_mouse_down(
                        MouseButton::Left,
                        cx.listener(move |this, _, _, cx| {
                            this.run_cmd(
                                RuntimeCommand::ConnectPeer {
                                    host: host.clone(),
                                    port,
                                },
                                cx,
                            );
                        }),
                    )),
            );
        }

        col = col.child(div().flex().flex_row().gap_3().w_full().child(qr_card).child(peers_card));

        // Power Mode: Rust Hyper-Core Engine, Blind Relay & 30-Tool MCP Bridge
        if self.power_mode {
            col = col.child(
                div()
                    .w_full()
                    .p_3()
                    .rounded_lg()
                    .bg(rgb(pal.surface))
                    .border_1()
                    .border_color(rgb(pal.border))
                    .flex()
                    .flex_col()
                    .gap_2()
                    .child(
                        div()
                            .text_sm()
                            .font_weight(FontWeight::SEMIBOLD)
                            .text_color(rgb(pal.text))
                            .child("Power Mode · Rust Hyper-Core & 30-Tool MCP Agent Bridge"),
                    )
                    .child(div().text_xs().text_color(rgb(pal.muted)).child(format!(
                        "Renderer: GPUI 0.2.2 (Vulkan/Wayland/X11, zero JVM) · Crypto: Cryspen libcrux ML-KEM-768 + Cached ChaCha20-Poly1305 · MCP Bridge: 127.0.0.1:{}",
                        self.snap.agent_bridge_port
                    )))
                    .child(
                        div()
                            .flex()
                            .flex_row()
                            .gap_2()
                            .child(
                                self.pill_button(
                                    "MCP: Read-Only",
                                    self.snap.mcp_tier == "read_only",
                                    pal,
                                )
                                .on_mouse_down(
                                    MouseButton::Left,
                                    cx.listener(|this, _, _, cx| {
                                        this.run_cmd(
                                            RuntimeCommand::SetMcpTier {
                                                tier: "read_only".into(),
                                            },
                                            cx,
                                        );
                                    }),
                                ),
                            )
                            .child(
                                self.pill_button(
                                    "MCP: Standard",
                                    self.snap.mcp_tier == "standard",
                                    pal,
                                )
                                .on_mouse_down(
                                    MouseButton::Left,
                                    cx.listener(|this, _, _, cx| {
                                        this.run_cmd(
                                            RuntimeCommand::SetMcpTier {
                                                tier: "standard".into(),
                                            },
                                            cx,
                                        );
                                    }),
                                ),
                            )
                            .child(
                                self.pill_button(
                                    "MCP: Full Control",
                                    self.snap.mcp_tier == "full_control",
                                    pal,
                                )
                                .on_mouse_down(
                                    MouseButton::Left,
                                    cx.listener(|this, _, _, cx| {
                                        this.run_cmd(
                                            RuntimeCommand::SetMcpTier {
                                                tier: "full_control".into(),
                                            },
                                            cx,
                                        );
                                    }),
                                ),
                            ),
                    ),
            );
        }

        col
    }

    fn tile_card(
        &self,
        pal: Palette,
        active: bool,
        title: impl Into<SharedString>,
        subtitle: impl Into<SharedString>,
        footer: impl IntoElement,
    ) -> impl IntoElement {
        div()
            .flex_1()
            .p_3()
            .rounded_lg()
            .bg(rgb(pal.surface))
            .border_1()
            .border_color(rgb(if active { pal.ok } else { pal.border }))
            .flex()
            .flex_col()
            .justify_between()
            .gap_3()
            .child(
                div()
                    .flex()
                    .flex_col()
                    .gap_1()
                    .child(
                        div()
                            .text_sm()
                            .font_weight(FontWeight::SEMIBOLD)
                            .text_color(rgb(pal.text))
                            .child(title.into()),
                    )
                    .child(
                        div()
                            .text_xs()
                            .text_color(rgb(if active { pal.ok } else { pal.muted }))
                            .child(subtitle.into()),
                    ),
            )
            .child(footer)
    }
}

impl Render for Ec0DesktopView {
    fn render(&mut self, _window: &mut Window, cx: &mut Context<Self>) -> impl IntoElement {
        let pal = self.pal();
        let body = match self.tab {
            Tab::Control => self.render_control_tab(pal, cx).into_any_element(),
            Tab::Files => self.render_files_tab(pal, cx).into_any_element(),
            Tab::Engine => self.render_engine_tab(pal, cx).into_any_element(),
        };

        div()
            .size_full()
            .bg(rgb(pal.bg))
            .text_color(rgb(pal.text))
            .flex()
            .flex_col()
            .child(self.render_topbar(pal, cx))
            .child(div().flex_1().p_4().child(body))
    }
}

fn run_in_process_bench() {
    // 1. Cryspen libcrux ML-KEM-768 round-trip (500 iters)
    let t0 = Instant::now();
    for _ in 0..500 {
        let kp = ml_kem_768_keygen().unwrap();
        let enc = ml_kem_768_encaps(&kp.ek).unwrap();
        let ss = ml_kem_768_decaps(&kp.dk, &enc.ct).unwrap();
        assert_eq!(ss, enc.ss);
    }
    let mlkem_us = t0.elapsed().as_secs_f64() * 1_000_000.0 / 500.0;

    // 2. Cached-Cipher Fused AEAD Seal + Open over 64 MiB (1024 x 64 KiB)
    let session = CachedAeadSession::new(&[0x11; 32], &[0x11; 32], &[0x22; 32]).unwrap();
    let payload = vec![0x5au8; 64 * 1024];
    let t1 = Instant::now();
    for c in 1u64..=1024 {
        let pkt = session.seal_frame(FRAME_BULK_CHUNK, c, &payload).unwrap();
        let (_, plain) = session.open_frame(c, &pkt).unwrap();
        assert_eq!(plain.len(), payload.len());
    }
    let aead_mbs = 64.0 / t1.elapsed().as_secs_f64();

    // 3. 64-Bit WebSocket Masked Framing over 64 MiB
    let t2 = Instant::now();
    for _ in 0..1024 {
        let frame = ws_encode_frame(0x02, true, Some([0x37, 0xfa, 0x21, 0x3d]), &payload);
        assert!(frame.len() > payload.len());
    }
    let ws_mbs = 64.0 / t2.elapsed().as_secs_f64();

    // 4. SHA-256 over 64 MiB
    let big = vec![0xa5u8; 1024 * 1024];
    let t3 = Instant::now();
    for _ in 0..64 {
        let d = sha256_digest(&big);
        assert_eq!(d.len(), 32);
    }
    let sha_mbs = 64.0 / t3.elapsed().as_secs_f64();

    // 5. Zero-regex OTP scanner (50,000 ops)
    let t4 = Instant::now();
    for _ in 0..50_000 {
        let code = extract_otp_code("Security", "Your login code is 482-910.");
        assert_eq!(code.as_deref(), Some("482910"));
    }
    let otp_ns = t4.elapsed().as_secs_f64() * 1e9 / 50_000.0;

    println!(
        "RUST_GPUI_BENCH_JSON={{\"ml_kem_768_us\":{mlkem_us:.1},\"aead_64mb_mbs\":{aead_mbs:.1},\"ws_64mb_mbs\":{ws_mbs:.1},\"sha256_64mb_mbs\":{sha_mbs:.1},\"otp_ns\":{otp_ns:.1}}}"
    );
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args.iter().any(|a| a == "--version" || a == "-V") {
        println!("ec0 {} (rust-gpui-hypercore)", env!("CARGO_PKG_VERSION"));
        return;
    }
    if args.iter().any(|a| a == "--help" || a == "-h") {
        println!(
            "ec0 {} — Native Rust + GPUI Continuity Suite\n\nUSAGE:\n  ec0              Launch GPU-accelerated GPUI desktop window\n  ec0 --daemon     Run headless Rust Continuity engine + WebDAV + 30-tool MCP bridge\n  ec0 --bench      Run live in-process Rust Hyper-Core benchmarks\n  ec0 --version    Print version",
            env!("CARGO_PKG_VERSION")
        );
        return;
    }
    if args.iter().any(|a| a == "--bench") {
        run_in_process_bench();
        return;
    }

    let tokio_rt = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
        .expect("tokio runtime");

    let runtime = tokio_rt
        .block_on(Ec0Runtime::start(RuntimeConfig::default()))
        .expect("start ec0 runtime");

    if args.iter().any(|a| a == "--daemon") {
        println!(
            "ec0 headless Rust daemon online · {}:{} · WebDAV 127.0.0.1:{} · MCP 127.0.0.1:{}",
            runtime.lan_ip,
            runtime.bound_tcp_port,
            runtime.snapshot().webdav_port,
            runtime.snapshot().agent_bridge_port
        );
        tokio_rt.block_on(async {
            let _ = tokio::signal::ctrl_c().await;
        });
        return;
    }

    let runtime_for_ui = Arc::clone(&runtime);
    Application::new().run(move |cx: &mut App| {
        let bounds = Bounds::centered(None, size(px(980.0), px(680.0)), cx);
        cx.on_window_closed(|cx| {
            if cx.windows().is_empty() {
                cx.quit();
            }
        })
        .detach();
        cx.open_window(
            WindowOptions {
                window_bounds: Some(WindowBounds::Windowed(bounds)),
                ..Default::default()
            },
            move |_, cx| cx.new(|cx| Ec0DesktopView::new(Arc::clone(&runtime_for_ui), cx)),
        )
        .expect("open ec0 GPUI window");
        cx.activate(true);
    });
}
