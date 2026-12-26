import assert from "node:assert/strict";
import { test } from "node:test";
import { describeInteger } from "./integer.ts";

const at = (line, part) => describeInteger(line, line.indexOf(part) + 1);

test("a number shows its other forms", () => {
  assert.equal(at("int i = 255;", "255").text, "`255` = `0xFF`");
  assert.equal(at("int i = 0xFF;", "0xFF").text, "`255` = `0xFF`");
  assert.equal(at("long l = -1L;", "-1L").text, "`-1` = `0xFFFFFFFFFFFFFFFF`");
  assert.equal(at("return a - 16;", "16").text, "`16` = `0x10`");
});

test("a number of more than 16 bits shows its color", () => {
  assert.match(at("fill(-16711936);", "-1671").text, /`0xFF00FF00`[^]*#00ff00;[^]*alpha 100%/);
  assert.match(at("int c = 16733525;", "167").text, /`#ff5555`$/);
});

test("a digit, a fraction and a name are no numbers to show", () => {
  for (const [line, part] of [["i + 1", "1"], ["float f = 12.5F;", "12"], ["vec32 = x", "32"]]) {
    assert.equal(at(line, part), null, line);
  }
});
