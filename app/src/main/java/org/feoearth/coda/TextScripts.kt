// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

/** Script keys are compared within one text only. U+ values outside the lyric scripts
 * retain their block identity on Marshmallow so unrelated writing systems stay distinct. */
internal fun scriptName(codePoint: Int): String {
    if (android.os.Build.VERSION.SDK_INT >= 24) return Character.UnicodeScript.of(codePoint).name
    return when (codePoint) {
        in 0x41..0x5a, in 0x61..0x7a, in 0xc0..0x24f, in 0x1e00..0x1eff,
        in 0xff21..0xff3a, in 0xff41..0xff5a -> "LATIN"
        in 0x3400..0x4dbf, in 0x4e00..0x9fff, in 0xf900..0xfaff,
        in 0x20000..0x2fa1f, in 0x30000..0x323af -> "HAN"
        in 0x3040..0x309f -> "HIRAGANA"
        in 0x30a0..0x30ff, in 0x31f0..0x31ff, in 0xff66..0xff9d -> "KATAKANA"
        in 0x1100..0x11ff, in 0x3130..0x318f, in 0xac00..0xd7ff, in 0xa960..0xa97f -> "HANGUL"
        in 0x3100..0x312f, in 0x31a0..0x31bf -> "BOPOMOFO"
        else -> Character.UnicodeBlock.of(codePoint)?.toString() ?: "UNKNOWN"
    }
}
