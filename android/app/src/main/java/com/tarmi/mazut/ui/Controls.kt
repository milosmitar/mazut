package com.tarmi.mazut.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tarmi.mazut.R
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect

/**
 * Delovi koje dele svi tabovi — Android parnjaci iOS `TabHeader`, segmentnog
 * birača i tankog klizača, plus donja traka (Material 3, ne iOS kapsula).
 */

/** Bočna margina sadržaja tabova (iOS `listSideInset`). */
val TabSide = 18.dp

/** Visina donje trake (M3 `NavigationBar`), bez sistemske navigacione trake ispod nje. */
val TabBarHeight = 80.dp

/**
 * Koliko donja traka (sa sistemskom navigacionom ispod nje) pokriva dno taba.
 * Tabovi se crtaju **ispod** providne trake, pa svaka lista ovoliko dodaje na
 * kraj (da poslednji red može da izađe iznad trake), a dugme prikovano za dno
 * ovoliko se podiže. 0 tamo gde trake nema (plejer).
 */
val LocalBottomInset = compositionLocalOf { 0.dp }

/**
 * Zaglavlje korena taba — iOS `tabHeader`: veliki podebljan naslov levo,
 * dugmad desno, **u istom redu**.
 */
@Composable
fun TabHeader(title: String, trailing: @Composable RowScope.() -> Unit = {}) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = TabSide, end = TabSide - 8.dp, top = 8.dp, bottom = 4.dp)
            .heightIn(min = 44.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            fontSize = 34.sp, fontWeight = FontWeight.Bold, color = Color.White,
            maxLines = 1, modifier = Modifier.weight(1f),
        )
        trailing()
    }
}

/**
 * Zaglavlje ekrana unutar taba (detalj plejliste, izvođač) — iOS inline
 * navigaciona traka: strelica natrag, naslov u sredini, dugmad desno.
 */
@Composable
fun SubHeader(
    title: String,
    onBack: () -> Unit,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    Box(Modifier.fillMaxWidth().height(48.dp)) {
        IconButton(onClick = onBack, modifier = Modifier.align(Alignment.CenterStart)) {
            Icon(
                painterResource(R.drawable.ic_chevron_left), contentDescription = "Back",
                tint = MazutRed, modifier = Modifier.size(22.dp),
            )
        }
        Text(
            title,
            fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Color.White,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.align(Alignment.Center).padding(horizontal = 96.dp),
        )
        Row(
            Modifier.align(Alignment.CenterEnd).padding(end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = trailing,
        )
    }
}

/** Natpis odeljka u listi (iOS `Section("…")` zaglavlje). */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        fontSize = 13.sp, color = MazutSecondary, letterSpacing = 0.4.sp,
        modifier = modifier.padding(start = TabSide, end = TabSide, top = 16.dp, bottom = 6.dp),
    )
}

/** Jedna stavka trake sa tabovima. */
class TabItem(val label: String, @DrawableRes val icon: Int)

/**
 * Donja traka — Material 3 `NavigationBar` (Android-ova sopstvena, umesto iOS
 * kapsule): puna širina, izabrani tab dobija pilulu iza ikonice, a sistemsku
 * navigacionu traku `NavigationBar` sam uračuna (`windowInsets`).
 *
 * Providna sa zamućenjem onoga što je iza nje, kao sistemske površine na
 * Androidu 12+: Haze zamućuje `hazeSource` (tapet + tab) ispod trake i preko
 * toga stavi blagu belu boju (mlečno staklo). Na API < 31 nema zamućenja, pa ostaje samo
 * gušća providna boja (`fallbackTint`) da tekst iza ne smeta natpisima.
 */
@Composable
fun NativeTabBar(
    items: List<TabItem>,
    selected: Int,
    onSelect: (Int) -> Unit,
    haze: HazeState,
    modifier: Modifier = Modifier,
) {
    NavigationBar(
        modifier = modifier.hazeEffect(haze, BAR_HAZE),
        containerColor = Color.Transparent,
        tonalElevation = 0.dp,
    ) {
        items.forEachIndexed { i, item ->
            NavigationBarItem(
                selected = i == selected,
                onClick = { onSelect(i) },
                icon = { Icon(painterResource(item.icon), contentDescription = null, modifier = Modifier.size(24.dp)) },
                label = { Text(item.label, fontSize = 12.sp, fontWeight = FontWeight.Medium) },
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = Color.White,
                    selectedTextColor = Color.White,
                    indicatorColor = MazutRed,
                    unselectedIconColor = MazutSecondary,
                    unselectedTextColor = MazutSecondary,
                ),
            )
        }
    }
}

