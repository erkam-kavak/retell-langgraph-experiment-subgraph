package com.example.receptionist.graph;

import static org.bsc.langgraph4j.action.AsyncNodeAction.node_async;

import com.example.receptionist.domain.hours.BusinessHoursResult;
import com.example.receptionist.domain.hours.BusinessHoursService;
import com.example.receptionist.domain.reservation.AvailabilityResult;
import com.example.receptionist.domain.reservation.CancellationResult;
import com.example.receptionist.domain.reservation.ReservationCancelRequest;
import com.example.receptionist.domain.reservation.ReservationConfirmation;
import com.example.receptionist.domain.reservation.ReservationLookupRequest;
import com.example.receptionist.domain.reservation.ReservationModifyRequest;
import com.example.receptionist.domain.reservation.ReservationRecord;
import com.example.receptionist.domain.reservation.ReservationRequest;
import com.example.receptionist.domain.reservation.ReservationService;
import com.example.receptionist.domain.transfer.GlobalActionPolicy;
import com.example.receptionist.domain.transfer.TransferTarget;
import com.example.receptionist.graph.state.ReceptionistState;
import com.example.receptionist.llm.LlmClient;
import com.example.receptionist.llm.LlmClient.LlmTurnResult;
import com.example.receptionist.llm.LlmClient.NlgCapable;
import com.example.receptionist.llm.LlmClient.ToolCall;
import com.example.receptionist.llm.LlmClient.ToolCatalog;
import com.example.receptionist.model.api.IntentType;
import com.example.receptionist.model.api.NextAction;
import com.example.receptionist.model.api.RequestedAction;
import com.example.receptionist.model.retell.RetellInboundEvent;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.bsc.langgraph4j.CompileConfig;
import org.bsc.langgraph4j.CompiledGraph;
import org.bsc.langgraph4j.GraphInput;
import org.bsc.langgraph4j.RunnableConfig;
import org.bsc.langgraph4j.StateGraph;
import org.bsc.langgraph4j.action.AsyncEdgeAction;
import org.bsc.langgraph4j.checkpoint.MemorySaver;
import org.bsc.langgraph4j.state.StateSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class GraphRunner {
    private static final Logger log = LoggerFactory.getLogger(GraphRunner.class);

    private static final Set<RequestedAction> RESERVATION_ACTIONS = Set.of(
            RequestedAction.GET_AVAILABILITY,
            RequestedAction.CREATE_RESERVATION,
            RequestedAction.LOOKUP_RESERVATION,
            RequestedAction.MODIFY_RESERVATION,
            RequestedAction.CANCEL_RESERVATION
    );

    private final LlmClient llmClient;
    private final BusinessHoursService businessHoursService;
    private final ReservationService reservationService;
    private final GlobalActionPolicy globalActionPolicy;
    private final boolean llmNlgEnabled;
    private final CompiledGraph<LangGraphState> compiledGraph;
    private final Map<String, Object> turnLocks = new ConcurrentHashMap<>();

    public GraphRunner(
            LlmClient llmClient,
            BusinessHoursService businessHoursService,
            ReservationService reservationService,
            GlobalActionPolicy globalActionPolicy
    ) {
        this(llmClient, businessHoursService, reservationService, globalActionPolicy, true);
    }

    public GraphRunner(
            LlmClient llmClient,
            BusinessHoursService businessHoursService,
            ReservationService reservationService,
            GlobalActionPolicy globalActionPolicy,
            boolean llmNlgEnabled
    ) {
        this.llmClient = llmClient;
        this.businessHoursService = businessHoursService;
        this.reservationService = reservationService;
        this.globalActionPolicy = globalActionPolicy;
        this.llmNlgEnabled = llmNlgEnabled;
        this.compiledGraph = compileGraph();
    }

    public GraphOutput handleEvent(String threadId, RetellInboundEvent event) {
        Object lock = turnLocks.computeIfAbsent(threadId, ignored -> new Object());
        synchronized (lock) {
        long startedAt = System.currentTimeMillis();
        log.info(
                "graph_turn_start thread_id={} call_id={} event_type={} response_id={}",
                threadId,
                event.callId(),
                event.eventType(),
                event.responseId()
        );

        try {
            RunnableConfig config = RunnableConfig.builder().threadId(threadId).build();
            Optional<StateSnapshot<LangGraphState>> snapshot = compiledGraph.stateOf(config);
            String nextNode = snapshot.map(StateSnapshot::next).orElse(null);
            boolean interrupted = nextNode != null
                    && !nextNode.isBlank()
                    && !StateGraph.END.equals(nextNode)
                    && !StateGraph.START.equals(nextNode);

            String transcript = event.transcript() == null ? "" : event.transcript();
            Map<String, Object> turnInput = new HashMap<>();
            turnInput.put(LangGraphState.INPUT_THREAD_ID, threadId);
            turnInput.put(LangGraphState.INPUT_CALL_ID, event.callId() == null ? threadId : event.callId());
            turnInput.put(LangGraphState.INPUT_TRANSCRIPT, transcript);
            turnInput.put(LangGraphState.CALL_ID, event.callId() == null ? threadId : event.callId());
            if (interrupted && !transcript.isBlank()) {
                turnInput.put(LangGraphState.MESSAGES, List.of("user: " + transcript));
            }

            GraphInput input = interrupted
                    ? GraphInput.resume(turnInput)
                    : GraphInput.args(turnInput);

            Optional<LangGraphState> maybeState = compiledGraph.invoke(input, config);
            if (maybeState.isEmpty()) {
                log.warn("graph_turn_empty thread_id={}", threadId);
                return new GraphOutput("Could you please repeat that?", null, false);
            }

            LangGraphState state = maybeState.get();
            log.info("intent_routed thread_id={} intent={} interrupted={}", threadId, state.intent(), interrupted);
            log.info(
                    "graph_turn_end thread_id={} next_action={} requested_action={} transfer_target={} reservation_missing={} duration_ms={}",
                    threadId,
                    state.nextAction(),
                    state.requestedAction(),
                    state.transferTarget(),
                    state.reservationMissing(),
                    System.currentTimeMillis() - startedAt
            );

            return new GraphOutput(
                    state.assistantResponse(),
                    state.transferTarget(),
                    state.nextAction() == NextAction.END
            );
        } catch (Exception e) {
            log.error("graph_turn_failed thread_id={} reason={} duration_ms={}",
                    threadId,
                    e.getMessage(),
                    System.currentTimeMillis() - startedAt,
                    e);
            return new GraphOutput("I had trouble processing that request. Could you repeat that?", null, false);
        }
        }
    }

    private CompiledGraph<LangGraphState> compileGraph() {
        try {
            AsyncEdgeAction<LangGraphState> routeAfterLlm =
                    state -> CompletableFuture.completedFuture(routeKeyForTopLevel(state));

            StateGraph<LangGraphState> graph = new StateGraph<>(LangGraphState.SCHEMA, LangGraphState::new)
                    .addNode("ingest_event", node_async(this::ingestEventNode))
                    .addNode("llm_turn", node_async(this::llmTurnNode))
                    .addNode("transfer_subgraph", buildTransferSubgraph())
                    .addNode("business_hours_subgraph", buildBusinessHoursSubgraph())
                    .addNode("reservation_subgraph", buildReservationSubgraph())
                    .addNode("compose_response", node_async(this::composeResponseNode))
                    .addEdge(StateGraph.START, "ingest_event")
                    .addEdge("ingest_event", "llm_turn")
                    .addConditionalEdges(
                            "llm_turn",
                            routeAfterLlm,
                            Map.of(
                                    "TRANSFER", "transfer_subgraph",
                                    "BUSINESS_HOURS", "business_hours_subgraph",
                                    "RESERVATION", "reservation_subgraph",
                                    "NONE", "compose_response"
                            )
                    )
                    .addEdge("transfer_subgraph", "compose_response")
                    .addEdge("business_hours_subgraph", "compose_response")
                    .addEdge("reservation_subgraph", "compose_response")
                    .addEdge("compose_response", StateGraph.END);

            CompileConfig compileConfig = CompileConfig.builder()
                    .checkpointSaver(new MemorySaver())
                    .build();

            return graph.compile(compileConfig);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to compile LangGraph flow", e);
        }
    }

    private StateGraph<LangGraphState> buildTransferSubgraph() throws Exception {
        return new StateGraph<>(LangGraphState.SCHEMA, LangGraphState::new)
                .addNode("transfer_action", node_async(this::transferActionNode))
                .addEdge(StateGraph.START, "transfer_action")
                .addEdge("transfer_action", StateGraph.END);
    }

    private StateGraph<LangGraphState> buildBusinessHoursSubgraph() throws Exception {
        return new StateGraph<>(LangGraphState.SCHEMA, LangGraphState::new)
                .addNode("hours_action", node_async(this::businessHoursActionNode))
                .addEdge(StateGraph.START, "hours_action")
                .addEdge("hours_action", StateGraph.END);
    }

    private CompiledGraph<LangGraphState> buildReservationSubgraph() throws Exception {
        AsyncEdgeAction<LangGraphState> reservationRoute =
                state -> CompletableFuture.completedFuture(routeKeyForReservation(state));

        StateGraph<LangGraphState> subgraph = new StateGraph<>(LangGraphState.SCHEMA, LangGraphState::new)
                .addNode("reservation_collect", node_async(this::reservationCollectNode))
                .addNode("reservation_ask_missing", node_async(this::reservationAskMissingNode))
                .addNode("reservation_confirm", node_async(this::reservationConfirmNode))
                .addNode("reservation_execute", node_async(this::reservationExecuteNode))
                .addNode("reservation_done", node_async(this::reservationDoneNode))
                .addEdge(StateGraph.START, "reservation_collect")
                .addConditionalEdges(
                        "reservation_collect",
                        reservationRoute,
                        Map.of(
                                "ASK_MISSING", "reservation_ask_missing",
                                "CONFIRM", "reservation_confirm",
                                "EXECUTE", "reservation_execute",
                                "DONE", "reservation_done"
                        )
                )
                .addEdge("reservation_ask_missing", "reservation_collect")
                .addEdge("reservation_confirm", "reservation_collect")
                .addEdge("reservation_execute", "reservation_done")
                .addEdge("reservation_done", StateGraph.END);

        CompileConfig config = CompileConfig.builder()
                .checkpointSaver(new MemorySaver())
                .interruptBeforeEdge(true)
                .interruptAfter("reservation_ask_missing", "reservation_confirm")
                .build();
        return subgraph.compile(config);
    }

    private Map<String, Object> ingestEventNode(LangGraphState state) {
        Map<String, Object> updates = new HashMap<>();

        String threadId = state.inputThreadId();
        if (!threadId.isBlank()) {
            updates.put(LangGraphState.THREAD_ID, threadId);
        }

        String callId = state.inputCallId();
        if (!callId.isBlank()) {
            updates.put(LangGraphState.CALL_ID, callId);
        }

        String transcript = state.inputTranscript();
        if (!transcript.isBlank()) {
            updates.put(LangGraphState.MESSAGES, List.of("user: " + transcript));
        }

        return updates;
    }

    private Map<String, Object> llmTurnNode(LangGraphState state) {
        ReceptionistState llmState = toReceptionistState(state);
        LlmTurnResult result = llmClient.runTurn(llmState, ToolCatalog.allTools());

        Map<String, Object> updates = clearActionUpdates();
        updates.put(LangGraphState.ASSISTANT_RESPONSE, result.assistantMessage());

        ToolCall call = result.toolCall();
        if (call == null || call.name() == null) {
            updates.put(LangGraphState.INTENT, IntentType.UNKNOWN.name());
            updates.put(LangGraphState.NEXT_ACTION, NextAction.RESPOND.name());
            return updates;
        }

        if ("route_intent".equals(call.name())) {
            IntentType routed = parseRouteIntent(call.args().get("intent"));
            updates.put(LangGraphState.INTENT, routed.name());
            updates.put(LangGraphState.NEXT_ACTION,
                    routed == IntentType.UNKNOWN ? NextAction.ASK_CLARIFICATION.name() : NextAction.RESPOND.name());
            return updates;
        }

        RequestedAction action = mapActionName(call.name());
        updates.put(LangGraphState.REQUESTED_ACTION, action.name());
        updates.put(LangGraphState.ACTION_PAYLOAD, new HashMap<>(call.args()));
        updates.put(LangGraphState.INTENT, inferIntent(action).name());
        updates.put(LangGraphState.NEXT_ACTION,
                action == RequestedAction.NONE ? NextAction.RESPOND.name() : NextAction.EXECUTE_ACTION.name());
        return updates;
    }

    private Map<String, Object> transferActionNode(LangGraphState state) {
        RequestedAction action = state.requestedAction();
        log.info("dispatch_action action={} subgraph=transfer_subgraph", action);

        if (action == RequestedAction.TRANSFER_HANDOFF) {
            return handleTransfer(state);
        }
        if (action == RequestedAction.END_CALL) {
            return handleEndCall(state);
        }

        Map<String, Object> updates = clearActionUpdates();
        updates.put(LangGraphState.NEXT_ACTION, NextAction.RESPOND.name());
        return updates;
    }

    private Map<String, Object> businessHoursActionNode(LangGraphState state) {
        log.info("dispatch_action action={} subgraph=business_hours_subgraph", state.requestedAction());
        if (state.requestedAction() == RequestedAction.CHECK_HOURS) {
            return handleCheckHours(state.actionPayload());
        }

        Map<String, Object> updates = clearActionUpdates();
        updates.put(LangGraphState.NEXT_ACTION, NextAction.RESPOND.name());
        return updates;
    }

    private Map<String, Object> reservationCollectNode(LangGraphState state) {
        Map<String, Object> updates = clearActionUpdates();

        Map<String, Object> draft = new HashMap<>(state.reservationDraft());
        RequestedAction targetAction = state.reservationTargetAction();
        RequestedAction incomingAction = state.requestedAction();

        if (isReservationAction(incomingAction)) {
            targetAction = incomingAction;
            mergeDraft(draft, state.actionPayload());
        }

        AvailabilityDecision availabilityDecision = applyAvailabilityConfirmationTurn(draft, state.latestMessage());
        if (availabilityDecision == AvailabilityDecision.DECLINED) {
            updates.putAll(clearReservationFlow());
            updates.put(LangGraphState.INTENT, IntentType.RESERVATION.name());
            updates.put(LangGraphState.NEXT_ACTION, NextAction.ASK_CLARIFICATION.name());
            String fallback = "No problem. Would you like a different time, or should I help with something else?";
            updates.put(LangGraphState.ASSISTANT_RESPONSE, realizeText(
                    state,
                    "Caller declined available slot booking. Ask if they want another time or different help.",
                    Map.of("latestUserMessage", state.latestMessage()),
                    fallback
            ));
            return updates;
        }
        if (availabilityDecision == AvailabilityDecision.PENDING) {
            updates.put(LangGraphState.RESERVATION_TARGET_ACTION, RequestedAction.CREATE_RESERVATION.name());
            updates.put(LangGraphState.RESERVATION_DRAFT, draft);
            updates.put(LangGraphState.RESERVATION_MISSING, List.of());
            updates.put(LangGraphState.INTENT, IntentType.RESERVATION.name());
            updates.put(LangGraphState.NEXT_ACTION, NextAction.ASK_CLARIFICATION.name());
            String fallback = "We have availability for that request. Would you like me to book it now?";
            updates.put(LangGraphState.ASSISTANT_RESPONSE, realizeText(
                    state,
                    "Ask for booking confirmation after availability is offered.",
                    Map.of("draft", draft),
                    fallback
            ));
            return updates;
        }

        boolean hasFreshUserInput = state.inputTranscript() != null && !state.inputTranscript().isBlank();
        boolean shouldRunExtraction = hasFreshUserInput
                && !isReservationAction(incomingAction)
                && state.actionPayload().isEmpty()
                && !booleanFlag(draft, "_awaiting_confirmation")
                && !booleanFlag(draft, "_awaiting_availability_confirmation");
        if (shouldRunExtraction) {
            DraftExtraction extraction = extractReservationDraftWithLlm(state, targetAction, draft);
            if (extraction.action() != RequestedAction.NONE) {
                targetAction = extraction.action();
            }
            mergeDraft(draft, extraction.values());
        }

        if (targetAction == RequestedAction.NONE) {
            updates.put(LangGraphState.RESERVATION_TARGET_ACTION, RequestedAction.NONE.name());
            updates.put(LangGraphState.RESERVATION_DRAFT, draft);
            updates.put(LangGraphState.RESERVATION_MISSING, List.of());
            updates.put(LangGraphState.NEXT_ACTION, NextAction.ASK_CLARIFICATION.name());
            String fallback = "I can help with availability, new reservations, lookup, modify, or cancel. Which one do you need?";
            updates.put(LangGraphState.ASSISTANT_RESPONSE, realizeText(
                    state,
                    "Ask the caller which reservation task they need: availability, create, lookup, modify, or cancel.",
                    Map.of(),
                    fallback
            ));
            updates.put(LangGraphState.INTENT, IntentType.RESERVATION.name());
            return updates;
        }

        handleConfirmationTurnIfNeeded(draft, targetAction, state.latestMessage());
        List<String> missing = missingFields(targetAction, draft);

        updates.put(LangGraphState.RESERVATION_TARGET_ACTION, targetAction.name());
        updates.put(LangGraphState.RESERVATION_DRAFT, draft);
        updates.put(LangGraphState.RESERVATION_MISSING, missing);
        updates.put(LangGraphState.INTENT, IntentType.RESERVATION.name());
        updates.put(LangGraphState.NEXT_ACTION, missing.isEmpty() ? NextAction.EXECUTE_ACTION.name() : NextAction.ASK_CLARIFICATION.name());
        return updates;
    }

    private Map<String, Object> reservationAskMissingNode(LangGraphState state) {
        List<String> missing = state.reservationMissing();
        String key = missing.isEmpty() ? "reservation_details" : missing.getFirst();

        Map<String, Object> updates = clearActionUpdates();
        String fallback = questionForMissingSlot(key);
        updates.put(LangGraphState.ASSISTANT_RESPONSE, realizeText(
                state,
                "Ask for the next missing reservation field in a concise phone-friendly way.",
                Map.of("missingField", key, "reservationTargetAction", state.reservationTargetAction().name()),
                fallback
        ));
        updates.put(LangGraphState.NEXT_ACTION, NextAction.ASK_CLARIFICATION.name());
        return updates;
    }

    private Map<String, Object> reservationConfirmNode(LangGraphState state) {
        Map<String, Object> draft = new HashMap<>(state.reservationDraft());
        draft.put("_awaiting_confirmation", true);

        String summary = reservationSummary(draft);
        Map<String, Object> updates = clearActionUpdates();
        updates.put(LangGraphState.RESERVATION_DRAFT, draft);
        String fallback = "Please confirm: " + summary + ". Should I finalize this reservation?";
        updates.put(LangGraphState.ASSISTANT_RESPONSE, realizeText(
                state,
                "Ask for explicit final confirmation before creating the reservation.",
                Map.of("reservationSummary", summary),
                fallback
        ));
        updates.put(LangGraphState.NEXT_ACTION, NextAction.ASK_CLARIFICATION.name());
        return updates;
    }

    private Map<String, Object> reservationExecuteNode(LangGraphState state) {
        RequestedAction targetAction = state.reservationTargetAction();
        Map<String, Object> payload = state.reservationDraft();
        log.info("dispatch_action action={} subgraph=reservation_subgraph", targetAction);

        if (targetAction == RequestedAction.GET_AVAILABILITY) {
            return handleGetAvailability(state, payload);
        }
        if (targetAction == RequestedAction.CREATE_RESERVATION) {
            return merge(clearReservationFlow(), handleCreateReservation(payload));
        }
        if (targetAction == RequestedAction.LOOKUP_RESERVATION) {
            return merge(clearReservationFlow(), handleLookupReservation(state, payload));
        }
        if (targetAction == RequestedAction.MODIFY_RESERVATION) {
            return merge(clearReservationFlow(), handleModifyReservation(payload));
        }
        if (targetAction == RequestedAction.CANCEL_RESERVATION) {
            return merge(clearReservationFlow(), handleCancelReservation(payload));
        }

        Map<String, Object> updates = clearActionUpdates();
        updates.put(LangGraphState.NEXT_ACTION, NextAction.RESPOND.name());
        return updates;
    }

    private Map<String, Object> reservationDoneNode(LangGraphState state) {
        if (state.assistantResponse() == null || state.assistantResponse().isBlank()) {
            String fallback = "Could you share the reservation details?";
            return Map.of(
                    LangGraphState.ASSISTANT_RESPONSE, realizeText(
                            state,
                            "Ask the caller to provide reservation details because none are available.",
                            Map.of(),
                            fallback
                    ),
                    LangGraphState.NEXT_ACTION, NextAction.ASK_CLARIFICATION.name()
            );
        }
        return Map.of();
    }

    private Map<String, Object> handleTransfer(LangGraphState state) {
        String reason = stringArg(state.actionPayload(), "reason", "general");
        TransferTarget target = globalActionPolicy.resolveTransferTarget(
                toReceptionistState(state),
                new ToolCall("transfer_handoff", Map.of("reason", reason))
        );

        Map<String, Object> updates = clearActionUpdates();
        updates.put(LangGraphState.TRANSFER_TARGET, target.phoneNumber());
        updates.put(LangGraphState.ASSISTANT_RESPONSE, "Please hold while I transfer you now.");
        updates.put(LangGraphState.NEXT_ACTION, NextAction.TRANSFER.name());
        return updates;
    }

    private Map<String, Object> handleEndCall(LangGraphState state) {
        boolean allow = globalActionPolicy.allowEndCall(toReceptionistState(state), new ToolCall("end_call", Map.of()));

        Map<String, Object> updates = clearActionUpdates();
        if (!allow) {
            updates.put(LangGraphState.ASSISTANT_RESPONSE, "Before ending the call, is there anything else I can help with?");
            updates.put(LangGraphState.NEXT_ACTION, NextAction.RESPOND.name());
            return updates;
        }

        updates.put(LangGraphState.ASSISTANT_RESPONSE, "Thanks for calling. Have a great day.");
        updates.put(LangGraphState.NEXT_ACTION, NextAction.END.name());
        return updates;
    }

    private Map<String, Object> handleCheckHours(Map<String, Object> payload) {
        try {
            String dateText = stringArg(payload, "date", LocalDate.now().toString());
            LocalDate date;
            try {
                date = LocalDate.parse(dateText);
            } catch (RuntimeException ignored) {
                date = LocalDate.now();
            }

            String location = stringArg(payload, "location", "default");
            BusinessHoursResult result = businessHoursService.lookup(date, location);

            Map<String, Object> updates = clearActionUpdates();
            updates.put(LangGraphState.BUSINESS_HOURS_RESULT, result.message());
            updates.put(LangGraphState.ASSISTANT_RESPONSE, result.message());
            updates.put(LangGraphState.NEXT_ACTION, NextAction.RESPOND.name());
            return updates;
        } catch (RuntimeException e) {
            return actionError(e);
        }
    }

    private Map<String, Object> handleGetAvailability(LangGraphState state, Map<String, Object> payload) {
        try {
            AvailabilityResult result = reservationService.availability(buildReservationRequest(payload));

            Map<String, Object> draft = new HashMap<>(payload);
            String response = result.message();
            RequestedAction nextReservationAction = RequestedAction.GET_AVAILABILITY;
            if (result.available()) {
                draft.put("_awaiting_availability_confirmation", true);
                nextReservationAction = RequestedAction.CREATE_RESERVATION;
                response = response + " Would you like me to book this now?";
            } else {
                draft.put("_awaiting_availability_confirmation", false);
                response = response + " Would you like to try another time?";
            }

            Map<String, Object> updates = clearActionUpdates();
            updates.put(LangGraphState.RESERVATION_RESULT, result.message());
            updates.put(LangGraphState.RESERVATION_DRAFT, draft);
            updates.put(LangGraphState.RESERVATION_TARGET_ACTION, nextReservationAction.name());
            updates.put(LangGraphState.RESERVATION_MISSING, List.of());
            updates.put(LangGraphState.ASSISTANT_RESPONSE, realizeText(
                    state,
                    "Share availability result and ask whether to proceed.",
                    Map.of(
                            "available", result.available(),
                            "alternatives", result.alternatives(),
                            "baseMessage", result.message(),
                            "proposedAction", nextReservationAction.name()
                    ),
                    response
            ));
            updates.put(LangGraphState.INTENT, IntentType.RESERVATION.name());
            updates.put(LangGraphState.NEXT_ACTION, NextAction.ASK_CLARIFICATION.name());
            return updates;
        } catch (RuntimeException e) {
            return actionError(e);
        }
    }

    private Map<String, Object> handleCreateReservation(Map<String, Object> payload) {
        try {
            ReservationConfirmation confirmation = reservationService.create(buildReservationRequest(payload));

            Map<String, Object> updates = clearActionUpdates();
            updates.put(LangGraphState.RESERVATION_RESULT, confirmation.confirmationId());
            updates.put(LangGraphState.ASSISTANT_RESPONSE, confirmation.message());
            updates.put(LangGraphState.NEXT_ACTION, NextAction.RESPOND.name());
            return updates;
        } catch (RuntimeException e) {
            return actionError(e);
        }
    }

    private Map<String, Object> handleLookupReservation(LangGraphState state, Map<String, Object> payload) {
        try {
            ReservationLookupRequest request = new ReservationLookupRequest(
                    stringArg(payload, "confirmationId", null),
                    stringArg(payload, "name", null),
                    stringArg(payload, "phone", null)
            );

            ReservationRecord record = reservationService.lookup(request);

            Map<String, Object> updates = clearActionUpdates();
            updates.put(LangGraphState.RESERVATION_RESULT, record == null ? "" : record.confirmationId());
            if (record == null) {
                String fallback = "I couldn't find a reservation with those details.";
                updates.put(LangGraphState.ASSISTANT_RESPONSE, realizeText(
                        state,
                        "Tell caller that no reservation was found and ask for better lookup details.",
                        Map.of("lookupByConfirmationId", request.confirmationId() != null && !request.confirmationId().isBlank()),
                        fallback
                ));
            } else {
                String fallback = "I found reservation " + record.confirmationId() + " for " + record.date() + " at " + record.time() + ".";
                updates.put(LangGraphState.ASSISTANT_RESPONSE, realizeText(
                        state,
                        "Confirm that reservation was found and summarize key details briefly.",
                        Map.of(
                                "confirmationId", record.confirmationId(),
                                "date", record.date(),
                                "time", record.time(),
                                "partySize", record.partySize(),
                                "name", record.name(),
                                "status", record.status()
                        ),
                        fallback
                ));
            }
            updates.put(LangGraphState.NEXT_ACTION, NextAction.RESPOND.name());
            return updates;
        } catch (RuntimeException e) {
            return actionError(e);
        }
    }

    private Map<String, Object> handleModifyReservation(Map<String, Object> payload) {
        try {
            ReservationModifyRequest request = new ReservationModifyRequest(
                    stringArg(payload, "confirmationId", null),
                    stringArg(payload, "newDate", null),
                    stringArg(payload, "newTime", null),
                    intArg(payload, "newPartySize", 0)
            );

            ReservationConfirmation confirmation = reservationService.modify(request);

            Map<String, Object> updates = clearActionUpdates();
            updates.put(LangGraphState.RESERVATION_RESULT, confirmation.confirmationId());
            updates.put(LangGraphState.ASSISTANT_RESPONSE, confirmation.message());
            updates.put(LangGraphState.NEXT_ACTION, NextAction.RESPOND.name());
            return updates;
        } catch (RuntimeException e) {
            return actionError(e);
        }
    }

    private Map<String, Object> handleCancelReservation(Map<String, Object> payload) {
        try {
            ReservationCancelRequest request = new ReservationCancelRequest(
                    stringArg(payload, "confirmationId", null),
                    stringArg(payload, "reason", "caller_request")
            );

            CancellationResult result = reservationService.cancel(request);

            Map<String, Object> updates = clearActionUpdates();
            updates.put(LangGraphState.ASSISTANT_RESPONSE, result.message());
            updates.put(LangGraphState.NEXT_ACTION, NextAction.RESPOND.name());
            return updates;
        } catch (RuntimeException e) {
            return actionError(e);
        }
    }

    private Map<String, Object> composeResponseNode(LangGraphState state) {
        Map<String, Object> updates = new HashMap<>();

        String response = state.assistantResponse();
        if (response == null || response.isBlank()) {
            response = "Could you please repeat that?";
            updates.put(LangGraphState.ASSISTANT_RESPONSE, response);
            updates.put(LangGraphState.NEXT_ACTION, NextAction.ASK_CLARIFICATION.name());
        }

        if (state.nextAction() == NextAction.TRANSFER && state.transferTarget() == null) {
            response = "Please hold while I connect you.";
            updates.put(LangGraphState.ASSISTANT_RESPONSE, response);
            updates.put(LangGraphState.NEXT_ACTION, NextAction.RESPOND.name());
        }

        if (response != null && !response.isBlank()) {
            updates.put(LangGraphState.MESSAGES, List.of("assistant: " + response));
        }

        return updates;
    }

    private DraftExtraction extractReservationDraftWithLlm(
            LangGraphState state,
            RequestedAction currentAction,
            Map<String, Object> currentDraft
    ) {
        ReceptionistState llmState = toReceptionistState(state);
        LlmTurnResult result = llmClient.runTurn(llmState, ToolCatalog.reservationDraftTools());
        ToolCall call = result.toolCall();
        if (call == null || call.name() == null) {
            return new DraftExtraction(currentAction, Map.of());
        }

        if (!"update_reservation_draft".equals(call.name())) {
            RequestedAction mapped = mapActionName(call.name());
            return new DraftExtraction(
                    mapped == RequestedAction.NONE ? currentAction : mapped,
                    filterReservationDraftValues(call.args())
            );
        }

        Map<String, Object> args = call.args();
        RequestedAction extractedAction = parseDesiredAction(args.get("desiredAction"));
        if (extractedAction == RequestedAction.NONE) {
            extractedAction = currentAction;
        }
        return new DraftExtraction(extractedAction, filterReservationDraftValues(args));
    }

    private Map<String, Object> filterReservationDraftValues(Map<String, Object> raw) {
        Map<String, Object> allowed = new HashMap<>();
        for (String key : List.of(
                "date", "time", "partySize", "name", "phone", "location",
                "confirmationId", "newDate", "newTime", "newPartySize", "reason"
        )) {
            if (raw.containsKey(key) && raw.get(key) != null) {
                String text = raw.get(key).toString();
                if (!text.isBlank()) {
                    allowed.put(key, raw.get(key));
                }
            }
        }
        return allowed;
    }

    private void mergeDraft(Map<String, Object> draft, Map<String, Object> values) {
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            if (entry.getValue() == null) {
                continue;
            }
            String text = entry.getValue().toString();
            if (!text.isBlank()) {
                draft.put(entry.getKey(), entry.getValue());
            }
        }
    }

    private List<String> missingFields(RequestedAction action, Map<String, Object> draft) {
        List<String> missing = new ArrayList<>();

        if (action == RequestedAction.GET_AVAILABILITY) {
            require(draft, missing, "date");
            require(draft, missing, "time");
            require(draft, missing, "partySize");
            return missing;
        }

        if (action == RequestedAction.CREATE_RESERVATION) {
            require(draft, missing, "date");
            require(draft, missing, "time");
            require(draft, missing, "partySize");
            require(draft, missing, "name");
            require(draft, missing, "phone");
            boolean confirmed = booleanFlag(draft, "_confirmed");
            if (!confirmed) {
                missing.add("confirmation");
            }
            return missing;
        }

        if (action == RequestedAction.LOOKUP_RESERVATION) {
            boolean hasConfirmation = hasValue(draft, "confirmationId");
            boolean hasName = hasValue(draft, "name");
            boolean hasPhone = hasValue(draft, "phone");
            if (!hasConfirmation && !hasName && !hasPhone) {
                missing.add("confirmationId_or_name_or_phone");
            }
            return missing;
        }

        if (action == RequestedAction.MODIFY_RESERVATION) {
            require(draft, missing, "confirmationId");
            boolean hasAnyUpdate = hasValue(draft, "newDate") || hasValue(draft, "newTime") || hasValue(draft, "newPartySize");
            if (!hasAnyUpdate) {
                missing.add("newDate_or_newTime_or_newPartySize");
            }
            return missing;
        }

        if (action == RequestedAction.CANCEL_RESERVATION) {
            require(draft, missing, "confirmationId");
            return missing;
        }

        return missing;
    }

    private void handleConfirmationTurnIfNeeded(Map<String, Object> draft, RequestedAction action, String latestUserMessage) {
        if (action != RequestedAction.CREATE_RESERVATION) {
            return;
        }

        if (!booleanFlag(draft, "_awaiting_confirmation")) {
            return;
        }

        String text = latestUserMessage == null ? "" : latestUserMessage.toLowerCase(Locale.ROOT);
        if (isAffirmativeReply(text)) {
            draft.put("_confirmed", true);
            draft.put("_awaiting_confirmation", false);
            return;
        }
        if (isNegativeReply(text)) {
            draft.put("_confirmed", false);
            draft.put("_awaiting_confirmation", false);
        }
    }

    private AvailabilityDecision applyAvailabilityConfirmationTurn(Map<String, Object> draft, String latestUserMessage) {
        if (!booleanFlag(draft, "_awaiting_availability_confirmation")) {
            return AvailabilityDecision.NOT_APPLICABLE;
        }

        String text = latestUserMessage == null ? "" : latestUserMessage.toLowerCase(Locale.ROOT);
        if (isAffirmativeReply(text)) {
            draft.put("_awaiting_availability_confirmation", false);
            return AvailabilityDecision.CONFIRMED;
        }
        if (isNegativeReply(text)) {
            draft.put("_awaiting_availability_confirmation", false);
            return AvailabilityDecision.DECLINED;
        }
        return AvailabilityDecision.PENDING;
    }

    private String routeKeyForTopLevel(LangGraphState state) {
        RequestedAction action = state.requestedAction();
        if (action == RequestedAction.TRANSFER_HANDOFF || action == RequestedAction.END_CALL) {
            return "TRANSFER";
        }
        if (action == RequestedAction.CHECK_HOURS) {
            return "BUSINESS_HOURS";
        }
        if (isReservationAction(action)) {
            return "RESERVATION";
        }
        if (state.reservationTargetAction() != RequestedAction.NONE
                || booleanFlag(state.reservationDraft(), "_awaiting_availability_confirmation")
                || booleanFlag(state.reservationDraft(), "_awaiting_confirmation")) {
            return "RESERVATION";
        }

        return switch (state.intent()) {
            case TRANSFER -> "TRANSFER";
            case BUSINESS_HOURS -> "BUSINESS_HOURS";
            case RESERVATION -> "RESERVATION";
            default -> "NONE";
        };
    }

    private String routeKeyForReservation(LangGraphState state) {
        RequestedAction action = state.reservationTargetAction();
        if (action == RequestedAction.NONE) {
            return "DONE";
        }

        List<String> missing = state.reservationMissing();
        if (missing.isEmpty()) {
            return "EXECUTE";
        }
        if (missing.size() == 1 && "confirmation".equals(missing.getFirst())) {
            return "CONFIRM";
        }
        return "ASK_MISSING";
    }

    private IntentType inferIntent(RequestedAction action) {
        if (action == RequestedAction.TRANSFER_HANDOFF || action == RequestedAction.END_CALL) {
            return IntentType.TRANSFER;
        }
        if (action == RequestedAction.CHECK_HOURS) {
            return IntentType.BUSINESS_HOURS;
        }
        if (isReservationAction(action)) {
            return IntentType.RESERVATION;
        }
        return IntentType.UNKNOWN;
    }

    private RequestedAction mapActionName(String name) {
        return switch (name) {
            case "transfer_handoff" -> RequestedAction.TRANSFER_HANDOFF;
            case "end_call" -> RequestedAction.END_CALL;
            case "check_hours" -> RequestedAction.CHECK_HOURS;
            case "get_availability" -> RequestedAction.GET_AVAILABILITY;
            case "create_reservation" -> RequestedAction.CREATE_RESERVATION;
            case "lookup_reservation" -> RequestedAction.LOOKUP_RESERVATION;
            case "modify_reservation" -> RequestedAction.MODIFY_RESERVATION;
            case "cancel_reservation" -> RequestedAction.CANCEL_RESERVATION;
            default -> RequestedAction.NONE;
        };
    }

    private RequestedAction parseDesiredAction(Object raw) {
        if (raw == null) {
            return RequestedAction.NONE;
        }
        return mapActionName(raw.toString());
    }

    private IntentType parseRouteIntent(Object raw) {
        if (raw == null) {
            return IntentType.UNKNOWN;
        }
        String value = raw.toString().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "reservation" -> IntentType.RESERVATION;
            case "business_hours" -> IntentType.BUSINESS_HOURS;
            case "transfer" -> IntentType.TRANSFER;
            default -> IntentType.UNKNOWN;
        };
    }

    private String questionForMissingSlot(String key) {
        return switch (key) {
            case "date" -> "What date should I use for the reservation?";
            case "time" -> "What time would you like?";
            case "partySize" -> "For how many people?";
            case "name" -> "Under what name should I place it?";
            case "phone" -> "What phone number should I attach to the reservation?";
            case "confirmation" -> "I have all details. Should I finalize this reservation now?";
            case "confirmationId" -> "Can you share the reservation confirmation ID?";
            case "confirmationId_or_name_or_phone" -> "Please share confirmation ID, reservation name, or phone number.";
            case "newDate_or_newTime_or_newPartySize" -> "What should I change: new date, new time, or new party size?";
            default -> "Could you share that detail for the reservation?";
        };
    }

    private String reservationSummary(Map<String, Object> draft) {
        return "for " + stringArg(draft, "date", "unknown date")
                + " at " + stringArg(draft, "time", "unknown time")
                + " for " + stringArg(draft, "partySize", "unknown party size")
                + " people under " + stringArg(draft, "name", "unknown name")
                + " (" + stringArg(draft, "phone", "unknown phone") + ")";
    }

    private ReservationRequest buildReservationRequest(Map<String, Object> payload) {
        String date = stringArg(payload, "date", LocalDate.now().toString());
        String time = stringArg(payload, "time", "19:00");
        int partySize = intArg(payload, "partySize", 2);
        String name = stringArg(payload, "name", null);
        String phone = stringArg(payload, "phone", null);
        String location = stringArg(payload, "location", "default");
        return new ReservationRequest(date, time, partySize, name, phone, location);
    }

    private ReceptionistState toReceptionistState(LangGraphState state) {
        String threadId = state.threadId().isBlank() ? state.callId() : state.threadId();
        ReceptionistState copy = ReceptionistState.forThread(threadId.isBlank() ? "call" : threadId);
        copy.setCallId(state.callId());
        for (String message : state.messages()) {
            copy.addMessage(message);
        }
        copy.setIntent(state.intent());
        return copy;
    }

    private String realizeText(LangGraphState state, String intent, Map<String, Object> facts, String fallback) {
        if (!llmNlgEnabled) {
            return fallback;
        }
        if (!(llmClient instanceof NlgCapable nlgClient)) {
            return fallback;
        }

        String instruction = "Context: " + intent + "\n"
                + "Facts:\n" + formatFacts(facts) + "\n"
                + "Return only the exact spoken response text.";
        String generated = nlgClient.generateText(toReceptionistState(state), instruction, fallback);
        if (generated == null || generated.isBlank()) {
            return fallback;
        }
        return generated.trim();
    }

    private String formatFacts(Map<String, Object> facts) {
        if (facts == null || facts.isEmpty()) {
            return "- none";
        }

        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Object> entry : facts.entrySet()) {
            if (entry.getValue() == null) {
                continue;
            }
            sb.append("- ").append(entry.getKey()).append(": ").append(entry.getValue()).append('\n');
        }
        if (sb.isEmpty()) {
            return "- none";
        }
        return sb.toString().trim();
    }

    private Map<String, Object> actionError(RuntimeException e) {
        Map<String, Object> updates = clearActionUpdates();
        updates.put(LangGraphState.ERROR_CODE, "ACTION_EXECUTION_FAILED");
        updates.put(LangGraphState.ERROR_MESSAGE, e.getMessage());
        updates.put(LangGraphState.ASSISTANT_RESPONSE, "I had trouble processing that request. Could you repeat the details?");
        updates.put(LangGraphState.NEXT_ACTION, NextAction.ASK_CLARIFICATION.name());
        return updates;
    }

    private Map<String, Object> clearActionUpdates() {
        Map<String, Object> updates = new HashMap<>();
        updates.put(LangGraphState.REQUESTED_ACTION, RequestedAction.NONE.name());
        updates.put(LangGraphState.ACTION_PAYLOAD, Map.of());
        return updates;
    }

    private Map<String, Object> clearReservationFlow() {
        return Map.of(
                LangGraphState.RESERVATION_DRAFT, Map.of(),
                LangGraphState.RESERVATION_MISSING, List.of(),
                LangGraphState.RESERVATION_TARGET_ACTION, RequestedAction.NONE.name()
        );
    }

    private Map<String, Object> merge(Map<String, Object> first, Map<String, Object> second) {
        Map<String, Object> result = new HashMap<>(first);
        result.putAll(second);
        return result;
    }

    private void require(Map<String, Object> payload, List<String> missing, String key) {
        if (!hasValue(payload, key)) {
            missing.add(key);
        }
    }

    private boolean hasValue(Map<String, Object> payload, String key) {
        Object value = payload.get(key);
        if (value == null) {
            return false;
        }
        String text = value.toString();
        return !text.isBlank();
    }

    private boolean booleanFlag(Map<String, Object> payload, String key) {
        Object value = payload.get(key);
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean bool) {
            return bool;
        }
        return "true".equalsIgnoreCase(value.toString());
    }

    private String stringArg(Map<String, Object> payload, String key, String defaultValue) {
        Object value = payload.get(key);
        if (value == null) {
            return defaultValue;
        }
        String text = value.toString();
        return text.isBlank() ? defaultValue : text;
    }

    private int intArg(Map<String, Object> payload, String key, int defaultValue) {
        Object value = payload.get(key);
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value == null) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(value.toString());
        } catch (NumberFormatException ignored) {
            return defaultValue;
        }
    }

    private boolean containsAny(String text, String... words) {
        for (String word : words) {
            if (text.contains(word)) {
                return true;
            }
        }
        return false;
    }

    private boolean isAffirmativeReply(String text) {
        String normalized = normalizeForIntent(text);
        return hasPhrase(normalized, "yes")
                || hasPhrase(normalized, "yeah")
                || hasPhrase(normalized, "yep")
                || hasPhrase(normalized, "sure")
                || hasPhrase(normalized, "ok")
                || hasPhrase(normalized, "okay")
                || hasPhrase(normalized, "go ahead")
                || hasPhrase(normalized, "please do")
                || hasPhrase(normalized, "confirm")
                || hasPhrase(normalized, "confirmed")
                || hasPhrase(normalized, "book it")
                || hasPhrase(normalized, "make it")
                || hasPhrase(normalized, "sounds good")
                || hasPhrase(normalized, "that works");
    }

    private boolean isNegativeReply(String text) {
        String normalized = normalizeForIntent(text);
        return hasPhrase(normalized, "no")
                || hasPhrase(normalized, "nope")
                || hasPhrase(normalized, "do not")
                || hasPhrase(normalized, "dont")
                || hasPhrase(normalized, "not now")
                || hasPhrase(normalized, "cancel")
                || hasPhrase(normalized, "different")
                || hasPhrase(normalized, "another")
                || hasPhrase(normalized, "change")
                || hasPhrase(normalized, "wrong")
                || hasPhrase(normalized, "not correct");
    }

    private String normalizeForIntent(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String normalized = text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9\\s]", " ");
        return normalized.replaceAll("\\s+", " ").trim();
    }

    private boolean hasPhrase(String normalized, String phrase) {
        if (normalized.isBlank() || phrase == null || phrase.isBlank()) {
            return false;
        }
        String padded = " " + normalized + " ";
        String target = " " + phrase.toLowerCase(Locale.ROOT).trim() + " ";
        return padded.contains(target);
    }

    private boolean isReservationAction(RequestedAction action) {
        return RESERVATION_ACTIONS.contains(action);
    }

    private record DraftExtraction(RequestedAction action, Map<String, Object> values) {
    }

    private enum AvailabilityDecision {
        NOT_APPLICABLE,
        CONFIRMED,
        DECLINED,
        PENDING
    }
}
