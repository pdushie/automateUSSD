/**
 * Generates Android launcher icons (square + round) at all required densities.
 * Design: dark-blue rounded background, white phone handset, *# badge.
 *
 * Run: node generate-icons.js
 */

const sharp = require('sharp');
const path  = require('path');
const fs    = require('fs');

// ── SVG template (designed at 192×192, scaled by sharp) ──────────────────────
function makeSvg(size, round) {
  const r   = round ? size / 2 : size * 0.22;   // corner radius
  const bg  = '#1a237e';                          // brand dark blue
  const acc = '#5c6bc0';                          // lighter indigo accent

  return `<svg xmlns="http://www.w3.org/2000/svg" width="${size}" height="${size}" viewBox="0 0 192 192">
  <!-- background -->
  <rect width="192" height="192" rx="${round ? 96 : 42}" ry="${round ? 96 : 42}" fill="${bg}"/>

  <!-- subtle gradient overlay -->
  <defs>
    <radialGradient id="grd" cx="35%" cy="30%" r="65%">
      <stop offset="0%" stop-color="#3949ab" stop-opacity="0.7"/>
      <stop offset="100%" stop-color="${bg}" stop-opacity="0"/>
    </radialGradient>
  </defs>
  <rect width="192" height="192" rx="${round ? 96 : 42}" ry="${round ? 96 : 42}" fill="url(#grd)"/>

  <!-- phone handset (centred, slightly raised) -->
  <g transform="translate(96,88)" fill="white">
    <!-- receiver body -->
    <path d="
      M-28,-42
      C-28,-42 -38,-32 -38,-20
      C-38,10 -10,44 18,52
      C30,56 38,48 42,42
      L30,26
      C26,20 18,22 14,26
      L10,30
      C4,26 -8,14 -12,8
      L-8,4
      C-4,0 -2,-8 -8,-14
      Z
    " />
  </g>

  <!-- *# badge (bottom-right) -->
  <rect x="112" y="126" width="58" height="42" rx="10" ry="10" fill="${acc}"/>
  <text x="141" y="155" font-family="monospace" font-size="22" font-weight="bold"
        fill="white" text-anchor="middle" letter-spacing="1">*#</text>
</svg>`;
}

// ── Output targets ────────────────────────────────────────────────────────────
const RES = 'd:\\projects_major\\UssdAutomator\\android\\app\\src\\main\\res';

const targets = [
  { dir: 'mipmap-mdpi',    size: 48  },
  { dir: 'mipmap-hdpi',    size: 72  },
  { dir: 'mipmap-xhdpi',   size: 96  },
  { dir: 'mipmap-xxhdpi',  size: 144 },
  { dir: 'mipmap-xxxhdpi', size: 192 },
];

async function generate() {
  for (const { dir, size } of targets) {
    const outDir = path.join(RES, dir);
    fs.mkdirSync(outDir, { recursive: true });

    // Square icon
    await sharp(Buffer.from(makeSvg(size, false)))
      .resize(size, size)
      .png()
      .toFile(path.join(outDir, 'ic_launcher.png'));

    // Round icon
    await sharp(Buffer.from(makeSvg(size, true)))
      .resize(size, size)
      .png()
      .toFile(path.join(outDir, 'ic_launcher_round.png'));

    console.log(`✓ ${dir}  ${size}×${size}`);
  }
  console.log('\nAll icons generated.');
}

generate().catch(err => { console.error(err); process.exit(1); });
