package com.tarmi.mazut.ui

import androidx.compose.ui.graphics.Color
import com.tarmi.mazut.R

/**
 * Šest stemova onako kako ih korisnik vidi — ime, boja i ikona, preslikani sa
 * iOS `StemKind`-a (`Stem.swift`).
 *
 * `model` je indeks u izlazu modela (`NativeSeparator.STEM_NAMES`:
 * drums, bass, other, vocals, guitar, piano), a nabrajanje je u **redu
 * prikaza** sa iOS-a (vokal, bubnjevi, bas, gitara, klavir, ostalo). Dve
 * stvari se namerno ne mešaju: red modela je ugovor sa mrežom i ne sme da se
 * menja zbog izgleda, a red prikaza je izgled i ne sme da pomera kanale.
 *
 * Boje su iOS-ove sistemske boje u tamnom režimu (SwiftUI `.pink`, `.orange`,
 * `.purple`, `.red`, `.teal`, `.blue`), upisane brojem jer Android nema te
 * dinamičke boje.
 */
enum class StemKind(
    val label: String,
    val model: Int,
    val color: Color,
    val icon: Int,
) {
    VOCALS("Vocals", 3, Color(0xFFFF375F), R.drawable.ic_stem_vocals),
    DRUMS("Drums", 0, Color(0xFFFF9F0A), R.drawable.ic_stem_drums),
    BASS("Bass", 1, Color(0xFFBF5AF2), R.drawable.ic_stem_bass),
    GUITAR("Guitar", 4, Color(0xFFFF453A), R.drawable.ic_stem_guitar),
    PIANO("Piano", 5, Color(0xFF40C8E0), R.drawable.ic_stem_piano),
    OTHER("Other", 2, Color(0xFF0A84FF), R.drawable.ic_stem_other);
}