private val BAR_HAZE = HazeStyle(
    backgroundColor = MazutBackground,
    // Mlečno staklo: blago bela umesto tamne, kao iOS materijal — traka je
    // malo svetlija od onoga iza nje, pa se vidi i preko tamnog tapeta.
    tint = HazeTint(Color.White.copy(alpha = 0.07f)),
    blurRadius = 40.dp,
    noiseFactor = 0.04f,
    fallbackTint = HazeTint(Color(0xFF1E1C20).copy(alpha = 0.92f)),
)

/**
 * Segmentni birač — iOS `.pickerStyle(.segmented)`: siva kapsula, izabrani
 * segment kao svetlija pločica u njoj.
 */
@Composable
fun <T> Segmented(
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    label: @Composable (T, Boolean) -> Unit,
) {
    val outer = RoundedCornerShape(9.dp)
    Row(
        modifier
            .fillMaxWidth()
            .height(34.dp)
            .clip(outer)
            .background(Color(0x3D767680))
            .padding(2.dp),
    ) {
        options.forEach { option ->
            val on = option == selected
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .then(
                        if (on) Modifier.shadow(2.dp, RoundedCornerShape(7.dp))
                            .background(Color(0xFF636366), RoundedCornerShape(7.dp))
                        else Modifier
                    )
                    .clip(RoundedCornerShape(7.dp))
                    .clickable(enabled = enabled) { onSelect(option) },
                contentAlignment = Alignment.Center,
            ) { label(option, on) }
        }
    }
}

/**
 * Tanak klizač sa okruglim belim klizačem — iOS `Slider`. Podrazumevani M3
 * klizač je debela traka sa pravougaonim klizačem, pa su oba ovde ručno
 * nacrtana. Dodirna visina (48 dp) ostaje M3-ova.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MazutSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    color: Color,
    modifier: Modifier = Modifier,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    thumbSize: Dp = 18.dp,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    Slider(
        value = value,
        onValueChange = onValueChange,
        onValueChangeFinished = onValueChangeFinished,
        valueRange = valueRange,
        modifier = modifier,
        thumb = {
            Box(
                Modifier
                    .size(thumbSize)
                    .shadow(2.dp, CircleShape)
                    .background(Color.White, CircleShape)
            )
        },
        track = { state ->
            val span = state.valueRange.endInclusive - state.valueRange.start
            val fraction =
                if (span <= 0f) 0f
                else ((state.value - state.valueRange.start) / span).coerceIn(0f, 1f)
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.18f))
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(fraction)
                        .fillMaxHeight()
                        .clip(CircleShape)
                        .background(color)
                )
            }
        },
    )
}

/** Puno crveno dugme u obliku kapsule (iOS `.borderedProminent`). */
@Composable
fun ProminentButton(
    text: String,
    @DrawableRes icon: Int?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    color: Color = MazutRed,
    fontSize: Int = 17,
) {
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(containerColor = color),
        shape = RoundedCornerShape(24.dp),
        modifier = modifier,
    ) {
        if (icon != null) {
            Icon(painterResource(icon), null, Modifier.size(18.dp), tint = Color.White)
            Spacer(Modifier.width(8.dp))
        }
        Text(text, fontWeight = FontWeight.SemiBold, color = Color.White, fontSize = fontSize.sp)
    }
}

/** Polje za unos imena u dijalozima (plejlista, izvođač). */
@Composable
fun NameField(value: String, onChange: (String) -> Unit, placeholder: String, modifier: Modifier = Modifier) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        placeholder = { Text(placeholder) },
        singleLine = true,
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = MazutRed,
            cursorColor = MazutRed,
        ),
        modifier = modifier,
    )
}
