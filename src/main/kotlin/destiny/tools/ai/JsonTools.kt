/**
 * Created by smallufo on 2025-04-04.
 */
package destiny.tools.ai

import mu.KotlinLogging
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.json.*
import kotlinx.serialization.serializerOrNull
import kotlin.reflect.KClass
import kotlin.reflect.KProperty1
import kotlin.reflect.KType
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.full.isSubtypeOf
import kotlin.reflect.full.memberProperties
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.full.starProjectedType
import kotlin.reflect.full.withNullability
import kotlin.reflect.jvm.javaField
import kotlin.reflect.typeOf

/**
 * 屬性／類別層級的 schema 說明 —— 反射進 JSON Schema 的 `description` 欄位。
 *
 * 動機：`toJsonSchema` 之前只有 enum 有自動 description（"Enum of X"），欄位語意
 * 只能住在提示詞散文裡 —— 離欄位越遠，LLM 遵循度越差。掛在欄位上隨 schema 走，
 * 語意與欄位不會分家（2026-08-26 的直接案例：`TriggerRule.baseRateTotal` 的
 * occasion-based 語意）。
 *
 * 用法：
 * ```kotlin
 * data class Rule(
 *   @Description("windows where the configuration was in effect (one pass = one occasion)")
 *   val baseRateHits: Int,
 * )
 * ```
 *
 * 掛在 class 上則作為巢狀物件的 description（頂層 class 的 description 仍以
 * [toJsonSchema] 的參數為準，參數為 null 時 fallback 到本 annotation）。
 */
