package com.example

import com.example.data.api.GeminiRequest
import com.example.data.api.GeminiContent
import com.example.data.api.GeminiPart
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import org.junit.Test

class ExampleUnitTest {
  @Test
  fun testSerialization() {
    val moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()
    // Test with Map based tools
    val request = MapGeminiRequest(
        contents = listOf(GeminiContent(parts = listOf(GeminiPart(text = "Hello")))),
        tools = listOf(mapOf("googleSearch" to emptyMap<String, Any>()))
    )
    val adapter = moshi.adapter(MapGeminiRequest::class.java)
    val json = adapter.toJson(request)
    println("MAP_SERIALIZED_JSON: $json")
  }
}

@com.squareup.moshi.JsonClass(generateAdapter = true)
data class MapGeminiRequest(
    val contents: List<GeminiContent>,
    val tools: List<Map<String, Any>>? = null
)
