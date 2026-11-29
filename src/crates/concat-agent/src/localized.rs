// SPDX-License-Identifier: AGPL-3.0-or-later
//! Single-pass locale interpolation shared by native approval presenters.

use std::fmt::Display;

/// Replace placeholders only in the original template, never in arguments.
pub fn format_message(text: &str, args: &[&dyn Display]) -> String {
    let values: Vec<String> = args.iter().map(|arg| arg.to_string()).collect();
    let mut out = String::with_capacity(text.len());
    let mut remaining = text;
    while let Some(open) = remaining.find('{') {
        out.push_str(&remaining[..open]);
        let suffix = &remaining[open + 1..];
        let digits = suffix.bytes().take_while(u8::is_ascii_digit).count();
        let canonical = digits > 0 && (digits == 1 || !suffix.starts_with('0'));
        let value = (canonical && suffix.as_bytes().get(digits) == Some(&b'}'))
            .then(|| suffix[..digits].parse::<usize>().ok())
            .flatten()
            .and_then(|index| values.get(index));
        if let Some(value) = value {
            out.push_str(value);
            remaining = &suffix[digits + 1..];
        } else {
            out.push('{');
            remaining = suffix;
        }
    }
    out.push_str(remaining);
    out
}