@Target(AnnotationTarget.PROPERTY, AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class Description(val value: String)

/**
 * 集合欄位的長度限制 —— 產出 JSON schema 的 `minItems` / `maxItems`。
 *
 * ## 為什麼需要它
 *
 * 「請寫 2~4 條」寫在 KDoc 或提示詞的散文裡，對模型只是**請求**，它可以忽略而且經常忽略。
 * 本專案已有一次實測：某個欄位的 KDoc 寫著「2~4 條」，而實際產出裡**七成的項目超過上限**，
 * 眾數是 5。散文限制與沒有限制的差別，只在人以為有。
 *
 * 掛上本 annotation，限制就進到 schema 本身 —— 與 required 欄位同一個機制：
 * **不照做就交不出合法輸出**，而不是「希望它照做」。
 *
 * ⚠️ 只對 `List` / `Array` 型別的屬性有效；掛在別處會被忽略（schema 不會多出東西）。
 * ⚠️ 它**不會**在反序列化時擋下超長的輸入 —— 那是另一件事，要就在 data class 的
 *    `init` 裡 `require`。本 annotation 管的是「模型知不知道限制」。
 */
@Target(AnnotationTarget.PROPERTY)
@Retention(AnnotationRetention.RUNTIME)
annotation class Size(val min: Int = -1, val max: Int = -1)

fun KType.toJsonSchemaType(): String {
  // `String?` 並非 `String` 的 subtype —— 不先剝掉 nullability，所有可為 null 的
  // primitive 都會掉進最後的 `else -> "object"`，被當成巢狀物件反射展開
  // （`String?` → `{"length": int}`、`Int?` / `Boolean?` → `{}`）。
  val t = this.withNullability(false)
  return when {
    t.isSubtypeOf(typeOf<String>())                                       -> "string"
    t.isSubtypeOf(typeOf<Int>()) || t.isSubtypeOf(typeOf<Long>())         -> "integer"
    t.isSubtypeOf(typeOf<Float>()) || t.isSubtypeOf(typeOf<Double>())     -> "number"
    t.isSubtypeOf(typeOf<Boolean>())                                      -> "boolean"
    t.isSubtypeOf(typeOf<Collection<*>>()) || t.isSubtypeOf(typeOf<Array<*>>()) -> "array"
    t.isSubtypeOf(typeOf<Map<*, *>>())                                    -> "object"
    // Date/Time types
    t.isSubtypeOf(typeOf<java.time.LocalDate>())                          -> "string"
    t.isSubtypeOf(typeOf<java.time.LocalDateTime>())                      -> "string"
    t.isSubtypeOf(typeOf<java.time.ZonedDateTime>())                      -> "string"
    t.isSubtypeOf(typeOf<java.time.OffsetDateTime>())                     -> "string"
    t.isSubtypeOf(typeOf<java.time.Instant>())                            -> "string"
    t.isSubtypeOf(typeOf<java.util.Date>())                               -> "string"
    // 沒有這一行，LocalTime 會掉進 else 被反射成 {hour:{}, minute:{}, …}（byte 成了空物件），
    // 有的模型因此 400。刻意不配 format —— 見 [toJsonSchemaFormat]
    t.isSubtypeOf(typeOf<java.time.LocalTime>())                          -> "string"

    t.isSubtypeOf(typeOf<java.math.BigInteger>()) ||
      t.isSubtypeOf(typeOf<java.math.BigDecimal>())                       -> "string"

    t.isSubtypeOf(typeOf<Enum<*>>())                                      -> "string"
    else                                                                  -> "object"
  }
}

/**
 * 陣列參數的**元素**型別；非陣列（或取不到型別參數）回 null。
 *
 * 只解一層 —— `List<String>` / `Array<Int>` 這種 array-of-scalar 就是 funCall 參數的
 * 實際需求上限。巢狀陣列與 array-of-object 刻意不支援：真的需要時應該改用巢狀
 * 物件參數，而不是把 schema 產生器擴成通用的樹。
 *
 * ⚠️ 沒有這個函式的話，[toJsonSchemaType] 對 `List<String>` 只會回 `"array"`，
 * 送出去的 schema 就沒有 `items` —— 模型拿不到元素型別提示，也無法對元素下 enum 約束。
 */
fun KType.toJsonSchemaItemType(): String? {
  val t = this.withNullability(false)
  if (!t.isSubtypeOf(typeOf<Collection<*>>()) && !t.isSubtypeOf(typeOf<Array<*>>())) return null
  val arg = t.arguments.firstOrNull()?.type ?: return null
  return arg.toJsonSchemaType()
}

/**
 * 取得 JSON Schema 的 format 欄位值 (用於日期/時間類型)
 *
 * ⚠️ `LocalTime` **刻意不給** `"time"`：JSON Schema 的 `time` 是 RFC 3339 full-time，
 * **帶時區偏移**（`15:30:45Z`）；本專案的 `LocalTimeSerializer` 用 `ISO_LOCAL_TIME` 解析，
 * 模型照格式提示補上偏移反而解不了。它只是 `"string"`（見 [toJsonSchemaType]）。
 *
 * @return format 字串，若非日期類型則回傳 null
 */
fun KType.toJsonSchemaFormat(): String? {
  val t = this.withNullability(false)
  return when {
    t.isSubtypeOf(typeOf<java.time.LocalDate>())      -> "date"
    t.isSubtypeOf(typeOf<java.time.LocalDateTime>())  -> "date-time"
    t.isSubtypeOf(typeOf<java.time.ZonedDateTime>())  -> "date-time"
    t.isSubtypeOf(typeOf<java.time.OffsetDateTime>()) -> "date-time"
    t.isSubtypeOf(typeOf<java.time.Instant>())        -> "date-time"
    t.isSubtypeOf(typeOf<java.util.Date>())           -> "date-time"
    else                                              -> null
  }
}

/**
 * 在 JsonObjectBuilder 中加入 type 和 format (如果有的話)
 */
private fun JsonObjectBuilder.putTypeAndFormat(kType: KType) {
  put("type", kType.toJsonSchemaType())
  kType.toJsonSchemaFormat()?.let { put("format", it) }
}

private val logger = KotlinLogging.logger { }

/**
 * 取得 enum 值的序列化名稱，優先使用 @SerialName 註解的值
 */
@PublishedApi
internal fun getEnumSerialName(enumClass: KClass<*>, enumValue: Any): String {
  return try {
    // 嘗試取得該 enum 常數對應的 field，檢查是否有 @SerialName 註解
    val field = enumClass.java.getField(enumValue.toString())
    field.getAnnotation(SerialName::class.java)?.value ?: enumValue.toString()
  } catch (e: Exception) {
    enumValue.toString()
  }
}

/**
 * 宣告序的屬性列表 —— primaryConstructor 參數順序優先，非建構子屬性（body 宣告）依字母序附於其後。
 *
 * [memberProperties] 本身是**字母序**。欄位順序影響 LLM 的生成順序 —— autoregressive
 * 模型依 schema 的 properties 順序產出欄位，字母序讓「先寫對照組、結論最後寫」這類
 * 順序要求只能靠欄位名碰巧排前面（`RetrospectiveReport.baseline` 曾經就是這樣活著的）。
 * 改依宣告序之後，**DTO 作者排的欄位順序就是 LLM 的生成順序**，順序成為可設計的東西。
 *
 * ## 沒有 backing field 的屬性不算（2026-09-28）
 *
 * 純 getter（`val x get() = …`）與**介面的預設 getter** 一律排除：kotlinx.serialization 不序列化它們，
 * 要模型交出來只是白寫。更糟的是它們常是 JVM 型別 —— `ExtractedEvents` 從 `IBirthDataNamePlace`
 * 繼承的 `location`／`time`／`gmtJulDay` 被反射展開成 `ZoneId`、`ChronoLocalDateTime`、`Pair` 的內部欄位，
 * 產出空 schema `{}`；Claude Opus 5.5 對此直接 400（`Empty schema ({}) … is not supported`）。
 *
 * ⚠️ **abstract 屬性要留**：sealed 基底（`AbstractEvent`）的 `abstract val` 在基底上同樣沒有 backing field，
 * 欄位在子類別裡 —— 它們正是 `List<AbstractEvent>` 元素的 schema。只拿掉「具體、卻沒有欄位」的那種。
 */
@PublishedApi
internal fun KClass<*>.orderedProperties(): List<KProperty1<out Any, *>> {
  val ctorOrder: Map<String, Int> = primaryConstructor?.parameters
    ?.mapIndexedNotNull { i, p -> p.name?.let { it to i } }?.toMap() ?: emptyMap()
  return memberProperties
    .filter { it.name in ctorOrder || it.isAbstract || it.javaField != null }
    .sortedWith(compareBy({ ctorOrder[it.name] ?: Int.MAX_VALUE }, { it.name }))
}

fun <T : Any> KClass<T>.toJsonSchema(name: String, description: String? = null): JsonSchemaSpec {
  val kType = this.starProjectedType

  // 如果是 @JvmInline 的 value class，就取出裡面的唯一 property 的型別
  val effectiveType = if (this.isValue) {
    unwrapValueType(this)
  } else {
    kType
  }

  val primitiveType = effectiveType.toJsonSchemaType()

  // description 參數優先；未給時 fallback 到 class 上的 @Description
  val effectiveDescription = description ?: this.findAnnotation<Description>()?.value

  // 若是 primitive 型別（非 object），直接回傳 primitive schema
  if (primitiveType != "object") {
    val schema = buildJsonObject {
      put("type", primitiveType)
      effectiveDescription?.let { put("description", it) }
    }
    return JsonSchemaSpec(name, effectiveDescription, schema)
  }


  // 否則當作複合型別（如 data class）處理
  // 使用 visited set 追蹤遞迴路徑，偵測循環參照
  val visited = mutableSetOf<KClass<*>>()
  val schema = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
      processClassProperties(this@toJsonSchema, visited)
    }
    addRequiredFields(this@toJsonSchema)
    effectiveDescription?.let { put("description", it) }
  }.hoistSealedDefs()

  return JsonSchemaSpec(name, effectiveDescription, schema)
}

