# Changelog

Each version's section here becomes its notes on the [releases page](https://github.com/iandees/orthowalk/releases).

## 0.3

- The app ID is now `com.mapki.orthowalk`, matching the iPhone app. This version installs next to 0.2 or a copy you built earlier, as a separate app. You can remove the old one, but that deletes its saved source photos. Finished maps in `Download/OrthoWalk` should stay.

## 0.2

First version with a ready-made APK.

- Builds a live map of the ground from the camera as you walk.
- Pins for trees, building corners, path points and more, saved as GeoJSON.
- Finish matches overlapping photos and re-sighted pins to reduce tracking drift, then saves a GeoTIFF at 1 cm per pixel.
- Lines the map up with aerial imagery in the app, or on a computer with `tools/align.py`.
- Builds on Java 25 ([#2](https://github.com/iandees/orthowalk/issues/2)).
