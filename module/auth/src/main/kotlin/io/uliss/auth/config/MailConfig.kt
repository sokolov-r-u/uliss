package io.uliss.auth.config

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor

@Configuration
class MailConfig {
    @Bean(defaultCandidate = false)
    fun deliveryExecutor() = ThreadPoolTaskExecutor().apply {
        corePoolSize = 4
        maxPoolSize = 4
        setQueueCapacity(100)
        setThreadNamePrefix("registration-mail-")
    }
}