/**
 * 頂層 schema 產生的 **KType 版**：與 [KClass.toJsonSchema] 的唯一差別是「泛型參數還在」。
 *
 * ## 為什麼需要它
 *
 * `FormatSpec.of<T>` 原本走 `T::class.toJsonSchema(...)`，而 `KClass` 一拿到手，
 * 型別參數就沒了。於是頂層是泛型容器時，產出的 schema 從「有用」掉到「有害」：
 *
 * | `FormatSpec.of<T>` 的 T | 舊產出 | 問題 |
 * |---|---|---|
 * | `Map<LifePath, String>` | `{"entries":…,"keys":…,"size":…,"values":…}` | 反射出的是 `kotlin.collections.Map` 的 **JVM API**，不是它的內容 |
 * | `ListContainer<EventInspection>` | `"items":{"type":"object"}` | 元素欄位全丟 —— 型參的 classifier 不是 `KClass`，被靜默吃掉 |
 * | `ListContainer<String>` | `"items":{"type":"object"}` | 更糟：叫模型在字串陣列裡填物件 |
 *
 * 這三種頂層型別在本專案都有活的呼叫端。schema 只在少數 provider 會送出去時，
 * 這些錯誤還算潛伏；一旦 schema 也進提示詞（見 [JsonSchemaSpec.toPromptBlock]），
 * 它們就從「沒幫上忙」變成「主動誤導」—— 所以兩件事必須一起做。
 *
 * 非泛型（或型別參數用不上）的情況一律回退到 [KClass.toJsonSchema]，行為不變。
 *
 * ⚠️ 這只補上**頂層**的型別參數。屬性層級的泛型（`data class Gen<T>(val payload: T)`）
 * 仍然產出 `{}` —— 那要等 schema 產生器改以 `SerialDescriptor` 為真相來源才會一併消失。
 */
