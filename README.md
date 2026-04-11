# Iron Man Tactical HUD

A WebXR Iron Man / J.A.R.V.I.S.-style tactical heads-up display built as a single self-contained HTML file. Works in desktop browsers with mouse-drag look controls and in immersive VR on Meta Quest 3 (or any WebXR-compatible headset).

![Tech](https://img.shields.io/badge/Three.js-r160-blue) ![WebXR](https://img.shields.io/badge/WebXR-Immersive--VR-green) ![Zero Dependencies](https://img.shields.io/badge/build-zero--step-brightgreen)

## Features

### HUD Panels (curved, camera-locked)
- **Top bar** - Suit designation (MARK LXXXV), speed, Mach, altitude, G-force, GPS coordinates, bearing, live clock
- **Left stack** - 8 system status bars (ARC reactor, shields, weapons, O2, thrusters, comms, nano reserve) + 3 circular gauges
- **Right stack** - Threat radar with rotating sweep, blips, range rings, threat list, and compass heading strip
- **Bottom bar** - Segmented repulsor charge bar, cycling weapon selector, JARVIS uplink status
- **Bio panel** - Heart rate gauge, EKG waveform, SpO2, core/suit temperature, DNA helix visualization
- **Comms panel** - Signal strength gauge, 5 named comm channels, animated frequency spectrum

### Center Reticle
- Concentric rings with tick marks, hexagonal inner pattern
- Rotating/counter-rotating dashed scan arcs
- Crosshair lines with hash marks and corner brackets
- Cardinal degree labels (000/090/180/270)

### Targeting System
- **Lock-on** - Aim the reticle at a threat bracket to begin locking (progressive animation with closing diamonds, sweep arc, color shift cyan to red)
- **Missile fire** - "MISSILE LOCKED" flashes, then a missile launches with exhaust glow on an arcing trajectory
- **Explosion** - Expanding wireframe rings, particle burst, "TARGET DESTROYED" confirmation
- **Infinite waves** - Destroy all 3 targets and 3 more spawn at random positions

### Compass Strip
- CoD-style horizontal compass above the bottom bar showing 180 degrees of heading
- Cardinal labels (N/NE/E/SE/S/SW/W/NW), degree ticks every 5 degrees
- Threat chevrons slide along the compass at their real-world bearing
- Edge fade and center heading readout

### World Space
- 3 floating red targeting brackets (billboard sprites) with distance/type labels
- 1200 ambient particles for depth
- Wireframe structures in the distance
- Grid floor

### Visual Style
- Dark cyan (#00d4ff) Iron Man / J.A.R.V.I.S. aesthetic
- Scanline overlay, vignette
- Corner bracket accents on all panels
- Monospace font throughout (Share Tech Mono)
- All HUD panels curve toward the user on a cylindrical surface

## Running Locally

No build step, no dependencies to install. Just serve the HTML file:

```bash
# Option 1: npx (Node.js)
npx serve .

# Option 2: Python
python -m http.server 8000

# Option 3: PHP
php -S localhost:8000
```

Then open `http://localhost:8000/ironman-hud.html` in Chrome.

> **Note:** The file must be served over HTTP (not opened as `file://`) because it uses ES module imports from CDN.

### Desktop Preview
Click **DESKTOP PREVIEW** on the splash screen. Click and drag to look around. Aim the center reticle at the red threat brackets to lock on and fire.

### VR Mode
On a WebXR-compatible device (Meta Quest 3, etc.), click **ENTER VR**. The HUD panels wrap around your field of view at a comfortable distance. Look at threats to lock on.

## Tech Stack

| Component | Technology |
|-----------|-----------|
| 3D engine | [Three.js r160](https://threejs.org/) via CDN |
| VR | WebXR API (`immersive-vr` session) |
| HUD textures | Canvas 2D API |
| Curved panels | Custom bent PlaneGeometry |
| Font | [Share Tech Mono](https://fonts.google.com/specimen/Share+Tech+Mono) via Google Fonts |
| Build step | None - single HTML file |

## Deployment

### GitHub Pages

This project is deployed at: **https://jposn3r.github.io/iron-man-hud/ironman-hud.html**

To deploy your own fork:

1. Fork this repository
2. Go to **Settings > Pages**
3. Under "Source", select **Deploy from a branch**
4. Select the `main` branch and `/ (root)` folder
5. Click **Save**
6. Your site will be live at `https://<username>.github.io/iron-man-hud/ironman-hud.html`

### Other Hosting

Since this is a single static HTML file, it can be deployed anywhere that serves static files:

- **Netlify** - Drag and drop the file
- **Vercel** - `vercel deploy`
- **Cloudflare Pages** - Connect your repo
- **Any web server** - Just copy `ironman-hud.html` to the document root

## Project Structure

```
iron-man-hud/
  ironman-hud.html   # The entire application - single file, no dependencies
  README.md          # This file
```

## Next Steps

- **Hand tracking** - Use WebXR Hand Input API to fire missiles with hand gestures
- **Spatial audio** - Add 3D positional audio for missile launch, lock-on tones, and explosions
- **Haptic feedback** - Vibrate Quest controllers on lock and fire events
- **Moving targets** - Animate threats along flight paths instead of static positions
- **Multiplayer** - WebRTC peer connections for shared threat data
- **Voice commands** - Web Speech API for "JARVIS, target that hostile"
- **Performance HUD** - FPS counter, draw call stats for VR optimization

## License

MIT
