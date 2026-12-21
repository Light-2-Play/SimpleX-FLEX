package chat.simplex.common.views.ai

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import chat.simplex.common.platform.AiProvider
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

fun AiProvider.brandAccentColor(): Color = when (this) {
  AiProvider.OPENAI -> Color(0xFF10A37F)
  AiProvider.GEMINI -> Color(0xFF4285F4)
  AiProvider.ANTHROPIC -> Color(0xFFD97757)
  AiProvider.DEEPSEEK -> Color(0xFF4D6BFE)
  AiProvider.OPENROUTER -> Color(0xFF6366F1)
  AiProvider.XAI -> Color(0xFF1DA1F2)
  AiProvider.GROQ -> Color(0xFFF55036)
  AiProvider.MISTRAL -> Color(0xFFFF7000)
  AiProvider.PERPLEXITY -> Color(0xFF20808D)
  AiProvider.CUSTOM -> Color(0xFF7C4DFF)
}

@Composable
fun AiProviderAvatarBadge(
  provider: AiProvider,
  size: Dp = 44.dp,
  modifier: Modifier = Modifier,
) {
  val accent = provider.brandAccentColor()
  val bgBrush = remember(provider) {
    when (provider) {
      AiProvider.GEMINI -> Brush.linearGradient(
        listOf(Color(0xFF1A73E8), Color(0xFF8E54E9), Color(0xFFD96570))
      )
      AiProvider.XAI -> Brush.linearGradient(
        listOf(Color(0xFF111418), Color(0xFF2B313B))
      )
      else -> Brush.linearGradient(
        listOf(accent.copy(alpha = 0.95f), accent.copy(alpha = 0.72f))
      )
    }
  }
  Box(
    modifier = modifier
      .size(size)
      .clip(CircleShape)
      .background(bgBrush),
    contentAlignment = Alignment.Center
  ) {
    AiProviderLogoMark(
      provider = provider,
      size = size * 0.60f,
      tint = Color.White,
      useBrandColor = false
    )
  }
}

/**
 * Векторный логотип активного AI-провайдера (OpenAI, Gemini, Claude, DeepSeek, Grok, OpenRouter, Groq, Mistral, Perplexity, Custom)
 */
