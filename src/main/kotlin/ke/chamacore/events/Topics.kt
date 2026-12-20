package ke.chamacore.events

import ke.chamacore.config.ChamaProperties
import org.apache.kafka.clients.admin.NewTopic
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.kafka.config.TopicBuilder

@Configuration
class Topics {
    /** Created on start-up where allowed (local Kafka); on Event Hubs it comes from infra/main.bicep. */
    @Bean
    fun eventsTopic(props: ChamaProperties): NewTopic = TopicBuilder.name(props.events.topic).partitions(3).replicas(1).build()
}
