package com.tomato.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.tomato.support.SupportDtos.*;
import static org.junit.jupiter.api.Assertions.*;

class GroqSupportClientTest {

    @Test
    void sendsRealToolResultsBackToGroq() throws Exception {

        ObjectMapper mapper = new ObjectMapper();

        AtomicInteger requestCount = new AtomicInteger();

        AtomicReference<JsonNode> firstRequest =
                new AtomicReference<>();

        AtomicReference<JsonNode> secondRequest =
                new AtomicReference<>();

        HttpServer server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0),
                0
        );

        server.createContext(
                "/openai/v1/chat/completions",
                exchange -> {

                    JsonNode requestBody = mapper.readTree(
                            exchange.getRequestBody()
                    );

                    int count = requestCount.incrementAndGet();

                    String response;

                    if (count == 1) {

                        firstRequest.set(requestBody);

                        response = """
                            {
                              "choices": [
                                {
                                  "finish_reason": "tool_calls",
                                  "message": {
                                    "role": "assistant",
                                    "content": null,
                                    "tool_calls": [
                                      {
                                        "id": "call_1",
                                        "type": "function",
                                        "function": {
                                          "name": "get_delay_reason",
                                          "arguments": "{}"
                                        }
                                      }
                                    ]
                                  }
                                }
                              ]
                            }
                            """;

                    } else {

                        secondRequest.set(requestBody);

                        response = """
                            {
                              "choices": [
                                {
                                  "finish_reason": "stop",
                                  "message": {
                                    "role": "assistant",
                                    "content": "DELAY"
                                  }
                                }
                              ]
                            }
                            """;
                    }

                    byte[] bytes = response.getBytes(
                            StandardCharsets.UTF_8
                    );

                    exchange.getResponseHeaders().set(
                            "Content-Type",
                            "application/json"
                    );

                    exchange.sendResponseHeaders(
                            200,
                            bytes.length
                    );

                    try (var output =
                                 exchange.getResponseBody()) {

                        output.write(bytes);
                    }

                    exchange.close();
                }
        );

        server.start();

        try {

            SupportToolRegistry registry =
                    new SupportToolRegistry(mapper);

            GroqSupportClient client =
                    new GroqSupportClient(
                            mapper,
                            registry,
                            "groq",
                            "test-key",
                            "openai/gpt-oss-20b",
                            "http://127.0.0.1:"
                                    + server.getAddress().getPort()
                                    + "/openai/v1/chat/completions",
                            5
                    );

            Facts facts = new Facts(
                    "READY",
                    "SUCCEEDED",
                    false,
                    null,
                    null,
                    DelayReason.NO_RIDER_FOUND
            );

            Intent intent = client.chooseIntent(
                    "Why is my order late?",
                    facts
            );

            assertEquals(Intent.DELAY, intent);

            assertEquals(2, requestCount.get());

            assertEquals(
                    "required",
                    firstRequest.get()
                            .path("tool_choice")
                            .asText()
            );

            assertEquals(
                    "none",
                    secondRequest.get()
                            .path("tool_choice")
                            .asText()
            );

            boolean correctToolResult = false;

            for (JsonNode message :
                    secondRequest.get().path("messages")) {

                if ("tool".equals(
                        message.path("role").asText()
                )) {

                    JsonNode result = mapper.readTree(
                            message.path("content").asText()
                    );

                    correctToolResult =
                            "call_1".equals(
                                    message.path("tool_call_id")
                                            .asText()
                            )
                                    && "NO_RIDER_FOUND".equals(
                                    result.path("delay_reason")
                                            .asText()
                            );
                }
            }

            assertTrue(correctToolResult);

        } finally {

            server.stop(0);
        }
    }

    @Test
    void rejectsUnauthorizedToolArguments() throws Exception {

        ObjectMapper mapper = new ObjectMapper();

        SupportToolRegistry registry =
                new SupportToolRegistry(mapper);

        Facts facts = new Facts(
                "READY",
                "SUCCEEDED",
                false,
                null,
                null,
                DelayReason.NO_RIDER_FOUND
        );

        JsonNode maliciousArguments = mapper.readTree("""
            {
              "order_id": "another-customers-order"
            }
            """);

        assertThrows(
                IllegalArgumentException.class,
                () -> registry.execute(
                        "get_order_status",
                        maliciousArguments,
                        facts
                )
        );
    }
}