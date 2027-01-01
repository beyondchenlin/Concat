// SPDX-License-Identifier: AGPL-3.0-or-later
use super::Studio;
use crate::doc_view;
use concat_doc::model::{Color, Title};

fn poster(text: &str, look: i32, w: u32, h: u32) -> Title {
    let size = ((if matches!(look, 1) { 0.102 } else { 0.093 }) * f64::from(w)
        / f64::from(h.max(1)))
    .clamp(0.03, 0.09);
    let heavy = matches!(look, 1 | 2);
    Title {
        content: text.trim().to_string(),
        font_family: if heavy {
            "BK Heavy"
        } else if look == 4 {
            "Hanken Grotesk"
        } else {
            "BK Bold"
        }
        .into(),
        font_size: size,
        font_weight: if heavy {
            900.0
        } else if look == 4 {
            400.0
        } else {
            700.0
        },
        line_height: match look {
            1 => 1.25,
            3 => 1.58,
            _ => 1.38,
        },
        max_width: 0.90,
        stroke_width: match look {
            0 | 2 | 6 => size * 0.10,
            3 => size * 0.055,
            _ => 0.0,
        },
        stroke_color: match look {
            6 => Color::WHITE,
            2 => Color::rgb(16, 13, 11),
            _ => Color::BLACK,
        },
        color: match look {
            2 => Color::rgb(255, 224, 76),
            6 => Color::rgb(237, 48, 66),
            7 => Color::rgb(17, 17, 17),
            8 => Color::rgb(21, 21, 21),
            _ => Color::WHITE,
        },
        shadow: look == 4,
        plate: match look {
            5 => Some(Color {
                a: 204,
                ..Color::BLACK
            }),
            7 => Some(Color::rgb(255, 220, 69)),
            8 => Some(Color::WHITE),
            _ => None,
        },
        plate_padding_x: 0.018,
        plate_padding_y: 0.01,
        plate_radius: 0.009,
        ..Title::default()
    }
}

#[derive(Default)]
pub(super) struct Preview {
    fonts: Option<concat_text::Fonts>,
    loaded: std::collections::HashSet<String>,
}
impl Preview {
    pub fn paint(
        &mut self,
        studio: &Studio,
        text: &str,
        look: i32,
    ) -> Result<(Title, slint::Image), String> {
        let (w, h) = doc_view::frame_size(studio.doc());
        if text.trim().is_empty() {
            return Err("请先选择文案".into());
        }
        let mut title = poster(text, look, w, h);
        // Reject paragraphs that cannot fit even at minimum size before
        // shaping an entire book. The original stays editable in the list.
        let too_long = "文字超出画面，请精简文案或分段上屏";
        const MIN_SIZE: f64 = 0.018;
        if text.trim().lines().count() as f64 * MIN_SIZE * title.line_height > 0.80 {
            return Err(too_long.into());
        }
        let fonts = self.fonts.get_or_insert_with(concat_text::Fonts::new);
        if let Some((_, path)) = studio.installed_face(&title.font_family)
            && !self.loaded.contains(&path)
            && fonts.add_file(std::path::Path::new(&path))
        {
            self.loaded.insert(path);
        }
        let scale = 840.0 / f64::from(w.max(h).max(1));
        let width = (f64::from(w) * scale).round().max(1.0) as u32;
        let height = (f64::from(h) * scale).round().max(1.0) as u32;
        let estimate = (text.chars().count() as f64
            * MIN_SIZE
            * MIN_SIZE
            * title.line_height
            * f64::from(height))
            / f64::from(width);
        if estimate > 4.0 {
            return Err(too_long.into());
        }
        let mut frame = loop {
            let style = concat_host::titles::title_style(&title);
            let frame = concat_text::render_frame(fonts, &style, width, height)
                .map_err(|e| format!("预览失败，请缩短文案或更换样式。{e}"))?;
            // max_height is a minimum plate height, not a shrink-to-fit
            // constraint. Measure with the same layout engine as export.
            let ratio = (f64::from(frame.block_height) / (0.76 * f64::from(height)))
                .max(f64::from(frame.block_width) / (0.97 * f64::from(width)));
            if ratio <= 1.0 {
                break frame;
            }
            if title.font_size <= MIN_SIZE {
                return Err(too_long.into());
            }
            let smaller = (title.font_size / ratio.sqrt().max(1.07)).max(MIN_SIZE);
            title.stroke_width *= smaller / title.font_size;
            title.font_size = smaller;
        };
        // Match the vertical offset of the actual placed clip.
        let delta = ((0.095 * f64::from(height)).round() as usize * frame.width as usize * 4)
            .min(frame.rgba.len());
        frame.rgba.rotate_right(delta);
        frame.rgba[..delta].fill(0);
        let pixels = slint::SharedPixelBuffer::<slint::Rgba8Pixel>::clone_from_slice(
            &frame.rgba,
            frame.width,
            frame.height,
        );
        Ok((title, slint::Image::from_rgba8(pixels)))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn mobile_poster_looks_are_regular_editable_titles() {
        for i in 0..9 {
            let title = poster("第 1 天\n跑了 5.2 公里", i, 1080, 1920);
            assert_eq!(title.content, "第 1 天\n跑了 5.2 公里");
            assert_eq!(title.max_width, 0.90);
            assert_eq!(title.plate.is_some(), matches!(i, 5 | 7 | 8));
            assert_eq!(title.stroke_width > 0.0, matches!(i, 0 | 2 | 3 | 6));
            assert_eq!(title.shadow, i == 4);
        }
    }
}
