package com.tomato.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.stereotype.Component;

import com.tomato.support.SupportDtos.Facts;

@Component
public class SupportToolRegistry {

    private final ObjectMapper mapper;

    public SupportToolRegistry(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public ArrayNode definitions() {

        ArrayNode tools = mapper.createArrayNode();

        tools.add(function(
                "get_order_status",
                "Returns the current order and payment status."
        ));

        tools.add(function(
                "get_order_tracking",
                "Returns rider assignment, availability and ETA."
        ));

        tools.add(function(
                "get_delay_reason",
                "Returns the backend-classified delay reason."
        ));

        return tools;
    }

    private ObjectNode function(
            String name,
            String description
    ) {

        ObjectNode tool = mapper.createObjectNode();

        tool.put("type", "function");

        ObjectNode function = tool.putObject("function");

        function.put("name", name);
        function.put("description", description);

        ObjectNode parameters = function.putObject("parameters");

        parameters.put("type", "object");
        parameters.putObject("properties");
        parameters.putArray("required");
        parameters.put("additionalProperties", false);

        return tool;
    }

    public ObjectNode execute(
            String name,
            JsonNode arguments,
            Facts facts
    ) {

        if (arguments == null
                || !arguments.isObject()
                || arguments.size() != 0) {

            throw new IllegalArgumentException(
                    "Tool arguments are not permitted"
            );
        }

        ObjectNode result = mapper.createObjectNode();

        switch (name) {

            case "get_order_status" -> {

                result.put("status", facts.status());

                result.put(
                        "payment_status",
                        facts.paymentStatus()
                );
            }

            case "get_order_tracking" -> {

                result.put("status", facts.status());

                result.put(
                        "rider_assigned",
                        facts.riderAssigned()
                );

                if (facts.riderOnline() == null) {
                    result.putNull("rider_online");
                } else {
                    result.put(
                            "rider_online",
                            facts.riderOnline().booleanValue()
                    );
                }

                if (facts.etaSeconds() == null) {
                    result.putNull("eta_seconds");
                } else {
                    result.put(
                            "eta_seconds",
                            facts.etaSeconds().longValue()
                    );
                }
            }

            case "get_delay_reason" -> {

                result.put("status", facts.status());

                result.put(
                        "delay_reason",
                        facts.delayReason().name()
                );
            }

            default -> throw new IllegalArgumentException(
                    "Unknown support tool"
            );
        }

        return result;
    }
}