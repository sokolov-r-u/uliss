package io.uliss.note_service.policy

import io.uliss.note_service.outbox.OutboxEventType
import io.uliss.note_service.outbox.OutboxProperties
import org.junit.jupiter.api.Test
import org.springframework.ai.model.openai.autoconfigure.OpenAiResponsesChatProperties
import org.springframework.ai.model.openai.autoconfigure.OpenAiCommonProperties
import org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingProperties
import java.time.Duration
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import org.springframework.core.io.FileSystemResource
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OutboxLeasePolicyTest {

    // Fixed inputs for the lease formula (embedding 60s with one retry, chat on SDK defaults: 60s, 3 retries);
    // the shipped application.yaml is checked against the agreed bound separately.
    private fun embedding(timeout: Duration = Duration.ofSeconds(60), maxRetries: Int = 1) =
        OpenAiEmbeddingProperties().apply {
            this.timeout = timeout
            this.maxRetries = maxRetries
        }

    private fun policy(
        common: OpenAiCommonProperties = OpenAiCommonProperties(),
        chat: OpenAiResponsesChatProperties = OpenAiResponsesChatProperties(),
        embedding: OpenAiEmbeddingProperties = embedding(),
    ) = OutboxLeasePolicy(OpenAiCallBudget(common, chat, embedding), OutboxProperties(leaseSafetyFactor = 1.3))

    @Test
    fun `index lease covers every embedding attempt and the maximum Retry-After`() {
        // (60s * 2 calls + 8s Retry-After) * 1.3
        assertEquals(Duration.ofMillis(166_400), policy().leaseFor(OutboxEventType.NOTE_INDEX_REQUESTED))
    }

    @Test
    fun `summary lease adds the Responses calls with SDK defaults and their retry delays`() {
        // (128s embeddings + 264s Responses) * 1.3
        assertEquals(Duration.ofMillis(509_600), policy().leaseFor(OutboxEventType.NOTE_SUMMARY_REQUESTED))
    }

    @Test
    fun `summary update lease matches the summary lease`() {
        val policy = policy()
        assertEquals(
            policy.leaseFor(OutboxEventType.NOTE_SUMMARY_REQUESTED),
            policy.leaseFor(OutboxEventType.NOTE_SUMMARY_UPDATE_REQUESTED),
        )
    }

    @Test
    fun `summary branch lease matches the summary lease`() {
        val policy = policy()
        assertEquals(
            policy.leaseFor(OutboxEventType.NOTE_SUMMARY_REQUESTED),
            policy.leaseFor(OutboxEventType.NOTE_SUMMARY_BRANCH_REQUESTED),
        )
    }

    @Test
    fun `resummarize lease matches the summary lease`() {
        val policy = policy()
        assertEquals(
            policy.leaseFor(OutboxEventType.NOTE_SUMMARY_REQUESTED),
            policy.leaseFor(OutboxEventType.NOTE_RESUMMARIZE_REQUESTED),
        )
    }

    @Test
    fun `profile refresh lease covers two chat calls, an update and a compact, and no embedding`() {
        // 264s Responses, twice, with a 1.3 safety factor
        assertEquals(Duration.ofMillis(686_400), policy().leaseFor(OutboxEventType.USER_PROFILE_REFRESH_REQUESTED))
    }

    @Test
    fun `chat-level timeout and retries take precedence over the common ones`() {
        val chat = OpenAiResponsesChatProperties().apply {
            timeout = Duration.ofSeconds(300)
            maxRetries = 1
        }

        // (128s embeddings + 608s Responses) * 1.3
        assertEquals(
            Duration.ofMillis(956_800),
            policy(chat = chat).leaseFor(OutboxEventType.NOTE_SUMMARY_REQUESTED),
        )
    }

    @Test
    fun `common OpenAI timeout applies to chat when chat sets none`() {
        val common = OpenAiCommonProperties().apply { timeout = Duration.ofSeconds(120) }
        val embedding = embedding(timeout = Duration.ofSeconds(30))

        // (68s embeddings + 504s Responses) * 1.3
        assertEquals(
            Duration.ofMillis(743_600),
            policy(common = common, embedding = embedding).leaseFor(OutboxEventType.NOTE_SUMMARY_REQUESTED),
        )
    }

    @Test
    fun `the lease budgets an eight-second delay for each retry`() {
        val chat = OpenAiResponsesChatProperties().apply { maxRetries = 6 }

        // (128s embeddings + 468s Responses) * 1.3
        assertEquals(
            Duration.ofMillis(774_800),
            policy(chat = chat).leaseFor(OutboxEventType.NOTE_SUMMARY_REQUESTED),
        )
    }

    @Test
    fun `the shipped configuration keeps a summary lease within six minutes`() {
        // Agreed bound (2026-10-15): a summary still running after its lease is abandoned, so the lease must stay short.
        // Test resources replace application.yaml on the classpath, so the shipped file is read from disk.
        val yaml = YamlPropertiesFactoryBean().apply { setResources(FileSystemResource("src/main/resources/application.yaml")) }
        val binder = Binder(MapConfigurationPropertySource(checkNotNull(yaml.getObject())))
        fun <T : Any> bind(prefix: String, type: Class<T>): T = binder.bind(prefix, type).orElseGet { type.getDeclaredConstructor().newInstance() }

        val policy = OutboxLeasePolicy(
            OpenAiCallBudget(
                bind("spring.ai.openai", OpenAiCommonProperties::class.java),
                bind("spring.ai.openai.responses", OpenAiResponsesChatProperties::class.java),
                bind("spring.ai.openai.embedding", OpenAiEmbeddingProperties::class.java),
            ),
            binder.bind("note.outbox", OutboxProperties::class.java).get(),
        )

        val lease = policy.leaseFor(OutboxEventType.NOTE_SUMMARY_REQUESTED)
        assertTrue(lease <= Duration.ofMinutes(6), "summary lease is $lease")
    }
}
