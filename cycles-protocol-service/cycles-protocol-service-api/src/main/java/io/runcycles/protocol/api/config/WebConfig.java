package io.runcycles.protocol.api.config;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverters;
import org.springframework.web.accept.HeaderContentNegotiationStrategy;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.servlet.config.annotation.ContentNegotiationConfigurer;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import java.util.List;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    private static final PathPattern API_PATHS = PathPatternParser.defaultInstance.parse("/v1/**");

    /**
     * Stops the API from reading and writing YAML; the protocol spec declares only JSON.
     * springdoc puts a YAML library on the classpath, so Spring also registers a YAML
     * converter. That converter does not use this server's Jackson settings: it accepts
     * unknown fields, which a JSON body gets a 400 for.
     */
    @Override
    public void configureMessageConverters(HttpMessageConverters.ServerBuilder builder) {
        builder.configureMessageConvertersList(converters -> converters.removeIf(
            converter -> converter.getSupportedMediaTypes().contains(MediaType.APPLICATION_YAML)));
    }

    /**
     * API operations always write JSON, the only type that the spec declares, whatever the
     * {@code Accept} header says (RFC 9110, section 12.4.1, permits this). Spring would check
     * the header only after the controller has run, so a client could create a reservation and
     * never learn its ID. Other paths, such as the actuator, still use the header.
     */
    @Override
    public void configureContentNegotiation(ContentNegotiationConfigurer configurer) {
        HeaderContentNegotiationStrategy acceptHeader = new HeaderContentNegotiationStrategy();
        configurer.strategies(List.of(request -> isApiRequest(request)
            ? List.of(MediaType.APPLICATION_JSON) : acceptHeader.resolveMediaTypes(request)));
    }

    private static boolean isApiRequest(NativeWebRequest request) {
        // The parsed path is what Spring routes by, so /v%31/ counts as /v1/ here too.
        HttpServletRequest servletRequest = request.getNativeRequest(HttpServletRequest.class);
        return ServletRequestPathUtils.hasParsedRequestPath(servletRequest) && API_PATHS.matches(
            ServletRequestPathUtils.getParsedRequestPath(servletRequest).pathWithinApplication());
    }
}