fun KType.toJsonSchema(name: String, description: String? = null): JsonSchemaSpec {
  val t = this.withNullability(false)
  val kClass = t.classifier as? KClass<*> ?: return JsonSchemaSpec(name, description, buildJsonObject {
    put("type", "object")
    description?.let { put("description", it) }
  })

  val visited = mutableSetOf<KClass<*>>()

  val body: JsonObject = when {
    t.isSubtypeOf(typeOf<Map<*, *>>())                                    ->
      buildJsonObject { handleMapType(t, visited) }

    t.isSubtypeOf(typeOf<Collection<*>>()) || t.isSubtypeOf(typeOf<Array<*>>()) ->
      buildJsonObject { handleCollectionType(t, visited) }

    // ListContainer 是本專案自己的「陣列包一層」容器，`FormatSpec.of` 早就為它的
    // serializer 開了特例（見 FormatSpec.of），schema 這一半只是一直沒做。
    kClass == ListContainer::class                                        ->
      buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
          putJsonObject("array") { handleArrayOfElement(t.arguments.firstOrNull()?.type, visited) }
        }
        putJsonArray("required") { add(JsonPrimitive("array")) }
      }

    else                                                                  -> null
  } ?: return kClass.toJsonSchema(name, description)

  // handleMapType 對 enum key 會自己放一句 description（「只回提到的 key」），
  // 那是模型需要知道的語意，不能被呼叫端的 description 蓋掉 —— 兩者併陳。
  val merged = listOfNotNull(description, body["description"]?.jsonPrimitive?.content)
    .distinct().joinToString(" ").ifEmpty { null }

  val schema = (merged?.let { JsonObject(body + ("description" to JsonPrimitive(it))) } ?: body).hoistSealedDefs()
  return JsonSchemaSpec(name, merged, schema)
}

fun unwrapValueType(kClass: KClass<*>): KType {
  val visited = mutableSetOf<KClass<*>>()
  var currentClass = kClass

  while (currentClass.isValue) {
    if (!visited.add(currentClass)) {
      logger.warn { "Detected value class cycle at ${currentClass.qualifiedName}, fallback to string" }
      return typeOf<String>()
    }

    val innerProp = currentClass.memberProperties.firstOrNull()
      ?: error("Value class ${currentClass.simpleName} has no properties")

    val nextType = innerProp.returnType
    val nextClassifier = nextType.classifier
    if (nextClassifier is KClass<*>) {
      currentClass = nextClassifier
    } else {
      return nextType
    }
  }
  return currentClass.starProjectedType
}


inline fun <reified K : Enum<K>, reified V> toEnumMapJsonSchema(
  name: String,
  description: String? = null
): JsonSchemaSpec {
  val keyClass = K::class
  val valueType = typeOf<V>()

  val schema = buildJsonObject {
    put("type", "object")
    put("description", description ?: "Map keyed by ${keyClass.simpleName} enum. Every key listed under properties is required.")

    putJsonObject("properties") {
      keyClass.java.enumConstants.forEach { enumVal ->
        val serialName = getEnumSerialName(keyClass, enumVal)
        putJsonObject(serialName) {
          put("type", valueType.toJsonSchemaType())
          valueType.toJsonSchemaFormat()?.let { put("format", it) }
        }
      }
    }

    putJsonArray("required") {
      keyClass.java.enumConstants.forEach { enumVal ->
        add(JsonPrimitive(getEnumSerialName(keyClass, enumVal)))
      }
    }

    put("additionalProperties", JsonPrimitive(false))
  }

  return JsonSchemaSpec(name, description, schema)
}

// Extension function to process class properties recursively
private fun JsonObjectBuilder.processClassProperties(kClass: KClass<*>, visited: MutableSet<KClass<*>>) {
  // 加入 visited set，如果已存在表示循環參照
  if (!visited.add(kClass)) {
    logger.warn { "Detected circular reference at ${kClass.qualifiedName}, using \$ref placeholder" }
    return
  }

  try {
    kClass.orderedProperties().forEach { property ->
      val propName = property.findAnnotation<SerialName>()?.value ?: property.name
      putJsonObject(propName) {
        // 同 [toJsonSchemaType] 的理由：先剝掉 nullability，否則 `List<X>?` / `Map<K,V>?`
        // 會漏到 nested-object 分支被反射展開。是否 required 另由 [addRequiredFields] 依
        // `isMarkedNullable` 判定，不受此處影響。
        val propertyType = property.returnType.withNullability(false)

        val classifier = propertyType.classifier
        // 防禦性處理 generic / star-projection
        if (classifier !is KClass<*>) return@putJsonObject

        // Handle Map types
        if (propertyType.isSubtypeOf(typeOf<Map<*, *>>())) {
          handleMapType(propertyType, visited)
        }
        // Handle List/Array types
        else if (propertyType.isSubtypeOf(typeOf<Collection<*>>()) || propertyType.isSubtypeOf(typeOf<Array<*>>())) {
          handleCollectionType(propertyType, visited)
          // 長度限制只有掛在集合屬性上才有意義 —— 掛在別處靜默忽略（見 [Size] 的 KDoc）
          property.findAnnotation<Size>()?.also { sz ->
            if (sz.min >= 0) put("minItems", sz.min)
            if (sz.max >= 0) put("maxItems", sz.max)
          }
        }
        // Handle Enum types
        else if (propertyType.classifier is KClass<*> && (propertyType.classifier as KClass<*>).java.isEnum) {
          handleEnumType(propertyType.classifier as KClass<*>)
        }
        // Handle nested object types
        else if (propertyType.toJsonSchemaType() == "object" && propertyType.classifier is KClass<*>) {
          handleObjectType(propertyType.classifier as KClass<*>, visited)
        }
        // Handle primitive types (including date/time with format)
        else {
          putTypeAndFormat(propertyType)
        }

        // 屬性層級的 @Description 最後放 —— 蓋過 handleEnumType 的 "Enum of X" 與
        // handleObjectType 的 class 層級 description（就近者勝）
        property.findAnnotation<Description>()?.value?.also { put("description", it) }
      }
    }
  } finally {
    // 離開時從 visited 移除，允許同一類別在不同分支出現
    visited.remove(kClass)
  }
}

