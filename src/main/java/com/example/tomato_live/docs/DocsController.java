package com.example.tomato_live.docs;

import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
public class DocsController {

    private final String openApiJson;

    public DocsController() {
        this.openApiJson = loadOpenApiSpec();
    }

    @GetMapping("/")
    public ResponseEntity<Map<String, Object>> root() {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("service", "Tomato Live");
        info.put("description", "Order dispatch and live tracking backend");
        info.put("docs", "/docs");
        info.put("openapi", "/v3/api-docs");
        info.put("health", "/actuator/health");
        return ResponseEntity.ok(info);
    }

    @GetMapping(value = {"/v3/api-docs", "/openapi.json"}, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> openApiSpec() {
        return ResponseEntity.ok(openApiJson);
    }

    @GetMapping(value = {"/docs", "/docs/"}, produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> swaggerUi() {
        String html = """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                  <meta charset="UTF-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
                  <title>Tomato Live API Docs</title>
                  <link rel="stylesheet" href="https://unpkg.com/swagger-ui-dist@5/swagger-ui.css" />
                  <style>
                    body { margin: 0; background: #fafafa; }
                    .topbar { display: none; }
                  </style>
                </head>
                <body>
                  <div id="swagger-ui"></div>
                  <script src="https://unpkg.com/swagger-ui-dist@5/swagger-ui-bundle.js"></script>
                  <script>
                    window.onload = function() {
                      SwaggerUIBundle({
                        url: '/openapi.json',
                        dom_id: '#swagger-ui',
                        deepLinking: true,
                        persistAuthorization: true,
                        presets: [SwaggerUIBundle.presets.apis]
                      });
                    };
                  </script>
                </body>
                </html>
                """;
        return ResponseEntity.ok(html);
    }

    private String loadOpenApiSpec() {
        try {
            ClassPathResource resource = new ClassPathResource("openapi.json");
            return new String(resource.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to load openapi.json from classpath", ex);
        }
    }
}
