package com.example.receptionist.llm;

import com.example.receptionist.config.AppConfig;
import com.example.receptionist.graph.state.ReceptionistState;
import com.example.receptionist.llm.LlmClient.LlmTurnResult;
import com.example.receptionist.llm.LlmClient.NlgCapable;
import com.example.receptionist.llm.LlmClient.PromptTemplates;
import com.example.receptionist.llm.LlmClient.ToolCall;
import com.example.receptionist.llm.LlmClient.ToolSpec;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.core.JsonValue;
import com.openai.models.ChatModel;
import com.openai.models.responses.EasyInputMessage;
import com.openai.models.responses.FunctionTool;
import com.openai.models.responses.Response;
import com.openai.models.responses.ResponseCreateParams;
import com.openai.models.responses.ResponseFunctionToolCall;
import com.openai.models.responses.ResponseInputItem;
import com.openai.models.responses.ResponseOutputItem;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashMap;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class OpenaiLlmClient implements LlmClient, NlgCapable {
    private static final Logger log = LoggerFactory.getLogger(OpenaiLlmClient.class);

    private final OpenAIClient client;
    private final String model;
    private final ObjectMapper objectMapper;
    private final String provider;
    private final String baseUrl;
    private final String apiKey;
    private final HttpClient httpClient;
    private final String compatChatCompletionsEndpoint;

    public OpenaiLlmClient(AppConfig.Llm config) {
        this.provider = config.provider();
        this.baseUrl = config.openaiBaseUrl();
        this.apiKey = resolveApiKey(config);
        this.client = buildClient(config, apiKey);
        this.model = config.llmModel();
        this.objectMapper = new ObjectMapper();
        this.httpClient = HttpClient.newBuilder().build();
        this.compatChatCompletionsEndpoint = resolveCompatChatCompletionsEndpoint(this.baseUrl);
        log.info(
                "OpenaiLlmClient init: model={} provider={} openai_key_present={} google_key_present={} base_url_present={} compat_endpoint={}",
                model,
                config.provider(),
                hasText(config.openaiApiKey()),
                hasText(config.googleApiKey()),
                hasText(config.openaiBaseUrl()),
                compatChatCompletionsEndpoint
        );
    }

    @Override
    public LlmTurnResult runTurn(ReceptionistState state, List<ToolSpec> tools) {
        if (isOpenAiCompat()) {
            return runTurnOpenAiCompat(state, tools);
        }

        if (client == null) {
            log.warn("LLM client not configured. Falling back to heuristic mode. model={}", model);
            return heuristicFallback(state);
        }

        try {
            List<ResponseInputItem> inputItems = buildInputItems(state);
            ResponseCreateParams.Builder params = ResponseCreateParams.builder()
                    .model(ChatModel.of(model))
                    .maxOutputTokens(220)
                    .instructions(PromptTemplates.receptionistSystemPrompt())
                    .inputOfResponse(inputItems);

            for (ToolSpec toolSpec : tools) {
                params.addTool(toFunctionTool(toolSpec));
            }

            Response response = client.responses().create(params.build());
            ToolCall toolCall = extractFirstToolCall(response);
            String assistantText = extractOutputText(response);
            if (assistantText == null || assistantText.isBlank()) {
                assistantText = defaultAssistantText(toolCall);
            }
            log.info("LLM turn completed. tool_call={} has_text={}", toolCall == null ? "none" : toolCall.name(), !assistantText.isBlank());
            return new LlmTurnResult(assistantText, toolCall);
        } catch (RuntimeException ex) {
            log.warn("LLM request failed, using heuristic fallback. reason={}", ex.getMessage());
            return heuristicFallback(state);
        }
    }

    private LlmTurnResult runTurnOpenAiCompat(ReceptionistState state, List<ToolSpec> tools) {
        if (!hasText(apiKey) || !hasText(compatChatCompletionsEndpoint)) {
            log.warn("OpenAI-compatible mode requires OPENAI_API_KEY and OPENAI_BASE_URL. Falling back to heuristic mode.");
            return heuristicFallback(state);
        }

        try {
            Map<String, Object> body = new HashMap<>();
            body.put("model", model);
            body.put("messages", buildCompatMessages(state));
            body.put("tools", buildCompatTools(tools));
            body.put("tool_choice", "auto");
            body.put("temperature", 0.2);
            body.put("stream", true);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(compatChatCompletionsEndpoint))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();

            HttpResponse<Stream<String>> response = httpClient.send(request, HttpResponse.BodyHandlers.ofLines());
            if (response.statusCode() >= 400) {
                String errorBody;
                try (Stream<String> lines = response.body()) {
                    errorBody = lines.collect(Collectors.joining("\n"));
                }
                throw new RuntimeException("status=" + response.statusCode()
                        + " endpoint=" + compatChatCompletionsEndpoint
                        + " model=" + model
                        + " body=" + truncate(errorBody, 300));
            }

            ChatCompatResult parsed;
            try (Stream<String> lines = response.body()) {
                parsed = parseCompatStreamingResponse(lines);
            }
            String assistantText = parsed.assistantText();
            ToolCall toolCall = parsed.toolCall();
            if (assistantText == null || assistantText.isBlank()) {
                assistantText = defaultAssistantText(toolCall);
            }
            log.info("LLM turn completed (openai_compat). tool_call={} has_text={}", toolCall == null ? "none" : toolCall.name(), !assistantText.isBlank());
            return new LlmTurnResult(assistantText, toolCall);
        } catch (Exception ex) {
            log.warn("LLM request failed, using heuristic fallback. provider={} model={} endpoint={} reason={}",
                    provider,
                    model,
                    compatChatCompletionsEndpoint,
                    ex.getMessage());
            return heuristicFallback(state);
        }
    }

    @Override
    public String generateText(ReceptionistState state, String instruction, String fallback) {
        if (instruction == null || instruction.isBlank()) {
            return fallback;
        }

        if (isOpenAiCompat()) {
            return generateTextOpenAiCompat(state, instruction, fallback);
        }

        if (client == null) {
            return fallback;
        }

        try {
            List<ResponseInputItem> inputItems = buildNlgInputItems(state, instruction);
            ResponseCreateParams params = ResponseCreateParams.builder()
                    .model(ChatModel.of(model))
                    .maxOutputTokens(140)
                    .instructions(PromptTemplates.nlgSystemPrompt())
                    .inputOfResponse(inputItems)
                    .build();
            Response response = client.responses().create(params);
            String assistantText = extractOutputText(response);
            return hasText(assistantText) ? assistantText : fallback;
        } catch (Exception ex) {
            log.warn("NLG request failed. provider={} model={} reason={}", provider, model, ex.getMessage());
            return fallback;
        }
    }

    private String generateTextOpenAiCompat(ReceptionistState state, String instruction, String fallback) {
        if (!hasText(apiKey) || !hasText(compatChatCompletionsEndpoint)) {
            return fallback;
        }

        try {
            Map<String, Object> body = new HashMap<>();
            body.put("model", model);
            body.put("messages", buildCompatNlgMessages(state, instruction));
            body.put("temperature", 0.3);
            body.put("stream", true);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(compatChatCompletionsEndpoint))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();

            HttpResponse<Stream<String>> response = httpClient.send(request, HttpResponse.BodyHandlers.ofLines());
            if (response.statusCode() >= 400) {
                String errorBody;
                try (Stream<String> lines = response.body()) {
                    errorBody = lines.collect(Collectors.joining("\n"));
                }
                throw new RuntimeException("status=" + response.statusCode()
                        + " endpoint=" + compatChatCompletionsEndpoint
                        + " body=" + truncate(errorBody, 200));
            }
            ChatCompatResult parsed;
            try (Stream<String> lines = response.body()) {
                parsed = parseCompatStreamingResponse(lines);
            }
            return hasText(parsed.assistantText()) ? parsed.assistantText() : fallback;
        } catch (Exception ex) {
            log.warn("NLG request failed (openai_compat). model={} endpoint={} reason={}",
                    model, compatChatCompletionsEndpoint, ex.getMessage());
            return fallback;
        }
    }

    private String resolveApiKey(AppConfig.Llm config) {
        String key = config.openaiApiKey();
        if (key == null || key.isBlank()) {
            key = config.googleApiKey();
        }
        return key;
    }

    private OpenAIClient buildClient(AppConfig.Llm config, String apiKey) {
        if (apiKey == null || apiKey.isBlank()) {
            log.warn("No API key found. Set OPENAI_API_KEY (preferred) or GOOGLE_API_KEY.");
            return null;
        }

        OpenAIOkHttpClient.Builder builder = OpenAIOkHttpClient.builder()
                .apiKey(apiKey);
        if (config.openaiBaseUrl() != null && !config.openaiBaseUrl().isBlank()) {
            builder.baseUrl(config.openaiBaseUrl());
        }
        return builder.build();
    }

    private boolean isOpenAiCompat() {
        return provider != null && provider.equalsIgnoreCase("openai_compat");
    }

    private FunctionTool toFunctionTool(ToolSpec toolSpec) {
        return FunctionTool.builder()
                .name(toolSpec.name())
                .description(toolSpec.description())
                .strict(toolSpec.strict())
                .parameters(toParameters(toolSpec.parametersSchema()))
                .build();
    }

    private FunctionTool.Parameters toParameters(Map<String, Object> schema) {
        FunctionTool.Parameters.Builder builder = FunctionTool.Parameters.builder();
        for (Map.Entry<String, Object> entry : schema.entrySet()) {
            builder.putAdditionalProperty(entry.getKey(), JsonValue.from(entry.getValue()));
        }
        return builder.build();
    }

    private List<Map<String, Object>> buildCompatMessages(ReceptionistState state) {
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of(
                "role", "system",
                "content", PromptTemplates.receptionistSystemPrompt()
        ));

        List<String> window = state.getMessages().stream()
                .skip(Math.max(0, state.getMessages().size() - 10L))
                .toList();
        for (String line : window) {
            if (line == null || line.isBlank()) {
                continue;
            }
            String role = line.startsWith("assistant:") ? "assistant" : "user";
            String content = stripRolePrefix(line);
            if (content.isBlank()) {
                continue;
            }
            messages.add(Map.of(
                    "role", role,
                    "content", content
            ));
        }

        if (messages.size() == 1) {
            messages.add(Map.of(
                    "role", "user",
                    "content", "Hello"
            ));
        }
        return messages;
    }

    private List<Map<String, Object>> buildCompatNlgMessages(ReceptionistState state, String instruction) {
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of(
                "role", "system",
                "content", PromptTemplates.nlgSystemPrompt()
        ));

        List<String> window = state.getMessages().stream()
                .skip(Math.max(0, state.getMessages().size() - 6L))
                .toList();
        for (String line : window) {
            if (line == null || line.isBlank()) {
                continue;
            }
            String role = line.startsWith("assistant:") ? "assistant" : "user";
            String content = stripRolePrefix(line);
            if (content.isBlank()) {
                continue;
            }
            messages.add(Map.of(
                    "role", role,
                    "content", content
            ));
        }

        messages.add(Map.of(
                "role", "user",
                "content", instruction
        ));
        return messages;
    }

    private List<Map<String, Object>> buildCompatTools(List<ToolSpec> tools) {
        List<Map<String, Object>> compatTools = new ArrayList<>();
        for (ToolSpec spec : tools) {
            compatTools.add(Map.of(
                    "type", "function",
                    "function", Map.of(
                            "name", spec.name(),
                            "description", spec.description(),
                            "parameters", spec.parametersSchema(),
                            "strict", spec.strict()
                    )
            ));
        }
        return compatTools;
    }

    private ChatCompatResult parseCompatResponse(String json) throws Exception {
        Map<String, Object> root = objectMapper.readValue(json, new TypeReference<>() {
        });
        List<?> choices = asList(root.get("choices"));
        if (choices.isEmpty()) {
            return new ChatCompatResult("", null);
        }

        Map<String, Object> firstChoice = asMap(choices.getFirst());
        Map<String, Object> message = asMap(firstChoice.get("message"));

        ToolCall toolCall = extractCompatToolCall(message.get("tool_calls"));
        String assistantText = extractCompatContent(message.get("content"));
        return new ChatCompatResult(assistantText, toolCall);
    }

    private ChatCompatResult parseCompatStreamingResponse(Stream<String> lines) throws Exception {
        StringBuilder raw = new StringBuilder();
        StringBuilder assistantText = new StringBuilder();
        StringBuilder toolArgs = new StringBuilder();
        String toolName = null;
        boolean sawSse = false;

        for (String rawLine : lines.toList()) {
            if (rawLine == null) {
                continue;
            }
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }

            raw.append(line);
            if (!line.startsWith("data:")) {
                continue;
            }
            sawSse = true;
            String payload = line.substring("data:".length()).trim();
            if (payload.isEmpty() || "[DONE]".equals(payload)) {
                continue;
            }

            Map<String, Object> root;
            try {
                root = objectMapper.readValue(payload, new TypeReference<>() {
                });
            } catch (Exception ignored) {
                continue;
            }
            List<?> choices = asList(root.get("choices"));
            if (choices.isEmpty()) {
                continue;
            }
            Map<String, Object> choice = asMap(choices.getFirst());
            Map<String, Object> delta = asMap(choice.get("delta"));
            if (delta.isEmpty()) {
                // Some providers send completed message objects inside stream chunks.
                Map<String, Object> message = asMap(choice.get("message"));
                appendCompatContent(assistantText, message.get("content"));
                ToolCall chunkTool = extractCompatToolCall(message.get("tool_calls"));
                if (chunkTool != null && chunkTool.name() != null && !chunkTool.name().isBlank()) {
                    toolName = chunkTool.name();
                    String argsJson = objectMapper.writeValueAsString(chunkTool.args());
                    toolArgs.setLength(0);
                    toolArgs.append(argsJson);
                }
                continue;
            }

            appendCompatContent(assistantText, delta.get("content"));
            List<?> toolCalls = asList(delta.get("tool_calls"));
            if (toolCalls.isEmpty()) {
                continue;
            }
            Map<String, Object> firstTool = asMap(toolCalls.getFirst());
            Map<String, Object> function = asMap(firstTool.get("function"));
            String deltaToolName = stringOrNull(function.get("name"));
            if (deltaToolName != null) {
                toolName = deltaToolName;
            }
            String deltaArgs = stringOrNull(function.get("arguments"));
            if (deltaArgs != null) {
                toolArgs.append(deltaArgs);
            }
        }

        if (!sawSse) {
            return parseCompatResponse(raw.toString());
        }

        ToolCall toolCall = null;
        if (toolName != null && !toolName.isBlank()) {
            toolCall = new ToolCall(toolName, parseArguments(toolArgs.toString()));
        }
        return new ChatCompatResult(assistantText.toString().trim(), toolCall);
    }

    private ToolCall extractCompatToolCall(Object toolCallsObj) {
        List<?> toolCalls = asList(toolCallsObj);
        if (toolCalls.isEmpty()) {
            return null;
        }
        Map<String, Object> firstTool = asMap(toolCalls.getFirst());
        Map<String, Object> function = asMap(firstTool.get("function"));
        String name = stringOrNull(function.get("name"));
        if (name == null || name.isBlank()) {
            return null;
        }
        String arguments = stringOrNull(function.get("arguments"));
        return new ToolCall(name, parseArguments(arguments));
    }

    private String extractCompatContent(Object contentObj) {
        if (contentObj == null) {
            return "";
        }
        if (contentObj instanceof String text) {
            return text.trim();
        }

        List<?> parts = asList(contentObj);
        if (parts.isEmpty()) {
            return "";
        }

        StringBuilder sb = new StringBuilder();
        for (Object part : parts) {
            Map<String, Object> map = asMap(part);
            Object text = map.get("text");
            if (text != null) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(text.toString());
            }
        }
        return sb.toString().trim();
    }

    private void appendCompatContent(StringBuilder target, Object contentObj) {
        if (contentObj == null) {
            return;
        }
        if (contentObj instanceof String text) {
            target.append(text);
            return;
        }

        List<?> parts = asList(contentObj);
        if (parts.isEmpty()) {
            return;
        }

        for (Object part : parts) {
            Map<String, Object> map = asMap(part);
            Object text = map.get("text");
            if (text == null) {
                continue;
            }
            target.append(Objects.toString(text, ""));
        }
    }

    private Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new HashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null) {
                    out.put(entry.getKey().toString(), entry.getValue());
                }
            }
            return out;
        }
        return Map.of();
    }

    private List<?> asList(Object value) {
        if (value instanceof List<?> list) {
            return list;
        }
        return List.of();
    }

    private String stringOrNull(Object value) {
        if (value == null) {
            return null;
        }
        String text = value.toString();
        return text.isBlank() ? null : text;
    }

    private String resolveCompatChatCompletionsEndpoint(String configuredBaseUrl) {
        if (!hasText(configuredBaseUrl)) {
            return null;
        }

        String trimmed = configuredBaseUrl.trim();
        String noTrailingSlash = removeTrailingSlash(trimmed);
        String lower = noTrailingSlash.toLowerCase(Locale.ROOT);

        if (lower.endsWith("/chat/completions")) {
            return noTrailingSlash;
        }

        if (lower.contains("generativelanguage.googleapis.com")) {
            if (lower.contains("/openai")) {
                return noTrailingSlash + "/chat/completions";
            }
            return noTrailingSlash + "/openai/chat/completions";
        }

        return noTrailingSlash + "/chat/completions";
    }

    private String removeTrailingSlash(String value) {
        String out = value;
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }

    private String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        if (text.length() <= max) {
            return text;
        }
        return text.substring(0, max) + "...";
    }

    private record ChatCompatResult(String assistantText, ToolCall toolCall) {
    }

    private List<ResponseInputItem> buildInputItems(ReceptionistState state) {
        List<String> window = state.getMessages().stream()
                .skip(Math.max(0, state.getMessages().size() - 10L))
                .toList();
        List<ResponseInputItem> items = new ArrayList<>();
        for (String line : window) {
            if (line == null || line.isBlank()) {
                continue;
            }
            EasyInputMessage.Role role = line.startsWith("assistant:")
                    ? EasyInputMessage.Role.ASSISTANT
                    : EasyInputMessage.Role.USER;
            String content = stripRolePrefix(line);
            if (content.isBlank()) {
                continue;
            }
            EasyInputMessage message = EasyInputMessage.builder()
                    .role(role)
                    .content(content)
                    .build();
            items.add(ResponseInputItem.ofEasyInputMessage(message));
        }
        if (items.isEmpty()) {
            items.add(ResponseInputItem.ofEasyInputMessage(
                    EasyInputMessage.builder()
                            .role(EasyInputMessage.Role.USER)
                            .content("Hello")
                            .build()
            ));
        }
        return items;
    }

    private List<ResponseInputItem> buildNlgInputItems(ReceptionistState state, String instruction) {
        List<String> window = state.getMessages().stream()
                .skip(Math.max(0, state.getMessages().size() - 6L))
                .toList();
        List<ResponseInputItem> items = new ArrayList<>();
        for (String line : window) {
            if (line == null || line.isBlank()) {
                continue;
            }
            EasyInputMessage.Role role = line.startsWith("assistant:")
                    ? EasyInputMessage.Role.ASSISTANT
                    : EasyInputMessage.Role.USER;
            String content = stripRolePrefix(line);
            if (content.isBlank()) {
                continue;
            }
            EasyInputMessage message = EasyInputMessage.builder()
                    .role(role)
                    .content(content)
                    .build();
            items.add(ResponseInputItem.ofEasyInputMessage(message));
        }

        EasyInputMessage nlgPrompt = EasyInputMessage.builder()
                .role(EasyInputMessage.Role.USER)
                .content(instruction)
                .build();
        items.add(ResponseInputItem.ofEasyInputMessage(nlgPrompt));
        return items;
    }

    private ToolCall extractFirstToolCall(Response response) {
        for (ResponseOutputItem outputItem : response.output()) {
            if (outputItem.isFunctionCall()) {
                ResponseFunctionToolCall functionCall = outputItem.asFunctionCall();
                return new ToolCall(functionCall.name(), parseArguments(functionCall.arguments()));
            }
        }
        return null;
    }

    private Map<String, Object> parseArguments(String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(arguments, new TypeReference<>() {
            });
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    private String extractOutputText(Response response) {
        return response.output().stream()
                .flatMap(item -> item.message().stream())
                .flatMap(message -> message.content().stream())
                .flatMap(content -> content.outputText().stream())
                .map(outputText -> outputText.text())
                .collect(Collectors.joining("\n"))
                .trim();
    }

    private String defaultAssistantText(ToolCall toolCall) {
        if (toolCall == null) {
            return "How can I help you with hours, reservations, or transfer?";
        }
        return switch (toolCall.name()) {
            case "route_intent" -> "Got it. Let me route that for you.";
            case "transfer_handoff" -> "Please hold while I transfer you now.";
            case "end_call" -> "Thanks for calling. Have a great day.";
            case "check_hours" -> "Let me check our business hours.";
            case "update_reservation_draft" -> "Got it. Updating your reservation details.";
            case "get_availability" -> "Let me check available times.";
            case "create_reservation" -> "Let me finalize that reservation.";
            case "lookup_reservation" -> "Let me look up that reservation.";
            case "modify_reservation" -> "Let me update that reservation.";
            case "cancel_reservation" -> "Let me cancel that reservation.";
            default -> "Let me help with that.";
        };
    }

    private LlmTurnResult heuristicFallback(ReceptionistState state) {
        String latest = state.getMessages().isEmpty() ? "" : state.getMessages().getLast();
        String text = latest.toLowerCase(Locale.ROOT);
        if (containsAny(text, "human", "agent", "manager", "transfer")) {
            return new LlmTurnResult(
                    "I can transfer you to our team now.",
                    new ToolCall("transfer_handoff", Map.of("reason", "caller_requested_human"))
            );
        }
        if (containsAny(text, "availability", "available")) {
            return new LlmTurnResult("Let me check available times for you.",
                    new ToolCall("get_availability", Map.of()));
        }
        if (containsAny(text, "reservation", "book", "table")) {
            return LlmTurnResult.messageOnly("Sure. What date, time, and party size should I book?");
        }
        if (containsAny(text, "hours", "open", "close")) {
            return new LlmTurnResult("Let me check our business hours.",
                    new ToolCall("check_hours", Map.of()));
        }
        return LlmTurnResult.messageOnly("How can I help you with hours, reservation, or transfer today?");
    }

    private boolean containsAny(String text, String... words) {
        for (String word : words) {
            if (text.contains(word)) {
                return true;
            }
        }
        return false;
    }

    private String stripRolePrefix(String line) {
        if (line.startsWith("user:")) {
            return line.substring("user:".length()).trim();
        }
        if (line.startsWith("assistant:")) {
            return line.substring("assistant:".length()).trim();
        }
        return line.trim();
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
