/**
 * Created by smallufo on 2026-11-10.
 */
package destiny.tools.ai

/**
 * Token 使用量（含 cache 維度）。全欄位 nullable：某維度從未收到非 null 值即維持 null（「未知」），
 * 與 [TokenUsageAccumulator] 的 null 語意一致。
 *
 * 一次呼叫的用量（[Orchestration.Attempt.usage]）與一次 workflow run 的總量（`ExecutionMetadata.tokenUsage`）共用這個型別。
 */
data class TokenUsage(
  val inputTokens: Int? = null,
  val outputTokens: Int? = null,
  val cacheCreationTokens: Int? = null,
  val cacheReadTokens: Int? = null,
  /**
   * provider 在回應裡直接回報的實際收費（USD），例如 xAI 的 `cost_in_usd_ticks`、OpenRouter 的 `usage.cost`。
   * null＝沒有回報，由 `ModelCostService` 以 token × 價目表換算。有值時以它為準。
   */
  val reportedCostUsd: Double? = null,
) {
  val totalTokens: Int?
    get() = if (inputTokens == null && outputTokens == null) null
    else (inputTokens ?: 0) + (outputTokens ?: 0)

  /**
   * 兩邊相加。[reportedCostUsd] 只有在**兩邊都有回報**時才相加；一邊有用量卻沒回報金額，總額就不完整，回 null。
   * 完全空白的一邊（[isEmpty]）不影響結果。
   */
  operator fun plus(other: TokenUsage) = TokenUsage(
    inputTokens = plus(inputTokens, other.inputTokens),
    outputTokens = plus(outputTokens, other.outputTokens),
    cacheCreationTokens = plus(cacheCreationTokens, other.cacheCreationTokens),
    cacheReadTokens = plus(cacheReadTokens, other.cacheReadTokens),
    reportedCostUsd = when {
      isEmpty                                                   -> other.reportedCostUsd
      other.isEmpty                                             -> reportedCostUsd
      reportedCostUsd != null && other.reportedCostUsd != null -> reportedCostUsd + other.reportedCostUsd
      else                                                      -> null
    },
  )

  /** 什麼都沒有：四個 token 維度與 [reportedCostUsd] 全是 null */
  val isEmpty: Boolean
    get() = inputTokens == null && outputTokens == null && cacheCreationTokens == null && cacheReadTokens == null && reportedCostUsd == null

  /** 兩者皆 null → null（維持未知）；否則 null 視為 0 後相加。 */
  private fun plus(a: Int?, b: Int?): Int? = if (a == null && b == null) null else (a ?: 0) + (b ?: 0)

  companion object {
    val ZERO = TokenUsage(0, 0, 0, 0)
  }
}

/**
 * 這次回覆 provider 回報的用量：成功的回覆、**驗證不過**的回覆、被拒答的都有（後兩者的輸入照樣送出去了）；其他錯誤沒有 token 計數，回 null。
 * 四個維度都沒有值時也回 null（provider 根本沒報）。
 */
val Reply<*>.tokenUsage: TokenUsage?
  get() {
    val u = when (this) {
      is Reply.Normal                       -> TokenUsage(inputTokens, outputTokens, cacheCreationTokens, cacheReadTokens, reportedCostUsd)
      is Reply.Error.DeserializationFailure -> TokenUsage(inputTokens, outputTokens, cacheCreationTokens, cacheReadTokens, reportedCostUsd)
      is Reply.Error.Refused                -> TokenUsage(inputTokens, outputTokens, cacheCreationTokens, cacheReadTokens, reportedCostUsd)
      else                                  -> return null
    }
    return u.takeUnless { it.isEmpty }
  }
