package destiny.tools.ai

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TokenUsageTest {

  @Test
  fun `plus — reported cost adds up when both sides reported`() {
    assertEquals(0.03, (TokenUsage(1, 1, reportedCostUsd = 0.01) + TokenUsage(2, 2, reportedCostUsd = 0.02)).reportedCostUsd!!, 1e-12)
  }

  @Test
  fun `plus — one side with usage but no reported cost makes the total unknown`() {
    assertNull((TokenUsage(1, 1, reportedCostUsd = 0.01) + TokenUsage(2, 2)).reportedCostUsd)
  }

  @Test
  fun `plus — an empty side is neutral`() {
    assertEquals(0.01, (TokenUsage() + TokenUsage(1, 1, reportedCostUsd = 0.01)).reportedCostUsd!!, 1e-12)
    assertEquals(TokenUsage(1, 1, reportedCostUsd = 0.01), TokenUsage(1, 1, reportedCostUsd = 0.01) + TokenUsage())
  }

  @Test
  fun `tokenUsage — carries the reported cost from the reply`() {
    val r = Reply.Normal("x", null, Provider.XAI, "grok", inputTokens = 10, outputTokens = 5, reportedCostUsd = 0.002)
    assertEquals(TokenUsage(10, 5, reportedCostUsd = 0.002), r.tokenUsage)
  }
}
