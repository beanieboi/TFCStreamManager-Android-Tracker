# C920 vs. WP5 (2026-11-30)

A Logitech C920 hangs over the table next to tracker2 (192.168.1.228, home side), looking at the
same end. Stills from both, same moment:

| C920, 1920×1080 | WP5 tracker2, 1280×960 |
|---|---|
| ![C920](camera-comparison/c920_1920x1080.jpg) | ![WP5](camera-comparison/wp5_tracker2.jpg) |

## Settings at capture

- **C920**: auto exposure, no zoom, widest view; sees the whole table plus floor around it.
- **WP5**: 3.00× zoom, manual 6.0 ms ISO 400, focus on counters, frame rotated 180°. Reading
  goals 0, sets 2, timeouts 2 at 0.92 confidence.

## Findings

- **Pixels on the counters**: a counter cube is ~15–18 px wide on the C920 at 1080p, ~35–40 px on
  the WP5. The C920 puts less than half the resolution where it matters.
- **Exposure**: the C920 image is brighter and more even (auto exposure). The WP5 frames are
  darker and a little soft, but the reader copes with that.
- **Coverage**: the C920 sees the ball, rods and both ends at once; the WP5 only sees its own goal
  end. Useful if the C920 is ever meant for something other than counters.
- To compare fairly for counter reading, the C920 would need to be closer to the counters or
  zoomed digitally (the C920 has no optical zoom).

## Capturing

The C920 is device 1 under AVFoundation. Its modes are 640×480, 1280×720, 1920×1080 (and a few
others) at 15 or 30 fps, raw only (`uyvy422`, `yuyv422`, `nv12`, ...).

```fish
nix shell nixpkgs#ffmpeg -c ffmpeg -f avfoundation -pixel_format uyvy422 -framerate 30 \
    -video_size 1920x1080 -i "1:none" -frames:v 60 -update 1 -q:v 2 c920.jpg
```

- Streams 60 frames (~2 s) so auto exposure settles; only the last frame is written.
- Use `-frames:v`, not `-t`: with `-t` the 1080p capture hung at 100% CPU and never stopped.
- `-framerate 15` is refused ("not supported by the device") even though the mode list shows 15;
  30 works.

WP5 stills come from the debug page: `curl -o wp5.jpg http://<ip>:8081/frame.jpg`
(state with `/state`).
