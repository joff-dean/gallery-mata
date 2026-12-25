# Architecture

- `AlbumRepository` reads folders from `MediaStore` and decides which can receive files and which are mixed inboxes.
- `PhotoGrid`, `FolderPicker`, `ReviewAdapter` and `MainActivity` are the UI. There are no setup steps.
- `MediaMover` gets write approval, updates `RELATIVE_PATH` and journals each success.
- `FeatureStore` holds the embedding cache and the move journal. The journal drives undo, the recent-folder order, and which pictures are preferred as examples.
- `FeatureExtractor` computes a 512-value TinyCLIP embedding with ONNX Runtime. Screenshots also get Korean/Latin OCR; videos average three frames.
- `FaceFinder` detects faces with YuNet and describes each with a 128-value SFace vector (int8). Up to 4 per photo, 2 per video frame.
- `ClassifierEngine` picks up to 24 examples per folder and fills the cache in the background after each scan.
- `AlbumClassifier` is plain Java and does the matching.

## Matching

1. Subtract the mean embedding of all folders (with three or more folders), which every picture shares.
2. Score = 0.6 x mean of the three nearest examples + 0.4 x similarity to the folder centre. With text, 30% of the score is overlap of distinctive words.
   When the picture has faces, add the mean of its two best face matches in the folder. The common component of all face vectors is subtracted first.
3. Thresholds are learned per library: how well each folder's own pictures match when held out, and how high pictures score when their folder is pretended not to exist.
4. `HIGH` (preselected) also needs a margin over the second folder, and a folder that is reliable on its own pictures.

## Notes

- Face scoring was chosen on a real library (90 folders, 1,838 files). First choice correct: 724 without faces, 786 with faces counted only for folders detected as one person's, 822 with plain face scores everywhere, 845 with the common component removed.
- `tinyclip_vision.onnx` is the image half of `model_int8.onnx` from `onnx-community/TinyCLIP-ViT-8M-16-Text-3M-YFCC15M-ONNX` (MIT). Its one `ConvInteger` layer was rewritten from int8 to uint8 (weights and zero point + 128), because ONNX Runtime's CPU path lacks the int8 version. The output is otherwise unchanged by cutting the text half.
- Bump the `FeatureStore` version whenever the embedding model or its preprocessing changes.
- On 43 stock macOS pictures in 6 folders (leave-one-out, on the emulator) the right folder came first for 31, against 21 with MobileNetV3-Large.
- The debug signing key lives in `toolchain/android-home`. Losing it means users must uninstall before updating.
