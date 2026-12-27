package tachiyomi.presentation.core.components

import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import tachiyomi.presentation.core.R

/**
 * The TachiMeowmi seal: the reading cat inside its red ring.
 *
 * Drawn from a vector, so it stays sharp at any size. It keeps its own colours in every theme.
 */
@Composable
fun MeowmiSeal(
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
) {
    Image(
        painter = painterResource(R.drawable.ic_meowmi_mark),
        contentDescription = contentDescription,
        modifier = modifier,
    )
}
