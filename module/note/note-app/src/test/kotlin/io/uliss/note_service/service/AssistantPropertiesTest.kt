package io.uliss.note_service.service

import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.bind.BindException
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.io.FileSystemResource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AssistantPropertiesTest {
    @Test
    fun `application YAML binds explicit default chat temperature`() {
        val environment = StandardEnvironment()
        YamlPropertySourceLoader().load("application", FileSystemResource("src/main/resources/application.yaml"))
            .forEach { environment.propertySources.addFirst(it) }
        val assistant = Binder.get(environment).bind("note.assistant", AssistantProperties::class.java).get()
        assertEquals(1.0, assistant.temperature)
        assertEquals("none", assistant.reasoningEffort)
    }

    @Test
    fun `binds zero and upper limit without losing the explicit value`() {
        assertEquals(0.0, bind(mapOf("temperature" to "0")).temperature)
        assertEquals(2.0, bind(mapOf("temperature" to "2")).temperature)
    }

    @Test
    fun `rejects missing invalid and reasoning incompatible temperatures during binding`() {
        assertFailsWith<BindException> { bind(mapOf("verbosity" to "low")) }
        for (invalid in listOf("-0.1", "2.1", "NaN", "Infinity", "invalid")) {
            assertFailsWith<BindException> { bind(mapOf("temperature" to invalid)) }
        }
        assertFailsWith<BindException> { bind(mapOf("temperature" to "1", "reasoning-effort" to "medium")) }
    }

    private fun bind(properties: Map<String, String>): AssistantProperties =
        Binder(MapConfigurationPropertySource(properties.mapKeys { "note.assistant.${it.key}" }))
            .bind("note.assistant", AssistantProperties::class.java).get()
}
