# Android Chinese captions R4 phone-test checkpoint

Baseline: abd8e4f6 (legacy assistant parity). Existing Whisper recognition
and editor placement/undo remain available.
- Timestamped Paraformer and CT-Transformer via pinned Sherpa-ONNX 1.12.20.
  Individually verified weights and vocabulary: 318,966,172 bytes.
- Original source audio, bounded speech windows, actual token starts;
  token ends are bounded estimates when not supplied by the model.
  Punctuation must preserve lexical content; short final fragments merge
  only within width/time/gap limits and never discard recognized words.
- Chinese/English/auto supported by the new model; other languages retain
  the previous recognizers. ModelScope remains the general preference;
  exact matching conversions use the pinned verified sources.
- Assistant startup distinguishes unknown model catalogue, connecting,
  confirmed empty catalogue and actual failure.
- Real Android runtime recognized two public WAV samples with timestamps.
  In the complete editor, verified fixture weights were revalidated by
  the app download/cache workflow. The app recognized three Chinese cues,
  added them to one caption track and saved/reopened the real project.
- Eleven segmentation tests passed, and both real recognition results
  passed updated segmentation checks. Evidence directory:
  D:/BK-CAT-chinese-captions-evidence-20261201.
- Internal test only. Fresh device network download, physical ARM phone
  performance/thermals, long clips and public release acceptance remain open.
