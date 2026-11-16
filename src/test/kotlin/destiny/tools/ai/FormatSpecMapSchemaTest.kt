/**
 * Created by smallufo on 2026-11-16.
 */
package destiny.tools.ai

import destiny.tools.ai.model.FormatSpec
import destiny.tools.ai.model.mapSchema
import destiny.tools.ai.model.validated
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class FormatSpecMapSchemaTest {

  @Serializable
  data class Pick(val id: String, val note: String)

  private val base = FormatSpec.of<Pick>("pick", "one picked item")

  /** 把 `id` 收窄成列舉 */
  private fun JsonObject.withIdEnum(ids: List<String>): JsonObject {
    val props = getValue("properties").jsonObject
    val id = JsonObject(props.getValue("id").jsonObject + ("enum" to JsonArray(ids.map(::JsonPrimitive))))
    return JsonObject(this + ("properties" to JsonObject(props + ("id" to id))))
  }

  @Test
  fun `只換 schema，名稱、描述、serializer、型別不變`() {
    val narrowed = base.mapSchema { it.withIdEnum(listOf("a", "b")) }

    assertEquals(base.jsonSchema.copy(schema = base.jsonSchema.schema.withIdEnum(listOf("a", "b"))), narrowed.jsonSchema)
    assertEquals(base.jsonSchema.name, narrowed.jsonSchema.name)
    assertEquals(base.jsonSchema.description, narrowed.jsonSchema.description)
    assertSame(base.serializer, narrowed.serializer)
    assertEquals(Pick::class, narrowed.kClass)
    assertEquals(
      JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b"))),
      narrowed.jsonSchema.schema.getValue("properties").jsonObject.getValue("id").jsonObject["enum"],
    )
  }

  @Test
  fun `原本的 spec 不受影響`() {
    val before = base.jsonSchema
    base.mapSchema { it.withIdEnum(listOf("a")) }
    assertEquals(before, base.jsonSchema)
  }

  @Test
  fun `已掛上的 validator 留著，之後再掛的串在後面`() {
    val spec = base.validated { p -> "empty note".takeIf { p.note.isEmpty() } }
      .mapSchema { it.withIdEnum(listOf("a")) }
      .validated { p -> "unknown id ${p.id}".takeIf { p.id != "a" } }

    assertEquals("empty note", spec.validator(Pick("z", "")))
    assertEquals("unknown id z", spec.validator(Pick("z", "n")))
    assertNull(spec.validator(Pick("a", "n")))
  }

  @Test
  fun `沒掛 validator 的 spec 收窄後一樣不驗`() {
    assertNull(base.mapSchema { it }.validator(Pick("anything", "")))
  }
}