/**
 * required = **非 nullable 且無預設值**。
 *
 * 2026-08-26 前只看 nullability：`memberProperties` 看不到預設值，於是
 * `val tiedWith: List<String> = emptyList()` 這種欄位也被列為必填，逼 LLM 每次都吐空陣列。
 * `primaryConstructor.parameters` 的 [kotlin.reflect.KParameter.isOptional] 看得到 ——
 * 有預設值的欄位漏填時 kotlinx 反序列化會自動補預設，本來就不必逼。
 * 真正的閘門欄位（如 `TriggerRule` 的四個計數）沒有預設值，不受影響。
 * 非建構子屬性維持舊規則（非 nullable → required）。
 */
private fun JsonObjectBuilder.addRequiredFields(kClass: KClass<*>) {
  val requiredProps = requiredNames(kClass)
  if (requiredProps.isNotEmpty()) {
    putJsonArray("required") {
      requiredProps.forEach { add(JsonPrimitive(it)) }
    }
  }
}

/** [addRequiredFields] 的判準：非 nullable 且無預設值的欄位名（`@SerialName` 優先），依宣告序 */
private fun requiredNames(kClass: KClass<*>): List<String> {
  val optionalParams: Set<String> = kClass.primaryConstructor?.parameters
    ?.filter { it.isOptional }?.mapNotNull { it.name }?.toSet() ?: emptySet()
  return kClass.orderedProperties()
    .filter { !it.returnType.isMarkedNullable && it.name !in optionalParams }
    .map { it.findAnnotation<SerialName>()?.value ?: it.name }
}

// Handle Map type properties, including nested collections and objects
private fun JsonObjectBuilder.handleMapType(mapType: KType, visited: MutableSet<KClass<*>>) {
  put("type", "object")
  val keyType = mapType.arguments.getOrNull(0)?.type
  val valueType = mapType.arguments.getOrNull(1)?.type

  if (keyType?.classifier is KClass<*> && (keyType.classifier as KClass<*>).java.isEnum) {
    val enumClass = keyType.classifier as KClass<*>
    val serialNames = enumClass.java.enumConstants.map { getEnumSerialName(enumClass, it) }

    // fail-closed：每個 enum key 都列進 required。
    //
    // 先前這裡沒有 required，description 還寫著「只回提到的 key、忽略沒提到的」——
    // schema 只在提示詞裡時，模型會照 fieldGuidance 把 12 個 key 填滿；一旦 schema 進了
    // API 層（Gemini responseSchema / Claude output_config），約束說 12 個都可省略，
    // 模型就真的省了：實測 Gemini 交 4/12、Claude 交 8/12，而反序列化照樣「成功」。
    // 只想要子集的呼叫端請用 [destiny.tools.ai.model.narrowEnumKeys]，把 properties 與 required
    // 一起收窄 —— 而不是靠一句散文請模型忽略。
    put("description", "Map keyed by ${enumClass.simpleName} enum. Every key listed under properties is required.")
    put("additionalProperties", JsonPrimitive(false))
    putJsonObject("properties") {
      serialNames.forEach { serialName ->
        putJsonObject(serialName) {
          addValueTypeSchema(valueType, visited)
        }
      }
    }
    putJsonArray("required") {
      serialNames.forEach { add(JsonPrimitive(it)) }
    }
  } else {
    putJsonObject("additionalProperties") {
      addValueTypeSchema(valueType, visited)
    }
  }
}

