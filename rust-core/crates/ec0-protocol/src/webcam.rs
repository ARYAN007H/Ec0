//! Feature 7: Adaptive Phone Webcam Studio Controls.
//!
//! Strongly-typed validated state machine and patch model for Continuity Camera:
//! exposure EV, zoom, torch, lens switching, auto-framing, portrait blur, PiP preview,
//! microphone toggle, FPS target, and live display orientation.

use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum WebcamLens {
    Back,
    Front,
    UltraWide,
}

impl WebcamLens {
    pub fn parse(raw: &str) -> Option<Self> {
        match raw.trim().to_ascii_lowercase().as_str() {
            "back" | "rear" => Some(Self::Back),
            "front" | "selfie" => Some(Self::Front),
            "ultra_wide" | "ultrawide" | "wide" => Some(Self::UltraWide),
            _ => None,
        }
    }

    pub fn next_cycle(self) -> Self {
        match self {
            Self::Back => Self::Front,
            Self::Front => Self::UltraWide,
            Self::UltraWide => Self::Back,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum WebcamStudioPreset {
    Balanced,
    LowLight,
    Presentation,
    Portrait,
}

impl WebcamStudioPreset {
    pub fn parse(raw: &str) -> Option<Self> {
        match raw.trim().to_ascii_lowercase().as_str() {
            "balanced" => Some(Self::Balanced),
            "low_light" | "lowlight" => Some(Self::LowLight),
            "presentation" | "desk" => Some(Self::Presentation),
            "portrait" | "studio" => Some(Self::Portrait),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct WebcamStudioState {
    pub active: bool,
    pub lens: WebcamLens,
    /// Zoom factor in hundredths (`100` = 1.0x .. `500` = 5.0x).
    pub zoom_x100: u16,
    /// Exposure compensation in tenths of EV (`-20` = -2.0 EV .. `+20` = +2.0 EV).
    pub exposure_ev_x10: i8,
    pub torch: bool,
    pub auto_framing: bool,
    /// Portrait background blur strength (`0..=100`).
    pub portrait_blur_pct: u8,
    pub mic_enabled: bool,
    pub target_fps: u8,
    pub pip_preview_enabled: bool,
    /// Rotation degrees (`0`, `90`, `180`, `270`).
    pub orientation_deg: u16,
    pub preset: WebcamStudioPreset,
}

impl Default for WebcamStudioState {
    fn default() -> Self {
        Self {
            active: false,
            lens: WebcamLens::Back,
            zoom_x100: 100,
            exposure_ev_x10: 0,
            torch: false,
            auto_framing: false,
            portrait_blur_pct: 0,
            mic_enabled: true,
            target_fps: 30,
            pip_preview_enabled: true,
            orientation_deg: 0,
            preset: WebcamStudioPreset::Balanced,
        }
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct WebcamControlPatch {
    pub active: Option<bool>,
    pub lens: Option<WebcamLens>,
    pub switch_lens: Option<bool>,
    pub zoom_x100: Option<u16>,
    pub exposure_ev_x10: Option<i8>,
    pub torch: Option<bool>,
    pub auto_framing: Option<bool>,
    pub portrait_blur_pct: Option<u8>,
    pub mic_enabled: Option<bool>,
    pub target_fps: Option<u8>,
    pub pip_preview_enabled: Option<bool>,
    pub orientation_deg: Option<u16>,
    pub preset: Option<WebcamStudioPreset>,
}

impl WebcamStudioState {
    pub fn apply_preset(&mut self, preset: WebcamStudioPreset) {
        self.preset = preset;
        match preset {
            WebcamStudioPreset::Balanced => {
                self.exposure_ev_x10 = 0;
                self.auto_framing = false;
                self.portrait_blur_pct = 0;
                self.target_fps = 30;
            }
            WebcamStudioPreset::LowLight => {
                self.exposure_ev_x10 = 8; // +0.8 EV
                self.target_fps = 24;
                self.portrait_blur_pct = 0;
            }
            WebcamStudioPreset::Presentation => {
                self.exposure_ev_x10 = 0;
                self.auto_framing = true;
                self.portrait_blur_pct = 20;
                self.target_fps = 60;
                self.pip_preview_enabled = true;
            }
            WebcamStudioPreset::Portrait => {
                self.exposure_ev_x10 = 2;
                self.auto_framing = true;
                self.portrait_blur_pct = 65;
                self.target_fps = 30;
            }
        }
    }

    /// Validates and applies a partial studio control patch atomically.
    pub fn apply_patch(&mut self, patch: &WebcamControlPatch) -> Result<(), String> {
        if let Some(z) = patch.zoom_x100 {
            if !(100..=500).contains(&z) {
                return Err(format!("zoom_x100 must be 100..=500 (got {z})"));
            }
        }
        if let Some(ev) = patch.exposure_ev_x10 {
            if !(-20..=20).contains(&ev) {
                return Err(format!("exposure_ev_x10 must be -20..=20 (got {ev})"));
            }
        }
        if let Some(blur) = patch.portrait_blur_pct {
            if blur > 100 {
                return Err(format!("portrait_blur_pct must be 0..=100 (got {blur})"));
            }
        }
        if let Some(fps) = patch.target_fps {
            if !matches!(fps, 15 | 24 | 30 | 60) {
                return Err(format!("target_fps must be 15, 24, 30, or 60 (got {fps})"));
            }
        }
        if let Some(deg) = patch.orientation_deg {
            if !matches!(deg, 0 | 90 | 180 | 270) {
                return Err(format!(
                    "orientation_deg must be 0, 90, 180, or 270 (got {deg})"
                ));
            }
        }

        if let Some(preset) = patch.preset {
            self.apply_preset(preset);
        }
        if let Some(active) = patch.active {
            self.active = active;
            if !active {
                self.torch = false;
            }
        }
        if patch.switch_lens == Some(true) {
            self.lens = self.lens.next_cycle();
        }
        if let Some(lens) = patch.lens {
            self.lens = lens;
        }
        if self.lens == WebcamLens::Front {
            // Front selfie cameras lack a rear LED torch; auto-disable safely.
            self.torch = false;
        }
        if let Some(z) = patch.zoom_x100 {
            self.zoom_x100 = z;
        }
        if let Some(ev) = patch.exposure_ev_x10 {
            self.exposure_ev_x10 = ev;
        }
        if let Some(torch) = patch.torch {
            self.torch = torch && self.lens != WebcamLens::Front;
        }
        if let Some(af) = patch.auto_framing {
            self.auto_framing = af;
        }
        if let Some(blur) = patch.portrait_blur_pct {
            self.portrait_blur_pct = blur;
        }
        if let Some(mic) = patch.mic_enabled {
            self.mic_enabled = mic;
        }
        if let Some(fps) = patch.target_fps {
            self.target_fps = fps;
        }
        if let Some(pip) = patch.pip_preview_enabled {
            self.pip_preview_enabled = pip;
        }
        if let Some(deg) = patch.orientation_deg {
            self.orientation_deg = deg;
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn studio_controls_validate_ranges_and_disable_torch_on_front_lens() {
        let mut cam = WebcamStudioState::default();
        cam.apply_patch(&WebcamControlPatch {
            active: Some(true),
            preset: Some(WebcamStudioPreset::Portrait),
            zoom_x100: Some(150),
            torch: Some(true),
            ..Default::default()
        })
        .unwrap();
        assert!(cam.active);
        assert!(cam.auto_framing);
        assert_eq!(cam.portrait_blur_pct, 65);
        assert!(cam.torch);

        // Switching to front lens must safely turn off rear torch
        cam.apply_patch(&WebcamControlPatch {
            lens: Some(WebcamLens::Front),
            ..Default::default()
        })
        .unwrap();
        assert!(!cam.torch);

        // Out-of-range exposure must fail without mutating state
        assert!(cam
            .apply_patch(&WebcamControlPatch {
                exposure_ev_x10: Some(35),
                ..Default::default()
            })
            .is_err());
        assert_eq!(cam.exposure_ev_x10, 2);
    }
}
