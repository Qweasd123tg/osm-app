import assert from "node:assert/strict";
import "../app/src/main/assets/bookmark-style.js";
import "../app/src/main/assets/saved-places.js";

const { normalize, color, ink } = globalThis.SloiBookmarkStyle;
const [blue, violet] = globalThis.SloiSavedPlaces.palette;

assert.equal(normalize(), undefined);
assert.equal(normalize({}), undefined);
assert.equal(normalize({ icon: "constructor", color: "#123456", text: " " }), undefined);
assert.equal(normalize([]), undefined);
assert.deepEqual(normalize({ icon: "home", color: violet }), { icon: "home", color: violet });
assert.deepEqual(normalize({ text: "БЦ", icon: "home" }), { text: "БЦ" });

const emoji = "👨‍👩‍👧‍👦🇷🇺🚴🏽‍♀️🍵";
assert.deepEqual(normalize({ text: emoji + "X" }), { text: emoji });
assert.deepEqual(normalize({ text: "\u202Ex\u2066\u0001 y" }), { text: "x y" });
assert.deepEqual(normalize({ text: "12345678" }), { text: "1234" });
assert.deepEqual(normalize({ text: "🚴\uD800" }), { text: "🚴" });
assert.deepEqual(normalize({ text: "a" + "\u0301".repeat(1024), icon: "favorite" }), { icon: "favorite" });

assert.equal(color(undefined, violet), violet);
assert.equal(color({ color: blue }, violet), blue);
assert.equal(color({ color: "#abcabc" }, null), blue);
for (const shade of globalThis.SloiSavedPlaces.palette) {
  assert(["#fff", "#16181c"].includes(ink(shade)));
}

console.log("Bookmark appearance normalization OK");
