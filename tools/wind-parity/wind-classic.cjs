"use strict";

// Execute the actual released model. Input geometry, sample coordinates and
// byte ordering are shared with WindClassicParity.java.
const fs = require("node:fs");
const path = require("node:path");
const [modelPath, fixturePath, output] = process.argv.slice(2);
require(path.resolve(modelPath));
const wind = globalThis.SloiWindField;

function writeFloatArray(directory, filename, values) {
    const bytes = Buffer.alloc(values.length * 4);
    values.forEach((value, index) => bytes.writeFloatBE(value, index * 4));
    fs.writeFileSync(path.join(directory, filename), bytes);
}

function interior(grid, values) {
    const cells = [];
    for (let y = 1; y < grid.height - 1; y++) {
        for (let x = 1; x < grid.width - 1; x++) {
            cells.push(values[y * grid.width + x]);
        }
    }
    return cells;
}

for (const test of JSON.parse(fs.readFileSync(fixturePath, "utf8"))) {
    const dir = path.join(output, test.name);
    fs.mkdirSync(dir);
    const scene = wind.raster(test.grid, test.footprints);
    const field = wind.solve(scene, test.from, test.iterations);
    fs.writeFileSync(path.join(dir, "solid.b"), scene.solid);
    writeFloatArray(dir, "roofs.f", scene.roofs);
    // The original solver leaves an unused one-cell perimeter as zero when
    // buildings are present. It is outside the historical sampler's stencil.
    writeFloatArray(dir, "east.f", interior(test.grid, field.east));
    writeFloatArray(dir, "south.f", interior(test.grid, field.south));
    const sampleSize = 1 + 3 * 8;
    const samples = Buffer.alloc(test.grid.width * test.grid.height * test.offsets.length * sampleSize);
    let index = 0;
    for (let y = 0; y < test.grid.height; y++) {
        for (let x = 0; x < test.grid.width; x++) {
            for (const [dx, dy] of test.offsets) {
                const result = wind.sample(field, x + dx, y + dy);
                const status = !result ? 0 : result.blocked ? 1 : 2;
                samples.writeUInt8(status, index);
                if (status === 2) {
                    samples.writeDoubleBE(result.u, index + 1);
                    samples.writeDoubleBE(result.v, index + 9);
                    samples.writeDoubleBE(result.ratio, index + 17);
                }
                index += sampleSize;
            }
        }
    }
    fs.writeFileSync(path.join(dir, "samples.bin"), samples);
}
