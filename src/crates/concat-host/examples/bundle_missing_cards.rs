// SPDX-License-Identifier: AGPL-3.0-or-later
//! Generate only missing built-in picture cards using the production renderer.
//! Existing bundled resources are never modified by this tool. Review the
//! output and copy the generated files into the desktop bundle explicitly.

use concat_effects::Catalogue;
use concat_host::cards::{self, Card, Painter};
use concat_render::WgpuCompositor;
use std::path::PathBuf;

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let mut args = std::env::args_os().skip(1);
    let bundled = PathBuf::from(args.next().ok_or("expected bundled card directory")?);
    let output = PathBuf::from(args.next().ok_or("expected new output directory")?);
    if args.next().is_some() || !bundled.is_dir() || output.exists() {
        return Err("expected existing bundle and nonexistent output directory".into());
    }
    let catalogue = Catalogue::builtin();
    let missing = catalogue
        .packages()
        .filter(|package| {
            package.kind().is_visual()
                && package.id() != "concat.adjust"
                && !bundled.join(format!("{}.jpg", package.id())).is_file()
        })
        .map(|package| {
            let id = package.id();
            if !id
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b == b'.' || b == b'-' || b == b'_')
            {
                return Err(format!("unsafe card identifier: {id}"));
            }
            Card::of(catalogue, package, &output)
                .ok_or_else(|| format!("missing renderer for built-in package {id}"))
        })
        .collect::<Result<Vec<_>, _>>()?;
    println!("missing count: {}", missing.len());
    for card in &missing {
        println!("missing: {}", card.id);
    }
    if missing.is_empty() {
        return Ok(());
    }
    std::fs::create_dir(&output)?;
    let compositor = WgpuCompositor::new().ok_or("no production compositor available")?;
    if compositor.on_software_adapter() {
        return Err("hardware compositor required for bundled effect cards".into());
    }
    let still = cards::still_in(&output)?;
    let mut painter = Painter::new(compositor, &still, cards::WIDTH, cards::HEIGHT)?;
    for card in &missing {
        let path = output.join(format!("{}.jpg", card.id));
        if path.exists() {
            return Err(format!("refusing to overwrite {}", path.display()).into());
        }
        painter.draw_to(card, &path)?;
        if std::fs::metadata(&path)?.len() == 0 {
            return Err(format!("empty rendered card: {}", card.id).into());
        }
        println!("generated: {} {}", card.id, path.display());
    }
    println!("generated count: {}", missing.len());
    Ok(())
}
