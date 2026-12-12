/**
 * Created by smallufo on 2026-12-12.
 */
package destiny.tools.ai.model

import java.util.*

/**
 * 把 [M] 寫成一次**完整的 LLM 請求**：素材＋任務＋預期回覆的結構 [D]。
 *
 * - 只產生素材、沒有交代任務的不要實作它，寫成描述函式（`toCondensedText()`）或 `XxxDescriber`。
 * - digester 不使用另一個 digester；要共用就把素材抽出來。
 */
interface IDigester<M, D : Any> {

  /** @param markup 讀者那一端能顯示的 Markdown（見 [TextMarkup]）；預設不加任何限制 */
  fun digest(model: M, locale: Locale, markup: Set<TextMarkup> = TextMarkup.ALL): LlmRequest<D>
}

/**
 * 可以直接送出的請求。
 *
 * [prompt] 與 [formatSpec] 來自同一次 [IDigester.digest]：schema 可能依 model 收窄，
 * 送進 API 的要用這一份，不要另拿靜態的規格，否則會與 prompt 裡寫的不一致。
 */
data class LlmRequest<D : Any>(val prompt: String, val formatSpec: FormatSpec<D>)
