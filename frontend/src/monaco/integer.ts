const INTEGER = /(?<![\w.$])(0[xX][\da-fA-F_]+|\d[\d_]*)([lL]?)(?![\w.])/g;

/**
 * The other forms of the whole number at `column`, or null. The decompiler puts a space after a minus
 * that subtracts, so a minus right before the number is its sign.
 */
export function describeInteger(line: string, column: number): { start: number; end: number; text: string } | null {
  for (const match of line.matchAll(INTEGER)) {
    const negative = line[match.index - 1] === "-";
    const start = match.index + (negative ? 0 : 1);
    const end = match.index + 1 + match[0].length;
    if (column < start || column > end) continue;
    const magnitude = BigInt(match[1].replaceAll("_", ""));
    // The decimal and the hexadecimal form of a digit are the same.
    if (magnitude < 10n && !negative) return null;
    const bits = match[2] || magnitude > 0xffffffffn ? 64 : 32;
    const value = BigInt.asIntN(bits, negative ? -magnitude : magnitude);
    const raw = BigInt.asUintN(bits, value);
    const parts = [`\`${value}\` = \`0x${raw.toString(16).toUpperCase()}\``];
    // A color has at least a red part, and an index or a flag seldom takes that many bits.
    if (bits === 32 && raw > 0xffffn) {
      const rgb = `#${(raw & 0xffffffn).toString(16).padStart(6, "0")}`;
      const alpha = Number(raw >> 24n);
      parts.push(
        `<span style="background-color:${rgb};">&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;</span> \`${rgb}\`${alpha ? `, alpha ${Math.round((alpha / 255) * 100)}%` : ""}`,
      );
    }
    return { start, end, text: parts.join("\n\n") };
  }
  return null;
}
