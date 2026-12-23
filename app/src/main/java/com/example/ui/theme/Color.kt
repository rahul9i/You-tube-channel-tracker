package com.example.ui.theme

import androidx.compose.ui.graphics.Color

// Broadcast Studio Dark Palette
val ObsidianCanvas = Color(0xFF0D0F14)
val SlateSurface = Color(0xFF151821)
val ElevatedCard = Color(0xFF1C202B)
val CardContainerHigh = Color(0xFF232836)
val StudioOutline = Color(0xFF2C3244)
val StudioOutlineSubtle = Color(0xFF202533)

// Crisp Brand Accents
val CrimsonPulse = Color(0xFFFF3B5C)
val CrimsonContainer = Color(0xFF4A1020)
val ElectricMint = Color(0xFF2CE5A7)
val MintContainer = Color(0xFF0A3A2B)
val WarmAmber = Color(0xFFFFB547)
val AmberContainer = Color(0xFF3E2908)
val SkyCyan = Color(0xFF4CC9F0)
val VioletSpark = Color(0xFFA78BFA)
val CoralBurst = Color(0xFFFF7A59)

// Text Tokens (Dark)
val InkWhite = Color(0xFFF5F7FA)
val InkMuted = Color(0xFF9EA7BA)
val InkSubtle = Color(0xFF6B7489)

// Light Studio Palette
val LightCanvas = Color(0xFFF6F7FB)
val LightSurface = Color(0xFFFFFFFF)
val LightCardHigh = Color(0xFFEDEFF5)
val LightOutline = Color(0xFFD5DBE7)
val LightPrimary = Color(0xFFD92146)
val LightPrimaryContainer = Color(0xFFFFD9DE)
val LightSecondary = Color(0xFF0A8F63)
val LightSecondaryContainer = Color(0xFFCFF7E8)
val LightTertiary = Color(0xFFB56E00)
val LightTertiaryContainer = Color(0xFFFFEBC2)
val LightInk = Color(0xFF11141C)
val LightInkMuted = Color(0xFF525B6F)

// Error Colors
val ErrorRedDark = Color(0xFFFF6B6B)
val ErrorContainerDark = Color(0xFF4F1313)
val ErrorRedLight = Color(0xFFBA1A1A)
val ErrorContainerLight = Color(0xFFFFDAD6)

// Curated Channel Accent Swatches
val ChannelAccentHexOptions = listOf(
    "#FF3B5C",
    "#2CE5A7",
    "#FFB547",
    "#4CC9F0",
    "#A78BFA",
    "#FF7A59"
)

fun parseHexColor(hex: String, fallback: Color = CrimsonPulse): Color {
    return try {
        val cleaned = hex.removePrefix("#")
        if (cleaned.length != 6) return fallback
        Color(android.graphics.Color.parseColor("#$cleaned"))
    } catch (_: Exception) {
        fallback
    }
}
