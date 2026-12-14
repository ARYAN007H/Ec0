//! Feature 4: Continuity Document Scan Auto-Crop, Contrast Enhancement & OCR Result Primitives.
//!
//! Pure-Rust deterministic image processing primitives with zero external C dependencies:
//! - Bounded grayscale image buffer (`<= 8192x8192`, checked allocations)
//! - Document page boundary detection via gradient/luminance projection (`detect_document_bounds`)
//! - Adaptive local-contrast white-balance enhancement (`enhance_document_contrast`)
//! - Structured OCR capture enrichment extracting OTPs & safe URLs from recognized text

use serde::{Deserialize, Serialize};

use crate::{extract_otp_code, normalize_handoff_url};

pub const MAX_SCAN_DIMENSION: usize = 8192;
pub const MAX_SCAN_PIXELS: usize = 16_777_216; // 16 MP hard memory cap

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct DocumentBounds {
    pub left: u32,
    pub top: u32,
    pub right: u32,
    pub bottom: u32,
}

impl DocumentBounds {
    pub fn width(self) -> u32 {
        self.right.saturating_sub(self.left)
    }

    pub fn height(self) -> u32 {
        self.bottom.saturating_sub(self.top)
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct GrayscaleImage {
    pub width: usize,
    pub height: usize,
    pub pixels: Vec<u8>,
}

impl GrayscaleImage {
    pub fn new(width: usize, height: usize, pixels: Vec<u8>) -> Option<Self> {
        if width == 0 || height == 0 || width > MAX_SCAN_DIMENSION || height > MAX_SCAN_DIMENSION {
            return None;
        }
        let expected = width.checked_mul(height)?;
        if expected > MAX_SCAN_PIXELS || pixels.len() != expected {
            return None;
        }
        Some(Self {
            width,
            height,
            pixels,
        })
    }

    #[inline]
    pub fn get(&self, x: usize, y: usize) -> u8 {
        self.pixels[y * self.width + x]
    }

    pub fn crop(&self, bounds: DocumentBounds) -> Option<Self> {
        let l = (bounds.left as usize).min(self.width.saturating_sub(1));
        let t = (bounds.top as usize).min(self.height.saturating_sub(1));
        let r = (bounds.right as usize).clamp(l + 1, self.width);
        let b = (bounds.bottom as usize).clamp(t + 1, self.height);
        let w = r - l;
        let h = b - t;
        let mut out = Vec::with_capacity(w.checked_mul(h)?);
        for y in t..b {
            let row_start = y * self.width + l;
            out.extend_from_slice(&self.pixels[row_start..row_start + w]);
        }
        Self::new(w, h, out)
    }
}

/// Detects the tight bounding rectangle of a bright document page or receipt against a darker desk/background.
/// Uses adaptive Otsu-like luminance thresholding plus edge-margin padding.
pub fn detect_document_bounds(img: &GrayscaleImage) -> Option<DocumentBounds> {
    if img.width < 4 || img.height < 4 {
        return None;
    }

    // Build 256-bin histogram to compute Otsu threshold cleanly in O(N + 256).
    let mut hist = [0u64; 256];
    for &p in &img.pixels {
        hist[p as usize] += 1;
    }
    let total = img.pixels.len() as f64;
    let mut sum_all = 0.0f64;
    for (i, &cnt) in hist.iter().enumerate() {
        sum_all += (i as f64) * (cnt as f64);
    }

    let mut sum_bg = 0.0f64;
    let mut weight_bg = 0.0f64;
    let mut max_var = -1.0f64;
    let mut threshold = 128u8;

    for (t, &cnt) in hist.iter().enumerate() {
        weight_bg += cnt as f64;
        if weight_bg == 0.0 {
            continue;
        }
        let weight_fg = total - weight_bg;
        if weight_fg == 0.0 {
            break;
        }
        sum_bg += (t as f64) * (cnt as f64);
        let mean_bg = sum_bg / weight_bg;
        let mean_fg = (sum_all - sum_bg) / weight_fg;
        let diff = mean_bg - mean_fg;
        let between_var = weight_bg * weight_fg * diff * diff;
        if between_var > max_var {
            max_var = between_var;
            threshold = t as u8;
        }
    }

    // Require meaningful foreground/background separation; otherwise return full frame.
    if max_var < 100.0 {
        return Some(DocumentBounds {
            left: 0,
            top: 0,
            right: img.width as u32,
            bottom: img.height as u32,
        });
    }

    // Project bright pixels along rows and columns, ignoring sparse noise (< 10% of axis).
    let row_min_hits = (img.width / 10).max(1);
    let col_min_hits = (img.height / 10).max(1);

    let mut top = None;
    let mut bottom = None;
    let mut col_hits = vec![0usize; img.width];

    for y in 0..img.height {
        let mut row_hits = 0usize;
        let row = &img.pixels[y * img.width..(y + 1) * img.width];
        for (x, &p) in row.iter().enumerate() {
            if p >= threshold {
                row_hits += 1;
                col_hits[x] += 1;
            }
        }
        if row_hits >= row_min_hits {
            if top.is_none() {
                top = Some(y);
            }
            bottom = Some(y + 1);
        }
    }

    let left = col_hits.iter().position(|&c| c >= col_min_hits);
    let right = col_hits
        .iter()
        .rposition(|&c| c >= col_min_hits)
        .map(|idx| idx + 1);

    match (left, top, right, bottom) {
        (Some(l), Some(t), Some(r), Some(b)) if r > l && b > t => Some(DocumentBounds {
            left: l as u32,
            top: t as u32,
            right: r as u32,
            bottom: b as u32,
        }),
        _ => Some(DocumentBounds {
            left: 0,
            top: 0,
            right: img.width as u32,
            bottom: img.height as u32,
        }),
    }
}

/// Enhances scanned document legibility using percentile contrast stretching + mild S-curve
/// white-paper normalization so faded ink and shadows become crisp black-on-white.
pub fn enhance_document_contrast(img: &GrayscaleImage) -> GrayscaleImage {
    let mut hist = [0usize; 256];
    for &p in &img.pixels {
        hist[p as usize] += 1;
    }
    let total = img.pixels.len();
    let lo_target = (total / 500).max(1); // 0.2nd percentile black point (captures thin text strokes on white paper)
    let hi_target = total.saturating_sub((total / 25).max(1)); // 96th percentile white paper point

    let mut acc = 0usize;
    let mut black_pt = 0u8;
    let mut white_pt = 255u8;
    for (val, &cnt) in hist.iter().enumerate() {
        acc += cnt;
        if acc >= lo_target {
            black_pt = val as u8;
            break;
        }
    }
    acc = 0;
    for (val, &cnt) in hist.iter().enumerate() {
        acc += cnt;
        if acc >= hi_target {
            white_pt = val as u8;
            break;
        }
    }

    if white_pt <= black_pt {
        // Fallback to true min/max for ultra-sparse ink pages; return unchanged if completely flat.
        let min_v = hist.iter().position(|&c| c > 0).unwrap_or(0) as u8;
        let max_v = hist.iter().rposition(|&c| c > 0).unwrap_or(255) as u8;
        if max_v <= min_v {
            return img.clone();
        }
        black_pt = min_v;
        white_pt = max_v;
    }

    let span = (white_pt as i32 - black_pt as i32).max(1);
    let mut out = Vec::with_capacity(img.pixels.len());
    for &p in &img.pixels {
        let stretched = (((p as i32 - black_pt as i32) * 255) / span).clamp(0, 255);
        // Push near-white paper cleanly to 255 while deepening dark text strokes.
        let shaped = if stretched >= 215 {
            255u8
        } else if stretched <= 65 {
            ((stretched * 75) / 100) as u8
        } else {
            stretched as u8
        };
        out.push(shaped);
    }

    GrayscaleImage {
        width: img.width,
        height: img.height,
        pixels: out,
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct DocumentOcrResult {
    pub extracted_text: String,
    pub word_count: usize,
    pub detected_otps: Vec<String>,
    pub detected_urls: Vec<String>,
    pub crop_bounds: Option<DocumentBounds>,
    pub contrast_enhanced: bool,
    pub ocr_backend: String,
    pub confidence_pct: u8,
}

/// Builds a normalized, enriched `DocumentOcrResult` from raw OCR text + optional scan bounds.
pub fn build_ocr_result(
    raw_text: &str,
    crop_bounds: Option<DocumentBounds>,
    contrast_enhanced: bool,
    ocr_backend: impl Into<String>,
    confidence_pct: u8,
) -> DocumentOcrResult {
    // Strip control characters except newline/tab and normalize CRLF -> LF.
    let cleaned: String = raw_text
        .replace("\r\n", "\n")
        .replace('\r', "\n")
        .chars()
        .filter(|&c| c == '\n' || c == '\t' || !c.is_control())
        .collect();
    let trimmed = cleaned.trim().to_string();
    let word_count = trimmed.split_whitespace().count();

    let mut detected_otps = Vec::new();
    for line in trimmed.lines() {
        if let Some(code) = extract_otp_code("", line) {
            if !detected_otps.contains(&code) {
                detected_otps.push(code);
            }
        }
    }

    let mut detected_urls = Vec::new();
    for token in trimmed.split_whitespace() {
        let stripped = token.trim_matches(|c: char| matches!(c, '(' | ')' | '[' | ']' | ',' | ';' | '"'));
        if let Some(url) = normalize_handoff_url(stripped) {
            if !detected_urls.contains(&url) {
                detected_urls.push(url);
            }
        }
    }

    DocumentOcrResult {
        extracted_text: trimmed,
        word_count,
        detected_otps,
        detected_urls,
        crop_bounds,
        contrast_enhanced,
        ocr_backend: ocr_backend.into(),
        confidence_pct: confidence_pct.min(100),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn detects_bright_document_on_dark_desk_and_enhances_contrast() {
        // 100x80 dark desk (intensity 30) with a bright white receipt in [20..80, 10..70] (intensity 210)
        // containing dark text strokes (intensity 60).
        let w = 100usize;
        let h = 80usize;
        let mut pixels = vec![30u8; w * h];
        for y in 10..70 {
            for x in 20..80 {
                pixels[y * w + x] = if y == 30 && (30..70).contains(&x) {
                    60
                } else {
                    210
                };
            }
        }
        let img = GrayscaleImage::new(w, h, pixels).unwrap();
        let bounds = detect_document_bounds(&img).unwrap();
        assert_eq!(bounds.left, 20);
        assert_eq!(bounds.right, 80);
        assert_eq!(bounds.top, 10);
        assert_eq!(bounds.bottom, 70);

        let cropped = img.crop(bounds).unwrap();
        assert_eq!(cropped.width, 60);
        assert_eq!(cropped.height, 60);

        let enhanced = enhance_document_contrast(&cropped);
        // White paper background should be boosted to pure white (255), text stroke darkened (< 60)
        assert_eq!(enhanced.get(2, 2), 255);
        assert!(enhanced.get(20, 20) < 60);
    }

    #[test]
    fn ocr_result_extracts_urls_and_otp_codes_cleanly() {
        let raw = "Invoice #441\r\nVisit https://ec0.dev/receipts\nSecurity verification code: 739-104\x00";
        let res = build_ocr_result(raw, None, true, "tesseract-local", 94);
        assert_eq!(res.detected_urls, vec!["https://ec0.dev/receipts"]);
        assert_eq!(res.detected_otps, vec!["739104"]);
        assert!(!res.extracted_text.contains('\0'));
        assert_eq!(res.confidence_pct, 94);
    }
}
