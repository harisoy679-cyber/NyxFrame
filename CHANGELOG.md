# Changelog

## [3.5.1] - 2026-12-23
### Fixed
- Added AndroidX ExifInterface dependency and import for DNG orientation metadata.
- Guarded camera selection and output-size lookup.
- Read RAW_SENSOR planes using rowStride and pixelStride.
- Posted camera state and capture progress updates to the main thread.
- Improved camera, session, image, and legacy output-directory cleanup.
- Corrected README feature claims and documented current limitations.

## [3.5.0]
- Camera2 astrophotography interface and initial RAW/JPEG capture workflow.
