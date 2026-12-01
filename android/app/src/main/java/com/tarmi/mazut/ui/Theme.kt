package com.tarmi.mazut.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.tarmi.mazut.R

/**
 * Paleta i pozadina, preslikane sa iOS-a (`Assets.xcassets`, `TabBackground`,
 * `ContentView`), da dva izdanja iste aplikacije izgledaju kao jedno.
 *
 * Boje nisu „slične“ nego iste: `mazut_red` je sRGB (0.627, 0.020, 0.000) iz
 * iOS kataloga, a pozadina ekrana #121014 je ono što već stoji u `themes.xml`
 * (tu je da nema belog bleska pre prvog kadra, pa se dve vrednosti ne smeju
 * razići).
 */
val MazutRed = Color(0xFFA00500)
val MazutBackground = Color(0xFF121014)

/** Sekundarni tekst — iOS `.secondary` na tamnoj podlozi. */
val MazutSecondary = Color(0x99EBEBF5)
/** Treći nivo (prazni stem, „— nema“). */
val MazutTertiary = Color(0x4DEBEBF5)
/** Linija razdvajanja u listi, iOS `separator` na tamnom. */
val MazutSeparator = Color(0x33EBEBF5)

private val MazutColors = darkColorScheme(
    primary = MazutRed,
    onPrimary = Color.White,
    background = MazutBackground,
    onBackground = Color.White,
    surface = MazutBackground,
    onSurface = Color.White,
    onSurfaceVariant = MazutSecondary,
    surfaceVariant = Color(0xFF1E1C20),
)

@Composable
fun MazutTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = MazutColors, content = content)
}

/**
 * Tapet ispod liste pesama — iOS `TabBackgroundView`: ista slika, zamućena i
 * potamnjena gradijentom, da beli tekst preko nje ostane čitljiv. Zamućenje je
 * 6 dp, jače od iOS-ovih 4: slika se ovde uvećava ~3× (kvadrat na ekranu
 * 20:9), pa je sa 4 dp gitara delovala previše izraženo.
 *
 * `Modifier.blur` radi od API 31; na starijem telefonu ostaje nezamućena, pa
 * je slika namerno upisana na 820 px i razvlači se preko ekrana — to meko
 * skaliranje je ono što tamo igra ulogu zamućenja. Gradijent (koji nosi
 * najveći deo čitljivosti) radi svuda.
 */
@Composable
fun TabBackground(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().background(MazutBackground)) {
        Image(
            painter = painterResource(R.drawable.tab_background),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize().blur(6.dp),
        )
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to Color.Black.copy(alpha = 0.55f),
                        0.5f to Color.Black.copy(alpha = 0.70f),
                        1f to Color.Black.copy(alpha = 0.55f),
                    )
                )
        )
    }
}
