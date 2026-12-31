package io.runcycles.protocol.api.config;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverters;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class WebConfigTest {

    @Test
    void removesOnlyTheYamlConverter() {
        // Without the configuration Spring registers YAML, because springdoc brings the library.
        List<List<MediaType>> expected = supportedTypes(HttpMessageConverters.forServer().registerDefaults());
        assertThat(expected.removeIf(types -> types.contains(MediaType.APPLICATION_YAML))).isTrue();

        HttpMessageConverters.ServerBuilder builder = HttpMessageConverters.forServer().registerDefaults();
        new WebConfig().configureMessageConverters(builder);

        assertThat(supportedTypes(builder)).isEqualTo(expected);
    }

    private static List<List<MediaType>> supportedTypes(HttpMessageConverters.ServerBuilder builder) {
        List<List<MediaType>> types = new ArrayList<>();
        builder.build().forEach(converter -> types.add(converter.getSupportedMediaTypes()));
        return types;
    }
}