private fun JsonObjectBuilder.addValueTypeSchema(nullableValueType: KType?, visited: MutableSet<KClass<*>>) {
  val valueType = nullableValueType?.withNullability(false)
  if (valueType != null) {
    val valueClassifier = valueType.classifier
    when {
      valueType.isSubtypeOf(typeOf<Collection<*>>()) || valueType.isSubtypeOf(typeOf<Array<*>>()) ->
        handleCollectionType(valueType, visited)

      // 值又是 Map：要在 object 分支之前攔下，否則反射出的是 `kotlin.collections.Map` 的 JVM API（entries／keys／size／values）
      valueType.isSubtypeOf(typeOf<Map<*, *>>())                                            ->
        handleMapType(valueType, visited)

      valueType.toJsonSchemaType() == "object" && valueClassifier is KClass<*>              ->
        handleObjectType(valueClassifier, visited)

      // 同 [handleCollectionType] 的理由：Map 的值若是 enum，不攔就會丟失值域約束
      valueClassifier is KClass<*> && valueClassifier.java.isEnum                           ->
        handleEnumType(valueClassifier)

      else                                                                                  ->
        putTypeAndFormat(valueType)
    }
  } else {
    put("type", "string")
  }
}

// Handle Collection type properties (List, Array)
private fun JsonObjectBuilder.handleCollectionType(collectionType: KType, visited: MutableSet<KClass<*>>) {
  handleArrayOfElement(collectionType.arguments.firstOrNull()?.type, visited)
}

/**
 * 拆出「元素型別 → array schema」這一段，讓拿得到元素型別、卻拿不到 `List<E>` 這個 [KType]
 * 的呼叫端（[ListContainer] 的 `array` 欄位）也能重用，而不必去合成一個 KType。
 */
private fun JsonObjectBuilder.handleArrayOfElement(rawElementType: KType?, visited: MutableSet<KClass<*>>) {
  put("type", "array")

  // Add items schema based on the collection element type
  val elementType = rawElementType?.withNullability(false)
  if (elementType != null) {
    val elementClassifier = elementType.classifier
    putJsonObject("items") {
      // 元素是 Map：理由同 [addValueTypeSchema]
      if (elementType.isSubtypeOf(typeOf<Map<*, *>>())) {
        handleMapType(elementType, visited)
      } else if (elementType.toJsonSchemaType() == "object" && elementClassifier is KClass<*>) {
        // 循環參照：不展開、也不發 $ref —— 整份 schema 從不產出 definitions 區，
        // `#/definitions/X` 是指向不存在位置的懸空指標（LLM 多半容忍，嚴格驗證器不會）。
        // 改發一個帶說明的裸 object，讓模型知道「結構同外層的同名物件」。
        if (elementClassifier in visited) {
          put("type", "object")
          put("description", "Recursive ${elementClassifier.simpleName}: same structure as the enclosing ${elementClassifier.simpleName} object")
        } else if (handleSealedType(elementClassifier, visited)) {
          // 可序列化的 sealed 基底：anyOf 各子類別（見 handleSealedType）
        } else {
          // It's a list of objects, detail the object structure
          put("type", "object")
          putJsonObject("properties") {
            processClassProperties(elementClassifier, visited)
          }
          // Add required fields for the item class
          addRequiredFields(elementClassifier)
        }
      }
      // enum 元素：`toJsonSchemaType()` 對 enum 回 "string"，若不先攔就會掉到下面的
      // `putTypeAndFormat` 而**丟失值域約束** —— `List<EventType>` 會變成裸的
      // `{"type":"string"}`，模型可以寫出不存在的列舉值。純量欄位走
      // `processClassProperties` 的 enum 分支不受影響，只有集合元素與 Map 值有這個洞。
      else if (elementClassifier is KClass<*> && elementClassifier.java.isEnum) {
        handleEnumType(elementClassifier)
      } else {
        // Simple type (including date/time with format)
        putTypeAndFormat(elementType)
      }
    }
  }
}

// Handle Enum type properties
private fun JsonObjectBuilder.handleEnumType(enumClass: KClass<*>) {
  put("type", "string")
  put("description", "Enum of ${enumClass.simpleName}")
  putJsonArray("enum") {
    enumClass.java.enumConstants.forEach { enumValue ->
      add(JsonPrimitive(getEnumSerialName(enumClass, enumValue)))
    }
  }
}

