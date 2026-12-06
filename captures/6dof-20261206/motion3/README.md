# Motion capture 3 — right-hand ring facing the locator — 2026-12-06

Runtime rc.108. The user held the right controller with the LED ring face toward the glasses
and moved it left/right and up/down. Both rings were confirmed face-on in a live check frame
(the left ring r≈80 px, the right ring r≈45 px), unlike the earlier edge-on attempts.

## Contents

| Path | Description |
| --- | --- |
| `hid_motion3.txt` | raw 128-byte HID reports, 27.3 MB, ~140 s at ~814 Hz |
| `frames/cam_<N>.y8` | camera0 raw Y8 |
| `frames/cam1_<N>.y8` | camera1 raw Y8 |

Frames are every 5th dumped frame (~1.1 s apart), 72 stereo pairs, frame numbers
`75220..80570`.

## Ring pixel motion (production circle fit, camera0)

| Ring | fitted frames | u range | v range | z range | r range |
| --- | --- | --- | --- | --- | --- |
| Large (r>62 px) | 45 / 72 | 395..601 (206 px) | 88..230 (142 px) | 0.13..0.18 m | 65..90 px |
| Small (r<62 px) | 9 / 72 | 420..528 (108 px) | 91..326 (235 px) | 0.20..0.44 m | 26..59 px |

The large ring has a continuous, large translation in both axes. The small ring is fitted less
often because part of its arc is still foreshortened, but its observed u/v excursions cover
both directions.

## Published optical replay (production absolute pipeline)

* L: x range 0.113 m, y range 0.184 m, z locked at -0.189 m.
* R: x range 0.030 m, y range 0.191 m, z locked at -0.230 m (65 / 72 frames tracked).

The up/down motion is followed by both hands. The large-ring translation is followed on the L
track; the small-ring horizontal component is present in the pixels but its sparse fixes leave
the R track holding between updates. The head-frame L/R label can differ from the physical
hand in this pose because the locator camera is yawed ~40 deg; the dataset keeps the raw
frames so the assignment can be re-derived offline.
