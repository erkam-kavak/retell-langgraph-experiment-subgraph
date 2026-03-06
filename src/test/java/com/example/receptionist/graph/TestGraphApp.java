/*
package com.shipday.ai.agent.test;

import com.shipday.ai.agent.config.LangchainConfig;
import com.shipday.ai.agent.langchain.agent.GeneralInquiryAgent;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.service.AiServices;
import jakarta.annotation.PostConstruct;
import org.bsc.langgraph4j.*;
import org.bsc.langgraph4j.action.AsyncEdgeAction;
import org.bsc.langgraph4j.action.NodeAction;
import org.bsc.langgraph4j.checkpoint.MemorySaver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;


import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.util.Locale;
import java.util.Map;

import java.util.concurrent.CompletableFuture;


import static org.bsc.langgraph4j.action.AsyncNodeAction.node_async;

// todo: DELETE the entire package here
@Component
public class TestGraphApp {
    private final OpenAiChatModel chatModel;
    private CompiledGraph<TestState> compiledGraph;

    private static final Map<String, String> NODE_MAP = Map.of(
            "general_inquiry", "general_inquiry",
            "booking_reservation", "booking_reservation",
            "pre_end", "pre_end"
    );

    @Autowired
    public TestGraphApp(@Qualifier(LangchainConfig.GPT_4_1_MINI) OpenAiChatModel chatModel) {
        this.chatModel = chatModel;
    }

    @PostConstruct
    public void init() throws Exception {
        GeneralInquiryAgent generalInquiryAgent = AiServices.builder(GeneralInquiryAgent.class)
                .chatModel(chatModel)
                .chatMemory(MessageWindowChatMemory.withMaxMessages(20))
                .build();

        AsyncEdgeAction<TestState> conditionalEdge = state ->
                CompletableFuture.completedFuture(state.next());

        StateGraph<TestState> graph = new StateGraph<>(TestState.SCHEMA, TestState::new)
                .addNode("intention", node_async(new IntentionCheckNode()))
                .addNode("general_inquiry", node_async(new GeneralInquiryNode(generalInquiryAgent)))
                .addNode("booking_reservation", node_async(new BookingReservationNode()))
                .addNode("pre_end", node_async(new PreEndNode()))
                .addEdge(StateGraph.START, "intention")
                .addConditionalEdges("intention", conditionalEdge, NODE_MAP)
                .addConditionalEdges("booking_reservation", conditionalEdge, NODE_MAP)
                .addEdge("general_inquiry", StateGraph.END)
                // .addEdge("booking_reservation", StateGraph.END)
                .addEdge("pre_end", StateGraph.END);

        CompileConfig compileConfig = CompileConfig
                .builder()
                .checkpointSaver(new MemorySaver())
                .interruptAfter("intention")
                .interruptBeforeEdge(true)
                .build();

        compiledGraph = graph.compile(compileConfig);
    }

    public String chat(String threadId, String message) throws Exception {
        var config = RunnableConfig.builder()
                .threadId(threadId)
                .putMetadata("userId", "user-123")
                .putMetadata("model", "gpt-4")
                .build();

        var userMessage = new LgConversationMessage().setRole(Role.USER).setContent(message);
        var snapshot = compiledGraph.stateOf(config);
        boolean isInterrupted = snapshot.isPresent() && snapshot.get().next() != null;

        GraphInput input = isInterrupted
                ? GraphInput.resume(Map.of(TestState.MESSAGES_KEY, userMessage))
                : GraphInput.args(Map.of(TestState.MESSAGES_KEY, userMessage));

        for (var item : compiledGraph.stream(input, config)) {
            System.out.println(item);
        }

        return "OK";
    }
}

class IntentionCheckNode implements NodeAction<TestState> {
    @Override
    public Map<String, Object> apply(TestState state) throws Exception {
        System.out.println("Checking user intention...");
        // In production: call LLM to classify intent and set NEXT_KEY accordingly
        var reply = new LgConversationMessage().setRole(Role.ASSISTANT)
                .setContent("I understood your request. Let me route you appropriately.");
        return Map.of(
                TestState.MESSAGES_KEY, reply,
                TestState.NEXT_KEY, "reservation"
        );
    }
}

class GeneralInquiryNode implements NodeAction<TestState> {
    private final GeneralInquiryAgent generalInquiryAgent;

    GeneralInquiryNode(GeneralInquiryAgent generalInquiryAgent) {
        this.generalInquiryAgent = generalInquiryAgent;
    }

    @Override
    public Map<String, Object> apply(TestState state) throws Exception {
        System.out.println("Handling general inquiry...");

        String userMessage = null;

        for (int i = state.messages().size() - 1; i >= 0; i--) {
            if (state.messages().get(i).getRole() == Role.USER) {
                userMessage = state.messages().get(i).getContent();
                break;
            }
        }

        if (userMessage == null) {
            return Map.of(TestState.MESSAGES_KEY, new LgConversationMessage().setRole(Role.ASSISTANT).setContent("I'm sorry, I didn't understand your request."));
        }

        LocalDateTime now = LocalDateTime.now();
        String currentDatetime = now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        String currentWeekday = now.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.ENGLISH);

        String response = generalInquiryAgent.chat(currentDatetime, currentWeekday, userMessage);

        var reply = new LgConversationMessage().setRole(Role.ASSISTANT).setContent(response);
        return Map.of(TestState.MESSAGES_KEY, reply);
    }
}

class BookingReservationNode implements NodeAction<TestState> {
    @Override
    public Map<String, Object> apply(TestState state) throws Exception {
        // todo: Collect information for reservation
        System.out.println("Handling booking reservation...");

        LgConversationMessage reply = new LgConversationMessage().setRole(Role.ASSISTANT)
                .setContent("Your reservation has been booked successfully.");


        String nextNode = "pre_end";

        if (state.reservationDate() == null
                || state.reservationTime() == null
                || state.reservationPartySize() == null
                || state.reservationGuestName() == null
                || state.reservationPhone() == null
        ) {
            nextNode = "booking_reservation";
        } else {
            nextNode = "pre_end";
        }

        // todo: Decide the next node to go to here
        return Map.of(
                TestState.MESSAGES_KEY, reply
        );
    }
}

class PreEndNode implements NodeAction<TestState> {
    @Override
    public Map<String, Object> apply(TestState state) throws Exception {
        System.out.println("Pre-end node...");
        return Map.of();
    }
}*/