// Handle Object type properties
private fun JsonObjectBuilder.handleObjectType(objectClass: KClass<*>, visited: MutableSet<KClass<*>>) {
  // 循環參照：同 handleCollectionType —— 不發懸空 $ref，發帶說明的裸 object
  if (objectClass in visited) {
    put("type", "object")
    put("description", "Recursive ${objectClass.simpleName}: same structure as the enclosing ${objectClass.simpleName} object")
    return
  }

  if (handleSealedType(objectClass, visited)) return

  put("type", "object")
  // class 層級的 @Description 作為巢狀物件的說明；屬性層級的 @Description 在外層後放、就近者勝
  objectClass.findAnnotation<Description>()?.value?.also { put("description", it) }
  putJsonObject("properties") {
    processClassProperties(objectClass, visited)
  }
  // Add required fields for the nested object
  addRequiredFields(objectClass)
}

/**
 * 可序列化的 sealed 基底 → `anyOf`，每個（非 sealed 的）子類別一個分支。回 false ＝ 不是這種型別，呼叫端照一般物件處理。
 *
 * ## 為什麼
 *
 * 沒有這一段時，`List<AbstractEvent>` 只產出基底的 abstract 屬性，加上 `additionalProperties:false`，
 * 只在子類別上的欄位（`date`、`from`／`to`）模型**不被允許**寫，反序列化因而失敗（2026-09-28 Opus 5.5 實跑）。
 *
 * ## 兩種聯集
 *
 * - **kotlinx 預設的 sealed 序列化**：JSON 帶判別欄位（預設 `type`，可用 `@JsonClassDiscriminator` 改名），值是子類別的 serial name。
 *   每個分支把判別欄位放在第一個、以單值 `enum` 鎖住、列為 required。值取自子類別 serializer 的 `descriptor.serialName`，
 *   與反序列化用的是同一個來源（沒有 `@SerialName` 時是完整類別名）
 * - **基底的 serializer 是 [JsonContentPolymorphicSerializer]**（依內容選子類別，例如「出現哪個 key」）：沒有判別欄位，
 *   分支就是子類別本身的 object schema。能不能區分由各分支的 required 欄位決定，交給那支 serializer
 *
 * 非 `@Serializable` 的 sealed 類別（找不到 serializer）不走這裡，維持舊行為（只列基底的 abstract 屬性）。
 * `data object` 子類別的分支只有判別欄位。
 *
 * 同一個 sealed 基底在 schema 裡出現兩次以上時，由 [hoistSealedDefs] 搬進 `$defs`、出現處改成 `$ref`（只出現一次就內嵌）。
 *
 * ⚠️ Claude 的 structured output 對整份 schema 有上限：`anyOf`（或 type array）的參數至多 16 個、可省略的參數至多 24 個，
 * 而且編譯後的 grammar 不能太大（`The compiled grammar is too large`）。2026-11-03 實測（destiny-core-impl `ClaudeSealedSchemaTest`）：
 * 8 種精簡的子類別內嵌 3 次就超過，搬進 `$defs` 就過；子類別各帶 enum 與多個欄位時，6 種就超過 —— 上限看整份 grammar 的大小，不是子類別數
 */
@OptIn(ExperimentalSerializationApi::class)
private fun JsonObjectBuilder.handleSealedType(kClass: KClass<*>, visited: MutableSet<KClass<*>>): Boolean {
  if (!kClass.isSealed) return false
  val serializer = serializerOrNull(kClass.starProjectedType) ?: return false
  val contentBased = serializer is JsonContentPolymorphicSerializer<*>
  if (!contentBased && serializer.descriptor.kind != PolymorphicKind.SEALED) return false

  val discriminator: String? = if (contentBased) null
    else kClass.findAnnotation<JsonClassDiscriminator>()?.discriminator ?: "type"

  fun leaves(k: KClass<*>): List<KClass<*>> = k.sealedSubclasses.flatMap { if (it.isSealed) leaves(it) else listOf(it) }
  fun serialNameOf(leaf: KClass<*>): String = serializerOrNull(leaf.starProjectedType)?.descriptor?.serialName ?: leaf.qualifiedName!!

  if (!visited.add(kClass)) {
    put("type", "object")
    put("description", "Recursive ${kClass.simpleName}: same structure as the enclosing ${kClass.simpleName} object")
    return true
  }
  try {
    // 暫時的記號：schema 建完後由 [hoistSealedDefs] 決定內嵌或搬進 $defs，並把記號拿掉。
    // class 層級的 @Description 放在記號裡，不放節點上 —— 屬性層級的 @Description 會蓋掉節點上的 description，兩者要分得開
    putJsonObject(SEALED_MARK) {
      put("class", kClass.qualifiedName ?: kClass.toString())
      put("name", kClass.simpleName ?: "Union")
      kClass.findAnnotation<Description>()?.value?.also { put("description", it) }
    }
    putJsonArray("anyOf") {
      // 分支依類別名排序（`sealedSubclasses` 與 kotlinx 的 sealed 描述都是這個順序；執行期拿不到宣告序）
      leaves(kClass).forEach { leaf ->
        addJsonObject {
          put("type", "object")
          leaf.findAnnotation<Description>()?.value?.also { put("description", it) }
          val serialName = serialNameOf(leaf)
          putJsonObject("properties") {
            discriminator?.also { d ->
              putJsonObject(d) {
                put("type", "string")
                putJsonArray("enum") { add(JsonPrimitive(serialName)) }
              }
            }
            if (leaf.objectInstance == null) processClassProperties(leaf, visited)
          }
          val required = listOfNotNull(discriminator) + (if (leaf.objectInstance == null) requiredNames(leaf) else emptyList())
          if (required.isNotEmpty()) putJsonArray("required") { required.forEach { add(JsonPrimitive(it)) } }
        }
      }
    }
  } finally {
    visited.remove(kClass)
  }
  return true
}

