package ke.chamacore.config

import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotEmpty
import jakarta.validation.constraints.Size
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.validation.annotation.Validated

@Validated
@ConfigurationProperties("chamacore")
data class ChamaProperties(
    @field:Valid val mpesa: Mpesa,
    @field:Valid val events: Events,
) {
    data class Mpesa(
        @field:NotBlank val shortcode: String,
        /** Secret part of the callback URL registered with Safaricom. */
        @field:Size(min = 32, message = "must be at least 32 characters (use a random value)")
        val callbackToken: String,
        /** Safaricom's callback source addresses; anything else is refused. */
        @field:NotEmpty val allowedCidrs: List<String>,
    )

    data class Events(
        @field:NotBlank val topic: String,
        val relayBatchSize: Int = 100,
    )
}
