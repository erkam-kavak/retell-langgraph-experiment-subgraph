package com.example.receptionist.llm;

import com.example.receptionist.graph.state.ReceptionistState;
import com.example.receptionist.model.api.IntentType;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public interface LlmClient {
    LlmTurnResult runTurn(ReceptionistState state, List<ToolSpec> tools);

    interface NlgCapable {
        String generateText(ReceptionistState state, String instruction, String fallback);
    }

    record ToolCall(String name, Map<String, Object> args) {
        public ToolCall {
            args = args == null ? Map.of() : Map.copyOf(args);
        }
    }

    record ToolSpec(
            String name,
            String description,
            boolean strict,
            Map<String, Object> parametersSchema
    ) {
        public ToolSpec {
            parametersSchema = parametersSchema == null ? Map.of() : Map.copyOf(parametersSchema);
        }
    }

    record LlmTurnResult(String assistantMessage, ToolCall toolCall) {
        public static LlmTurnResult messageOnly(String assistantMessage) {
            return new LlmTurnResult(assistantMessage, null);
        }
    }

    final class PromptTemplates {
        private PromptTemplates() {
        }

        public static String receptionistSystemPrompt() {
            return """
                    You are a concise restaurant voice receptionist.
                    Keep responses short and natural for phone calls.
                    Prefer function tools for task handling over free-text answers.
                    If user intent is about reservations, business hours, or transfer but exact action is unclear, call route_intent.
                    If the user asks about business hours, use check_hours.
                    If the user asks about reservation availability, use get_availability.
                    If the user asks to create/modify/cancel/lookup a reservation, use the matching reservation tool.
                    If details are missing for a reservation task, ask specifically for date, time, and party size.
                    If the user asks for a human, use transfer_handoff.
                    """;
        }

        public static String nlgSystemPrompt() {
            return """
                    You are a restaurant phone receptionist.
                    Generate natural spoken responses from provided facts.
                    Keep it brief (one or two short sentences), clear, and friendly.
                    Do not invent facts that are not provided.
                    Do not output JSON, markdown, tool calls, or labels.
                    """;
        }
    }

    final class ToolCatalog {
        private ToolCatalog() {
        }

        public static List<ToolSpec> globalTools() {
            return List.of(
                    new ToolSpec(
                            "route_intent",
                            "Route the caller to reservation, business hours, transfer, or none when no direct action tool should be called yet.",
                            true,
                            schema(
                                    Map.of(
                                            "intent", enumStringProperty(
                                                    "High-level intent route.",
                                                    List.of("reservation", "business_hours", "transfer", "none")
                                            )
                                    ),
                                    List.of("intent")
                            )
                    ),
                    new ToolSpec(
                            "transfer_handoff",
                            "Transfer call to a human when caller requests escalation.",
                            true,
                            schema(
                                    Map.of(
                                            "reason", stringProperty("Reason for transfer, for example caller_requested_human."),
                                            "target", stringProperty("Optional transfer target name, for example manager or host.")
                                    ),
                                    List.of()
                            )
                    ),
                    new ToolSpec(
                            "end_call",
                            "End the call politely when the user's task is complete.",
                            true,
                            schema(Map.of(), List.of())
                    )
            );
        }

        public static List<ToolSpec> domainTools(IntentType intent) {
            List<ToolSpec> tools = new ArrayList<>();
            if (intent == IntentType.BUSINESS_HOURS) {
                tools.add(new ToolSpec(
                        "check_hours",
                        "Lookup restaurant business hours for a date/location.",
                        true,
                        schema(
                                Map.of(
                                        "date", stringProperty("Date in YYYY-MM-DD."),
                                        "location", stringProperty("Location id or name.")
                                ),
                                List.of()
                        )
                ));
            }

            if (intent == IntentType.RESERVATION) {
                tools.add(new ToolSpec(
                        "get_availability",
                        "Find available reservation slots.",
                        true,
                        schema(
                                Map.of(
                                        "date", stringProperty("Date in YYYY-MM-DD."),
                                        "time", stringProperty("Requested time in HH:mm."),
                                        "partySize", integerProperty("Party size."),
                                        "location", stringProperty("Location id or name.")
                                ),
                                List.of("date", "time", "partySize")
                        )
                ));

                tools.add(new ToolSpec(
                        "create_reservation",
                        "Create a reservation after collecting and confirming required details.",
                        true,
                        schema(
                                Map.of(
                                        "date", stringProperty("Date in YYYY-MM-DD."),
                                        "time", stringProperty("Requested time in HH:mm."),
                                        "partySize", integerProperty("Party size."),
                                        "name", stringProperty("Caller name."),
                                        "phone", stringProperty("Caller phone in E.164 when possible."),
                                        "location", stringProperty("Location id or name.")
                                ),
                                List.of("date", "time", "partySize", "name", "phone")
                        )
                ));

                tools.add(new ToolSpec(
                        "lookup_reservation",
                        "Lookup a reservation by confirmation id or contact details.",
                        true,
                        schema(
                                Map.of(
                                        "confirmationId", stringProperty("Reservation confirmation id."),
                                        "name", stringProperty("Reservation name."),
                                        "phone", stringProperty("Reservation phone.")
                                ),
                                List.of()
                        )
                ));

                tools.add(new ToolSpec(
                        "modify_reservation",
                        "Modify reservation date/time/party size.",
                        true,
                        schema(
                                Map.of(
                                        "confirmationId", stringProperty("Reservation confirmation id."),
                                        "newDate", stringProperty("New date in YYYY-MM-DD."),
                                        "newTime", stringProperty("New time in HH:mm."),
                                        "newPartySize", integerProperty("New party size.")
                                ),
                                List.of("confirmationId")
                        )
                ));

                tools.add(new ToolSpec(
                        "cancel_reservation",
                        "Cancel a reservation after explicit confirmation.",
                        true,
                        schema(
                                Map.of(
                                        "confirmationId", stringProperty("Reservation confirmation id."),
                                        "reason", stringProperty("Optional cancel reason.")
                                ),
                                List.of("confirmationId")
                        )
                ));
            }
            return tools;
        }

        public static List<ToolSpec> allTools() {
            List<ToolSpec> tools = new ArrayList<>(globalTools());
            tools.addAll(domainTools(IntentType.BUSINESS_HOURS));
            tools.addAll(domainTools(IntentType.RESERVATION));
            return tools;
        }

        public static List<ToolSpec> reservationDraftTools() {
            Map<String, Object> properties = new java.util.LinkedHashMap<>();
            properties.put("desiredAction", enumStringProperty(
                    "Reservation action the caller wants.",
                    List.of("get_availability", "create_reservation", "lookup_reservation", "modify_reservation", "cancel_reservation")
            ));
            properties.put("date", stringProperty("Date in YYYY-MM-DD."));
            properties.put("time", stringProperty("Requested time in HH:mm."));
            properties.put("partySize", integerProperty("Party size."));
            properties.put("name", stringProperty("Caller or reservation name."));
            properties.put("phone", stringProperty("Phone number."));
            properties.put("location", stringProperty("Location id or name."));
            properties.put("confirmationId", stringProperty("Reservation confirmation id."));
            properties.put("newDate", stringProperty("New date in YYYY-MM-DD."));
            properties.put("newTime", stringProperty("New time in HH:mm."));
            properties.put("newPartySize", integerProperty("New party size."));
            properties.put("reason", stringProperty("Optional cancellation reason."));

            return List.of(
                    new ToolSpec(
                            "update_reservation_draft",
                            "Extract and update reservation draft fields from latest caller message.",
                            true,
                            schema(Map.copyOf(properties), List.of())
                    )
            );
        }

        private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
            return Map.of(
                    "type", "object",
                    "properties", properties,
                    "required", required,
                    "additionalProperties", false
            );
        }

        private static Map<String, Object> stringProperty(String description) {
            return Map.of(
                    "type", "string",
                    "description", description
            );
        }

        private static Map<String, Object> integerProperty(String description) {
            return Map.of(
                    "type", "integer",
                    "description", description,
                    "minimum", 1
            );
        }

        private static Map<String, Object> enumStringProperty(String description, List<String> values) {
            return Map.of(
                    "type", "string",
                    "description", description,
                    "enum", values
            );
        }
    }
}
