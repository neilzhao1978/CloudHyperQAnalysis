package com.cib.hyperqcloud;

import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.url=jdbc:h2:mem:http_test;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE")
@ActiveProfiles("test")
@Import(WorkflowIntegrationTest.Fakes.class)
class HttpServerTest {
    @Value("${local.server.port}") int port;
    @Test void servesLoginAndProtectsApiOverRealHttp() throws Exception {
        var page = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/").toURL().openConnection();
        page.setConnectTimeout(5000);
        page.setReadTimeout(5000);
        try {
            assertThat(page.getResponseCode()).isEqualTo(200);
            assertThat(page.getHeaderField("Content-Security-Policy")).contains("default-src 'self'");
            assertThat(new String(page.getInputStream().readAllBytes(), StandardCharsets.UTF_8)).contains("Sign in", "/i18n.js");
        } finally { page.disconnect(); }
        // Translations must load before sign-in; API authentication still applies independently.
        var translations = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/i18n.js").toURL().openConnection();
        translations.setConnectTimeout(5000);
        translations.setReadTimeout(5000);
        try {
            assertThat(translations.getResponseCode()).isEqualTo(200);
            assertThat(new String(translations.getInputStream().readAllBytes(), StandardCharsets.UTF_8))
                    .contains("navigator.languages", "分析工作台");
        } finally { translations.disconnect(); }
        var api = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/api/jobs").toURL().openConnection();
        api.setConnectTimeout(5000);
        api.setReadTimeout(5000);
        try { assertThat(api.getResponseCode()).isEqualTo(401); }
        finally { api.disconnect(); }
    }
}