/** [handleSealedType] 留在 sealed 節點上的暫時記號；[hoistSealedDefs] 處理完就拿掉，不會出現在送出的 schema 裡 */
private const val SEALED_MARK = "x-destiny-sealed"

/**
 * 把 [handleSealedType] 標記過的 sealed 聯集收尾：同一個類別出現兩次以上的搬進根節點的 `$defs`（key 是類別的 simple name，撞名時加序號），
 * 出現處改成 `{"$ref": "#/$defs/X"}`；只出現一次的就地內嵌。記號一律拿掉。
 *
 * ## 為什麼
 *
 * 星盤導演的腳本裡，同一個「目標」聯集會出現在鏡頭、highlight、每一步的 draw —— 全部內嵌的話，grammar 隨出現次數倍增，
 * Claude 直接拒收；搬進 `$defs` 之後，同一份 schema 就過了（2026-11-03 實測，見 [handleSealedType]）。
 *
 * - class 層級的 `@Description` 放在 `$defs` 的定義上（內嵌時放在節點上，節點自己已有 description 的話以節點的為準）
 * - 出現處的其他欄位（屬性層級的 `@Description`）留在 `$ref` 旁邊
 * - 由內往外處理：定義裡的巢狀 sealed 也照同一規則（出現兩次以上就引用）
 */
internal fun JsonObject.hoistSealedDefs(): JsonObject {
  val counts = mutableMapOf<String, Int>()
  fun count(e: JsonElement) {
    when (e) {
      is JsonObject -> {
        (e[SEALED_MARK] as? JsonObject)?.get("class")?.jsonPrimitive?.content?.also { counts.merge(it, 1, Int::plus) }
        e.forEach { (k, v) -> if (k != SEALED_MARK) count(v) }
      }
      is JsonArray  -> e.forEach(::count)
      else          -> Unit
    }
  }
  count(this)
  if (counts.isEmpty()) return this

  val keyOf = mutableMapOf<String, String>()      // class → $defs key
  val defs = linkedMapOf<String, JsonObject>()    // $defs key → 定義

  fun transform(e: JsonElement): JsonElement = when (e) {
    is JsonArray  -> JsonArray(e.map(::transform))
    is JsonObject -> {
      val children = JsonObject(e.filterKeys { it != SEALED_MARK }.mapValues { (_, v) -> transform(v) })
      val mark = e[SEALED_MARK] as? JsonObject
      if (mark == null) children
      else {
        val cls = mark["class"]!!.jsonPrimitive.content
        val classDesc = mark["description"]?.jsonPrimitive?.content
        if (counts.getValue(cls) < 2) {
          if (classDesc != null && "description" !in children) JsonObject(children + ("description" to JsonPrimitive(classDesc))) else children
        } else {
          val key = keyOf.getOrPut(cls) {
            val base = mark["name"]!!.jsonPrimitive.content
            generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base$it" }.first { it !in keyOf.values }
          }
          if (key !in defs) {
            defs[key] = JsonObject(buildMap {
              classDesc?.also { put("description", JsonPrimitive(it)) }
              put("anyOf", children["anyOf"]!!)
            })
          }
          // 出現處：$ref ＋ 呼叫端加上的欄位（屬性層級的 description）
          JsonObject(buildMap {
            put("\$ref", JsonPrimitive("#/\$defs/$key"))
            children.forEach { (k, v) -> if (k != "anyOf") put(k, v) }
          })
        }
      }
    }
    else          -> e
  }

  val body = transform(this).jsonObject
  return if (defs.isEmpty()) body else JsonObject(body + ("\$defs" to JsonObject(defs)))
}
