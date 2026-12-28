# OrthoWalk

Android app that builds a live orthomosaic of the ground as you walk, for tracing in OpenStreetMap.

## Install

On an Android 11 or later phone that [supports ARCore](https://developers.google.com/ar/devices),
download the APK from the [latest release](https://github.com/iandees/orthowalk/releases/latest) and
open it. Android will ask you to allow installs from your browser.

## Use

1. Tap the pink button and hold the phone out, tilted 30-45° forward of straight down. That covers
   a wider strip than pointing straight down and keeps your feet out of the picture.
2. Walk slowly. The top view tints captured ground (orange = oblique view, green = good view). The
   bottom view is the mosaic itself, heading up; pinch to zoom.
3. Optional: choose a pin type at the bottom left, then tap either view to drop a pin (tree, building corner, path point...). For distant things,
   step sideways and drag the pin back onto the target in the camera view; each sighting from a new
   angle narrows the position. Dragging in the map view places it directly.
4. **Finish** writes a GeoTIFF (EPSG:3857, 1 cm/px) to `Download/OrthoWalk`, plus pins as
   GeoJSON, which JOSM and iD can both load.

5. **Line up with imagery** shows the map over Esri World Imagery. Drag it, twist with two fingers
   and pinch to zoom until fixed things on the ground match, then **Save**. This writes `-aligned`
   copies of the GeoTIFF and pins. Between captures, **Line up** reopens the last map.

Position comes from phone GPS, so expect an offset that can exceed 10 m, and possibly a few degrees
of rotation. Lining up with imagery is what fixes it, though imagery can be off by a few metres
itself. Loading imagery tells Esri the area you are viewing.

The same can be done on a computer (needs GDAL):

    uv run tools/align.py orthowalk-*.tif orthowalk-*-pins.geojson

To serve the result as tiles for iD or JOSM:

    gdal2tiles.py --xyz -z 16-24 orthowalk-*.tif tiles
    cd tiles && uv run python -m http.server 8000

then add `http://localhost:8000/{z}/{x}/{y}.png` as custom imagery.

## How it works

- ARCore tracks the camera. A plane is fitted to ARCore depth points to follow the local ground.
- `Mosaic.kt` projects camera frames onto 5.12 m GPU tiles. The depth buffer stores view quality, so
  each pixel keeps its most vertical view.
- `SurfaceMesh.kt` turns each frame's depth map into a surface viewed from directly above, so raised
  objects land at their true position. Ground hidden behind them stays empty until seen from another
  side. Points within depth noise (about 6 cm) of the ground snap to the plane to keep it sharp.
- `GeoAligner.kt` fits the AR track to raw GNSS fixes with the compass as a rotation prior. Google's
  Geospatial API is deliberately not used: its positions derive from Street View data, which is a
  licensing problem for OSM.
- At Finish, `Refiner.kt` and `PoseGraph.kt` match overlapping photos to take out tracking drift,
  then redraw the map. A pin sighted again later counts too: moving it back onto its target tells
  the solver how far tracking drifted. A move made within 20 s, or of more than 1 m, does not.
- Source photos, depth maps, camera poses and GPS logs are kept in
  `Android/data/com.mapki.orthowalk/files/captures/<time>/` for reprocessing.

## Build

    ./gradlew installDebug            # needs JDK 17 to 25 and the Android SDK
    ./gradlew testDebugUnitTest       # geometry and GeoTIFF tests

To release, add a section to [CHANGELOG.md](CHANGELOG.md) and push a matching tag, such as `v0.4`.
GitHub Actions then builds a signed APK and publishes it with those notes.

## Contributing

Bug reports and pull requests are welcome. For stitching problems, include your phone model and a
screenshot of the map. Check images and pins for anything private, including your location, before
posting them.

Much of this app was written with AI help (Claude Code).

## License

MIT. See [LICENSE](LICENSE).