@Composable
fun AiProviderLogoMark(
  provider: AiProvider,
  size: Dp = 24.dp,
  modifier: Modifier = Modifier,
  tint: Color = MaterialTheme.colors.primary,
  useBrandColor: Boolean = true,
) {
  val color = if (useBrandColor) provider.brandAccentColor() else tint

  Canvas(modifier = modifier.size(size)) {
    val w = this.size.width
    val h = this.size.height
    val cx = w / 2f
    val cy = h / 2f
    val r = minOf(w, h) / 2f
    val strokeW = (r * 0.16f).coerceAtLeast(1.4f)

    when (provider) {
      AiProvider.GEMINI -> {
        val brush = if (useBrandColor) {
          Brush.linearGradient(listOf(Color(0xFF4285F4), Color(0xFF9B72CB), Color(0xFFD96570)))
        } else {
          SolidColor(color)
        }
        val star = Path().apply {
          val outer = r * 0.96f
          val ctrl = r * 0.18f
          moveTo(cx, cy - outer)
          quadraticTo(cx + ctrl, cy - ctrl, cx + outer, cy)
          quadraticTo(cx + ctrl, cy + ctrl, cx, cy + outer)
          quadraticTo(cx - ctrl, cy + ctrl, cx - outer, cy)
          quadraticTo(cx - ctrl, cy - ctrl, cx, cy - outer)
          close()
        }
        drawPath(star, brush = brush)
      }

      AiProvider.OPENAI -> {
        val petalR = r * 0.44f
        val orbitR = r * 0.42f
        val stroke = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round)
        for (i in 0 until 6) {
          val angle = (i * 60.0) * PI / 180.0
          val px = cx + (cos(angle) * orbitR).toFloat()
          val py = cy + (sin(angle) * orbitR).toFloat()
          drawCircle(
            color = color,
            radius = petalR,
            center = Offset(px, py),
            style = stroke
          )
        }
      }

      AiProvider.ANTHROPIC -> {
        // Фирменная 12-лучевая звезда Claude
        val rays = 12
        for (i in 0 until rays) {
          val deg = i * (360f / rays)
          val len = if (i % 2 == 0) r * 0.92f else r * 0.68f
          val rad = deg * PI / 180.0
          val sx = cx + (cos(rad) * r * 0.14f).toFloat()
          val sy = cy + (sin(rad) * r * 0.14f).toFloat()
          val ex = cx + (cos(rad) * len).toFloat()
          val ey = cy + (sin(rad) * len).toFloat()
          drawLine(
            color = color,
            start = Offset(sx, sy),
            end = Offset(ex, ey),
            strokeWidth = strokeW * 1.15f,
            cap = StrokeCap.Round
          )
        }
      }

      AiProvider.DEEPSEEK -> {
        // Стилизованный силуэт кита/волны DeepSeek
        val body = Path().apply {
          moveTo(cx - r * 0.85f, cy + r * 0.15f)
          cubicTo(
            cx - r * 0.65f, cy - r * 0.72f,
            cx + r * 0.35f, cy - r * 0.72f,
            cx + r * 0.72f, cy - r * 0.05f
          )
          cubicTo(
            cx + r * 0.90f, cy + r * 0.32f,
            cx + r * 0.55f, cy + r * 0.76f,
            cx - r * 0.05f, cy + r * 0.68f
          )
          cubicTo(
            cx - r * 0.45f, cy + r * 0.62f,
            cx - r * 0.68f, cy + r * 0.42f,
            cx - r * 0.85f, cy + r * 0.15f
          )
          close()
        }
        drawPath(body, color = color, style = Stroke(width = strokeW * 1.25f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawCircle(color = color, radius = r * 0.13f, center = Offset(cx + r * 0.18f, cy - r * 0.06f))
      }

      AiProvider.XAI -> {
        // Кольцо + диагональный слэш Grok
        drawCircle(
          color = color,
          radius = r * 0.78f,
          center = Offset(cx, cy),
          style = Stroke(width = strokeW * 1.25f)
        )
        drawLine(
          color = color,
          start = Offset(cx - r * 0.68f, cy + r * 0.68f),
          end = Offset(cx + r * 0.86f, cy - r * 0.86f),
          strokeWidth = strokeW * 1.45f,
          cap = StrokeCap.Round
        )
      }

      AiProvider.OPENROUTER -> {
        // Разветвляющиеся узлы маршрутизатора
        val left = Offset(cx - r * 0.68f, cy)
        val topRight = Offset(cx + r * 0.62f, cy - r * 0.52f)
        val botRight = Offset(cx + r * 0.62f, cy + r * 0.52f)
        val mid = Offset(cx - r * 0.05f, cy)
        drawLine(color, left, mid, strokeWidth = strokeW * 1.2f, cap = StrokeCap.Round)
        drawLine(color, mid, topRight, strokeWidth = strokeW * 1.2f, cap = StrokeCap.Round)
        drawLine(color, mid, botRight, strokeWidth = strokeW * 1.2f, cap = StrokeCap.Round)
        drawCircle(color, radius = r * 0.22f, center = left)
        drawCircle(color, radius = r * 0.22f, center = topRight)
        drawCircle(color, radius = r * 0.22f, center = botRight)
      }

      AiProvider.GROQ -> {
        val hex = Path().apply {
          for (i in 0 until 6) {
            val rad = (i * 60.0 - 30.0) * PI / 180.0
            val x = cx + (cos(rad) * r * 0.88f).toFloat()
            val y = cy + (sin(rad) * r * 0.88f).toFloat()
            if (i == 0) moveTo(x, y) else lineTo(x, y)
          }
          close()
        }
        drawPath(hex, color = color, style = Stroke(width = strokeW * 1.2f, join = StrokeJoin.Round))
        val bolt = Path().apply {
          moveTo(cx + r * 0.10f, cy - r * 0.48f)
          lineTo(cx - r * 0.26f, cy + r * 0.04f)
          lineTo(cx + r * 0.04f, cy + r * 0.04f)
          lineTo(cx - r * 0.12f, cy + r * 0.50f)
          lineTo(cx + r * 0.28f, cy - r * 0.06f)
          lineTo(cx - r * 0.02f, cy - r * 0.06f)
          close()
        }
        drawPath(bolt, color = color)
      }

      AiProvider.MISTRAL -> {
        // Пиксельная буква M из блоков Mistral
        val block = r * 0.30f
        val startX = cx - block * 2.5f
        val startY = cy - block * 2.0f
        val cells = listOf(
          0 to 0, 4 to 0,
          0 to 1, 1 to 1, 3 to 1, 4 to 1,
          0 to 2, 2 to 2, 4 to 2,
          0 to 3, 4 to 3
        )
        cells.forEach { (col, row) ->
          drawRoundRect(
            color = color,
            topLeft = Offset(startX + col * block, startY + row * block),
            size = Size(block * 0.92f, block * 0.92f),
            cornerRadius = CornerRadius(block * 0.18f, block * 0.18f)
          )
        }
      }

      AiProvider.PERPLEXITY -> {
        // Пересекающиеся ромб + квадрат Perplexity
        val stroke = Stroke(width = strokeW * 1.15f, join = StrokeJoin.Round)
        val sq = r * 1.16f
        drawRect(color, topLeft = Offset(cx - sq / 2f, cy - sq / 2f), size = Size(sq, sq), style = stroke)
        rotate(45f, pivot = Offset(cx, cy)) {
          drawRect(color, topLeft = Offset(cx - sq / 2f, cy - sq / 2f), size = Size(sq, sq), style = stroke)
        }
        drawLine(color, Offset(cx, cy - r * 0.86f), Offset(cx, cy + r * 0.86f), strokeWidth = strokeW)
      }

      AiProvider.CUSTOM -> {
        val stroke = Stroke(width = strokeW * 1.15f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawCircle(color, radius = r * 0.82f, center = Offset(cx, cy), style = stroke)
        val spark = Path().apply {
          moveTo(cx, cy - r * 0.52f)
          quadraticTo(cx, cy, cx + r * 0.52f, cy)
          quadraticTo(cx, cy, cx, cy + r * 0.52f)
          quadraticTo(cx, cy, cx - r * 0.52f, cy)
          quadraticTo(cx, cy, cx, cy - r * 0.52f)
          close()
        }
        drawPath(spark, color = color)
      }
    }
  }
}

@Composable
fun rememberAiWritingAssistantPainter(): Painter {
  val vector = remember {
    ImageVector.Builder("AiWriting", 24.dp, 24.dp, 24f, 24f).apply {
      path(
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 1.9f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round
      ) {
        // Перо / ручка
        moveTo(4f, 20f)
        lineTo(8.5f, 19f)
        lineTo(18.5f, 9f)
        lineTo(15f, 5.5f)
        lineTo(5f, 15.5f)
        close()
        // Искра ИИ
        moveTo(18.5f, 2.5f)
        lineTo(19.2f, 4.3f)
        lineTo(21f, 5f)
        lineTo(19.2f, 5.7f)
        lineTo(18.5f, 7.5f)
        lineTo(17.8f, 5.7f)
        lineTo(16f, 5f)
        lineTo(17.8f, 4.3f)
        close()
      }
    }.build()
  }
  return rememberVectorPainter(vector)
}

@Composable
fun rememberAiOrthographyPainter(): Painter {
  val vector = remember {
    ImageVector.Builder("AiOrthography", 24.dp, 24.dp, 24f, 24f).apply {
      path(
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 2f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round
      ) {
        // Буква A
        moveTo(3.5f, 15f)
        lineTo(7.5f, 5f)
        lineTo(11.5f, 15f)
        moveTo(5f, 11.8f)
        lineTo(10f, 11.8f)
        // Галочка проверки
        moveTo(12.5f, 16.5f)
        lineTo(15.3f, 19.3f)
        lineTo(21f, 13.5f)
      }
    }.build()
  }
  return rememberVectorPainter(vector)
}

@Composable
fun rememberAiMediaGenPainter(): Painter {
  val vector = remember {
    ImageVector.Builder("AiMediaGen", 24.dp, 24.dp, 24f, 24f).apply {
      path(
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 1.9f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round
      ) {
        // Рамка медиа
        moveTo(4f, 6.5f)
        lineTo(13.5f, 6.5f)
        moveTo(4f, 6.5f)
        lineTo(4f, 19f)
        lineTo(19f, 19f)
        lineTo(19f, 11.5f)
        // Горы
        moveTo(4.5f, 17f)
        lineTo(9f, 12.5f)
        lineTo(12.5f, 16f)
        lineTo(15f, 13.8f)
        lineTo(18.5f, 17.5f)
        // Искра генерации в правом верхнем углу
        moveTo(18f, 3f)
        lineTo(18.8f, 5.2f)
        lineTo(21f, 6f)
        lineTo(18.8f, 6.8f)
        lineTo(18f, 9f)
        lineTo(17.2f, 6.8f)
        lineTo(15f, 6f)
        lineTo(17.2f, 5.2f)
        close()
      }
    }.build()
  }
  return rememberVectorPainter(vector)
}

@Composable
fun rememberAiSendPainter(): Painter {
  val vector = remember {
    ImageVector.Builder("AiSend", 24.dp, 24.dp, 24f, 24f).apply {
      path(
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 2f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round
      ) {
        moveTo(21f, 3f)
        lineTo(10f, 14f)
        moveTo(21f, 3f)
        lineTo(14.5f, 21f)
        lineTo(10f, 14f)
        lineTo(3f, 9.5f)
        close()
      }
    }.build()
  }
  return rememberVectorPainter(vector)
}
