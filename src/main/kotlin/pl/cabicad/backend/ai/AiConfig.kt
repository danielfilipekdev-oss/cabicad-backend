package pl.cabicad.backend.ai

import com.fasterxml.jackson.core.StreamReadConstraints
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.servlet.HandlerInterceptor
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import java.net.InetAddress

@Configuration
@EnableConfigurationProperties(AiProperties::class)
class AiConfig(private val properties: AiProperties) : WebMvcConfigurer {

    /** The AI endpoints only for this computer, unless `cabicad.ai.allow-remote` (see `AiProperties.allowRemote`). */
    override fun addInterceptors(registry: InterceptorRegistry) {
        registry.addInterceptor(object : HandlerInterceptor {
            override fun preHandle(request: jakarta.servlet.http.HttpServletRequest, response: jakarta.servlet.http.HttpServletResponse, handler: Any): Boolean {
                if (properties.allowRemote || isLoopback(request.remoteAddr)) return true
                throw AiForbiddenException("Funkcje AI są dostępne tylko z komputera, na którym działa backend (cabicad.ai.allow-remote).")
            }
        }).addPathPatterns("/api/ai/**", "/api/settings/ai", "/api/settings/ai/**")
    }

    private fun isLoopback(address: String?): Boolean =
        // remoteAddr is an IP literal; anything else (a host name) is not looked up
        address != null && address.all { it.isDigit() || it in "abcdefABCDEF.:%" } &&
            runCatching { InetAddress.getByName(address).isLoopbackAddress }.getOrDefault(false)

    /**
     * Attachments travel as Base64 strings in JSON (a 10 MB PDF ≈ 14 M characters) – above Jackson's default
     * limit of a string (20 M characters with all the turns); the request limits themselves are in `PlanChatService`.
     */
    @Bean
    fun largeJsonStrings() = Jackson2ObjectMapperBuilderCustomizer { builder ->
        builder.postConfigurer { mapper ->
            mapper.factory.setStreamReadConstraints(StreamReadConstraints.builder().maxStringLength(MAX_JSON_STRING).build())
        }
    }

    companion object {
        const val MAX_JSON_STRING = 60_000_000
    }
}
