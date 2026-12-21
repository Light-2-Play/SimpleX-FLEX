package chat.simplex.common.views.ai

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

enum class FlexWebAiSite(val label: String, val url: String) {
  GEMINI("Gemini", "[https://gemini.google.com/app](https://gemini.google.com/app)"),
  CHATGPT("ChatGPT", "[https://chatgpt.com](https://chatgpt.com)"),
  CLAUDE("Claude", "[https://claude.ai](https://claude.ai)"),
  DEEPSEEK("DeepSeek", "[https://chat.deepseek.com](https://chat.deepseek.com)"),
  PERPLEXITY("Perplexity", "[https://www.perplexity.ai](https://www.perplexity.ai)"),
}

@Composable
expect fun FlexAiWebPortalView(
  site: FlexWebAiSite,
  modifier: Modifier = Modifier,
  onSiteChange: (FlexWebAiSite) -> Unit,
)
