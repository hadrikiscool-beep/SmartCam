# SmartCam

An Android camera that coaches you to a better photo. Point it at a scene and it:

1. **scans** the view and picks the best photo hiding in it,
2. shows an **arrow** ("Move left") that becomes a **check mark** when you get there,
3. **zooms in** by itself,
4. asks for **small corrections** (a little up, rotate clockwise) until the shot is **Perfect**.

Choose a principle to aim for: rule of thirds, symmetry, negative space, leading lines, emphasis,
pattern, balance or golden ratio. Auto picks one if the scene suggests it. **Auto look** sets the
camera's exposure and grades contrast, colour and warmth; the viewfinder shows what gets saved.
**Auto shutter** takes the photo when it is perfect. Everything runs on the phone.

## Cameras

- **Standard** is the phone's own camera, with Auto look.
- **Real** aims for the colours your eyes see. Tap anything that looks wrong, set its true colour on
  the wheel, and the camera learns: similar colours follow, others stay. Teaching it about something
  white or grey removes the tint of the light from everything.
- **Sunday, Attic, Golden 200, Seaside, Slide, Cinema 800, Party, Instant, Toy, Digicam, Silver** are
  old cameras. They set the sensor's exposure, and most lock its white balance to daylight as film is,
  then add light glow, film response, grain, dark corners, dust, light leaks and a date.

## Build

Open the folder in Android Studio and press Run, or:

```bash
./gradlew :app:assembleDebug
```

Needs Android 10 or newer.

## How it is put together

| Part | What it does |
| --- | --- |
| `engine/` | The smart camera engine, plain Kotlin with no Android in it, so it is tested on a computer |
| `engine/.../Coach.kt` | The steps from scan to perfect |
| `engine/.../Planner.kt` | Scores candidate framings: trained network + principle geometry (`CompositionRules.kt`) |
| `engine/.../MotionTracker.kt` | Follows the target as the phone moves |
| `engine/.../Look.kt` | Auto look |
| `engine/.../Film.kt` | The old cameras: add an entry here to make a new one |
| `engine/.../ColorMatch.kt` | What the Real camera has learnt |
| `engine/.../Darkroom.kt` | Develops saved photos, and draws dust and the date |
| `app/src/main/assets/*.frag` | The same development on the GPU, for the live viewfinder |
| `app/` | CameraX, sensors and the interface |
| `training/` | Trains the two networks in `app/src/main/assets/` |

## Training

The networks learn from professional photos in the
[Unsplash Lite dataset](https://unsplash.com/data), and nobody has to rate anything:

- **Framing:** the photographer chose the framing, so a random crop of the photo is nearly always worse.
- **Principles:** people filed these photos into collections named "Symmetry", "Minimalism", "Leading lines" and so on.
- **Look:** a finished photo is spoiled by a known amount, and the network learns to undo it.

Rule of thirds, golden ratio and balance have no such labels, so those are geometry only.

```bash
cd training
pip install -r requirements.txt
python prepare.py
python train_composition.py
python train_look.py
```

`calibrate.py` runs at the end of framing training; run it alone to refresh the engine's score tables.
Results on photos held out of training are in `training/metrics_*.json`. The dataset's terms allow
training on the photos but not redistributing them, so they are not in this repository.

## Tests

```bash
./gradlew :engine:test :app:testDebugUnitTest
```

To compare the live viewfinder with saved photos, pixel by pixel (needs Node and Playwright):

```bash
./gradlew :engine:test --tests '*FilmTest*' -Pphoto=/photo.jpg -Pshots=/tmp/films
```

```bash
node tools/shader_check.js /tmp/films
```

To watch a simulated user follow the coach around your own photos, add `-Pscenes=/folder/of/jpgs`.
