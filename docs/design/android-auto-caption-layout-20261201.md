# Automatic subtitle presentation (Android)

Baseline: 771af605, verified local timed Chinese captions. This change is
presentation and caption layout, not replacement of the recognition model.

- New automatic subtitles only: clean sentence punctuation before the
  review screen, collapse each internal separator run to one space and
  trim it at either end. Preserve decimal values, meaningful numeric
  grouping, dates, times, numeric ranges, percentages, units and Latin
  contractions. Keep the original recognition text independently on each
  placed clip as captionSourceText. User edits are not cleaned a second time.
- The optional captionLayout field marks new generated captions. Legacy
  project files, normal title clips, manual text and SRT import use the
  previous behavior. Absent fields are not written into older documents.
- Bundled Chinese sans-serif, white, medium weight, dark fine outline,
  1.25 line spacing. Default sizes 4/5/6.5% of the frame's short edge.
  Landscape side margin 12.5% each, portrait/square 8% each; reserve
  additional outline/shadow room inside the safe area.
- Shape and measure with the existing native painter. First try one line,
  then choose balanced legal Unicode breaks with semantic spaces favored
  and number-unit / grammatical splits penalized. Max 16 full-width
  equivalents per line, two lines per newly placed automatic cue.
  Bottom expands upward, top downward; middle remains centered.
- Timed local model uses a conservative 22-equivalent cue budget and
  real token starts to split long speech; no invented character timing.
  Preflight all generated cues against real font metrics and frame size
  before a single undoable placement operation. On overflow preserve
  review text and identify the cue. Coarse old recognizers or unusually
  long corrected text may require user correction; do not fabricate time.
- Once a user deliberately edits an existing caption to overlong text or
  chooses an extreme size, paint the full text instead of dropping it,
  even if it needs additional lines. This exceptional manual behavior is
  not a promise of a strict two-line limit for arbitrary user input.
- Actual preview and export use the same painter, and cache keys include
  the new profile. Temporary editable text input is not the export renderer.
- Tests: pure text cleanup, numeric preservation, timestamp segmentation,
  real rendered image pixel margins/centering/preview-export parity,
  bottom baseline, legacy model serialization, atomic overflow preflight.
- No external release or migration is authorized.

Host text and project tests: 85 + 319 passed. Display cleanup: 23;
timed segmentation: 11. Android Kotlin compile passed before final review.
Phone build and full editor/export verification are separate gates.
