package com.lokas.ambermirror.ui

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

object AmberColors {
    val OledBlack = Color(0xFF000000)
    val DeepSurface = Color(0xFF0A0B0E)
    val GlassCard = Color(0xCC11131A)
    val AmberNeon = Color(0xFFFFD000)
    val AmberOrange = Color(0xFFFF9933)
    val EmeraldNeon = Color(0xFF7FF4A9)
    val TextPrimary = Color(0xFFF5F6FA)
    val TextMuted = Color(0xFF9AA0B2)
}

private data class Particle(
    var x: Float,
    var y: Float,
    val radius: Float,
    val speedY: Float,
    val driftPhase: Float,
    val alpha: Float,
    val isAmber: Boolean
)

@Composable
fun AmberParticleField(modifier: Modifier = Modifier) {
    val particles = remember {
        List(52) {
            Particle(
                x = Random.nextFloat(),
                y = Random.nextFloat(),
                radius = Random.nextFloat() * 2.4f + 0.9f,
                speedY = Random.nextFloat() * 0.045f + 0.015f,
                driftPhase = Random.nextFloat() * (2f * PI.toFloat()),
                alpha = Random.nextFloat() * 0.45f + 0.15f,
                isAmber = Random.nextFloat() < 0.72f
            )
        }
    }
    var frameTimeNanos by remember { mutableLongStateOf(0L) }

    LaunchedEffect(Unit) {
        var lastNanos = 0L
        while (true) {
            withFrameNanos { now ->
                if (lastNanos != 0L) {
                    val dt = ((now - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                    particles.forEach { p ->
                        p.y -= p.speedY * dt
                        if (p.y < -0.02f) {
                            p.y = 1.02f
                            p.x = Random.nextFloat()
                        }
                    }
                }
                lastNanos = now
                frameTimeNanos = now
            }
        }
    }

    Canvas(modifier = modifier.fillMaxSize()) {
        val t = frameTimeNanos / 1_000_000_000f
        // Subtle radial amber/dark vignette
        drawRect(
            brush = Brush.radialGradient(
                colors = listOf(
                    Color(0x16FFD000),
                    Color(0x06FF9933),
                    Color.Black
                ),
                center = Offset(size.width * 0.5f, size.height * 0.38f),
                radius = size.maxDimension * 0.75f
            )
        )

        particles.forEach { p ->
            val sway = sin(t * 0.9f + p.driftPhase) * 0.012f
            val px = ((p.x + sway).coerceIn(0f, 1f)) * size.width
            val py = p.y * size.height
            val baseColor = if (p.isAmber) AmberColors.AmberNeon else Color.White
            drawCircle(
                color = baseColor.copy(alpha = p.alpha * 0.35f),
                radius = p.radius * 3.0f,
                center = Offset(px, py)
            )
            drawCircle(
                color = baseColor.copy(alpha = p.alpha),
                radius = p.radius,
                center = Offset(px, py)
            )
        }
    }
}

@Composable
fun AmberNeonCard(
    isActive: Boolean,
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 22.dp,
    content: @Composable BoxScope.() -> Unit
) {
    val infiniteTransition = rememberInfiniteTransition(label = "amberGlow")
    val glowPulse by infiniteTransition.animateFloat(
        initialValue = 0.55f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(1600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "glowPulse"
    )

    val borderColor = if (isActive) {
        AmberColors.AmberNeon.copy(alpha = 0.78f + 0.22f * glowPulse)
    } else {
        Color.White.copy(alpha = 0.14f)
    }
    val borderWidth = if (isActive) 2.2.dp else 1.dp

    Box(
        modifier = modifier
            .drawBehind {
                if (isActive) {
                    drawIntoCanvas { canvas ->
                        val paint = Paint().apply {
                            asFrameworkPaint().apply {
                                isAntiAlias = true
                                color = android.graphics.Color.TRANSPARENT
                                setShadowLayer(
                                    26f * glowPulse,
                                    0f,
                                    0f,
                                    AmberColors.AmberNeon.copy(alpha = 0.55f * glowPulse).toArgb()
                                )
                            }
                        }
                        val rad = cornerRadius.toPx()
                        canvas.drawRoundRect(0f, 0f, size.width, size.height, rad, rad, paint)
                    }
                }
            }
            .clip(RoundedCornerShape(cornerRadius))
            .background(AmberColors.GlassCard)
            .border(borderWidth, borderColor, RoundedCornerShape(cornerRadius))
    ) {
        // Specular Glare Layer
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.linearGradient(
                        colors = listOf(
                            Color.White.copy(alpha = if (isActive) 0.16f else 0.07f),
                            Color.Transparent,
                            Color.Transparent
                        ),
                        start = Offset.Zero,
                        end = Offset(550f, 550f)
                    )
                )
        )
        content()
    }
}

@Composable
fun AmberStatusPill(
    text: String,
    color: Color = AmberColors.EmeraldNeon,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(Color(0xBB08090C))
            .border(1.dp, color.copy(alpha = 0.55f), RoundedCornerShape(50))
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(
            text = text,
            color = color,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.8.sp
        )
    }
}

@Composable
fun AmberCircleNavButton(
    symbol: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(Color(0x990D0F15))
            .border(1.5.dp, AmberColors.AmberOrange.copy(alpha = 0.85f), CircleShape)
            .clickable(onClick = onClick)
    ) {
        Text(
            text = symbol,
            color = AmberColors.AmberNeon,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

object AmberSoundFx {
    @Volatile
    var enabled: Boolean = true

    fun playTick() {
        if (!enabled) return
        playTone(freqHz = 980.0, durationMs = 16, volume = 0.14f)
    }

    fun playConnect() {
        if (!enabled) return
        playTone(freqHz = 660.0, durationMs = 55, volume = 0.18f)
    }

    private fun playTone(freqHz: Double, durationMs: Int, volume: Float) {
        thread(isDaemon = true) {
            try {
                val sampleRate = 22050
                val count = (sampleRate * durationMs / 1000).coerceAtLeast(1)
                val samples = ShortArray(count)
                for (i in 0 until count) {
                    val env = cos((i.toDouble() / count) * (PI / 2.0))
                    val s = sin(2.0 * PI * i * freqHz / sampleRate) * env * volume
                    samples[i] = (s * Short.MAX_VALUE).toInt().toShort()
                }
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(samples.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                track.write(samples, 0, samples.size)
                track.play()
                Thread.sleep(durationMs.toLong() + 30L)
                track.release()
            } catch (_: Throwable) {
            }
        }
    }
}
