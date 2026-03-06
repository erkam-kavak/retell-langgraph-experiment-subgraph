# Java LangGraph4j + Retell Custom LLM WebSocket Implementation Plan

## 1) Goal
Build a production-ready voice AI receptionist for a restaurant using:
- **Retell** for telephony/audio orchestration.
- **Custom LLM WebSocket endpoint** (our backend).
- **LangGraph4j** for modular, stateful decisioning and tool orchestration.
- **Provider-agnostic Java LLM client** (OpenAI Java SDK preferred) with Gemini as the initial model target (`gemini-3.1-flash-lite-preview`).

Initial MVP capabilities:
1. Check business hours.
2. Manage reservations (get availability, create, lookup, modify, cancel).
3. Support transfer/escalation flow.

---

## 2) Scope and Non-Goals

### In Scope (MVP)
- Inbound call handling through Retell custom LLM websocket protocol.
- Graph-based intent routing and slot-filling.
- Restaurant hours lookup from a configurable source.
- Reservation availability lookup flow.
- Reservation create flow with validation and confirmation.
- Reservation lookup/modify/cancel flows with policy validation.
- Transfer intent handling (human handoff / target number mapping).
- Basic observability, persistence, retries, and error handling.
- Single-LLM-call-per-step orchestration with global tool actions available in every conversational node.

### Out of Scope (MVP)
- Payments.
- Multi-location optimization.
- Advanced CRM integrations.
- Multi-lingual branching beyond baseline prompts.

---

## 3) High-Level Architecture

1. **Retell Voice Layer**
- Receives phone call, handles ASR/TTS.
- Sends events to our backend websocket (`response_required`, `reminder_required`, etc.).

2. **Backend WebSocket Gateway (Java)**
- Maintains per-call session lifecycle.
- Converts Retell event payloads into graph input events.
- Sends assistant responses / transfer directives back to Retell.

3. **LangGraph4j Orchestration Layer**
- Parent graph with subgraphs:
  - `router_subgraph`
  - `business_hours_subgraph`
  - `reservation_subgraph`
  - `transfer_subgraph`
  - `fallback_subgraph`
- Uses checkpointer for durable per-thread state (`threadId = retell_call_id`).

4. **LLM Provider Layer**
- Use OpenAI Java SDK as the primary client abstraction for portability.
- Current model target: `gemini-3.1-flash-lite-preview`.
- Keep adapter interface so Google GenAI client can be added as an alternative implementation.
- Each conversational node performs one LLM call with:
  - Global tools (`transfer_handoff`, `end_call`)
  - Domain tools (hours/reservation actions)

5. **Domain Adapters**
- `BusinessHoursProvider` (DB/file/API).
- `ReservationProvider` (OpenTable/custom/internal).
- `TransferRoutingProvider`.

6. **Observability**
- Structured logs with `call_id`, `thread_id`, `node`, `latency_ms`, `intent`, `result`.
- Metrics + tracing hooks via LangGraph4j hook mechanism.

---

## 4) Suggested Project Structure

```text
src/main/java/com/example/receptionist/
  app/
    Application.java
  config/
    AppConfig.java
    LlmConfig.java
    RetellConfig.java
  ws/
    RetellWebSocketHandler.java
    RetellEventParser.java
    RetellResponseWriter.java
    SignatureVerifier.java
  graph/
    state/
      ReceptionistState.java
      SlotData.java
    nodes/
      IngestEventNode.java
      RouteIntentNode.java
      ActionDispatchNode.java
      ComposeResponseNode.java
      FallbackNode.java
    subgraphs/
      BusinessHoursSubgraphFactory.java
      ReservationSubgraphFactory.java
      TransferSubgraphFactory.java
    GraphFactory.java
    GraphRunner.java
  domain/
    hours/
      BusinessHoursProvider.java
      BusinessHoursService.java
    reservation/
      ReservationProvider.java
      ReservationService.java
      ReservationValidator.java
    transfer/
      TransferRoutingService.java
  llm/
    LlmClient.java
    OpenAiCompatibleLlmClient.java
    GeminiNativeLlmClient.java
    PromptTemplates.java
    ToolCatalog.java
    ToolCallMapper.java
  persistence/
    CheckpointerFactory.java
    SessionRepository.java
  observability/
    Metrics.java
    TracingHooks.java
  model/
    retell/
      RetellInboundEvent.java
      RetellOutboundMessage.java
    api/
      IntentType.java
      NextAction.java
```

---

## 5) LangGraph State Design

Core `ReceptionistState` fields:
- `threadId`
- `callId`
- `messages` (conversation history summary + latest utterance)
- `intent` (`BUSINESS_HOURS`, `RESERVATION`, `TRANSFER`, `UNKNOWN`)
- `slots` (`date`, `time`, `partySize`, `name`, `phone`, `location`)
- `businessHoursResult`
- `reservationResult` (tentative/final confirmation ID)
- `transferTarget`
- `requestedAction` (`NONE`, `TRANSFER_HANDOFF`, `END_CALL`, `CHECK_HOURS`, `GET_AVAILABILITY`, `CREATE_RESERVATION`, `LOOKUP_RESERVATION`, `MODIFY_RESERVATION`, `CANCEL_RESERVATION`)
- `actionPayload` (normalized arguments from tool calls)
- `assistantResponse`
- `nextAction` (`RESPOND`, `ASK_CLARIFICATION`, `EXECUTE_ACTION`, `TRANSFER`, `END`)
- `errorCode`, `errorMessage`

Principles:
- Keep state normalized and minimal.
- Persist only what is needed for deterministic resumption.
- Separate user-facing text from machine fields.

---

## 6) Graph Topology (MVP)

```text
START
  -> ingest_event
  -> route_intent
      -> business_hours_turn
      -> reservation_turn
      -> fallback_turn
  -> action_dispatch
      -> transfer_subgraph
      -> reservation_action_executor
      -> business_hours_action_executor
      -> compose_response
  -> compose_response
END
```

Each conversational node makes a single LLM call and can return:
- A normal assistant response.
- A global tool call (`transfer_handoff`, `end_call`) from any node.
- A domain tool call (hours/reservation actions).

`action_dispatch` reads `requestedAction` and jumps to the correct execution path.

`*_turn` nodes are conversational LLM nodes (single call).  
`*_action_executor` nodes run deterministic tool execution and update state.

### Reservation Subgraph (slot filling)
```text
collect_missing_slots -> validate_slots -> confirm_with_caller -> commit_reservation -> return
```

### Global Tools (available in every conversational LLM node)
```text
transfer_handoff
end_call
```

### Reservation Management Tools
```text
get_availability
create_reservation
lookup_reservation
modify_reservation
cancel_reservation
```

### Transfer Subgraph
```text
set_transfer_target -> emit_transfer_directive -> return
```

Use conditional edges for routing and guardrails around:
- Reservation commit.
- Transfer execution.

---

## 7) Retell WebSocket Contract Mapping

For each inbound Retell event:
1. Parse and validate payload.
2. Map to graph input event.
3. Invoke `GraphRunner.run(threadId, input)`.
4. Convert resulting `assistantResponse` + directives to Retell outbound message.

Important behavior:
- On transfer decision, send spoken handoff message + transfer directive (number/target).
- Keep response latency bounded (short prompts, concise completion).
- On errors/timeouts, send graceful fallback speech and optionally transfer to human.

---

## 8) Implementation Phases

Completed foundation (removed from active phase list):
- Bootstrap completed (Java project, build, dependencies, config skeleton).
- Retell transport skeleton completed (`RetellWebSocketHandler`, parser/writer, signature verifier).
- Graph core/router skeleton completed (`ReceptionistState`, router, action dispatch, compose/fallback, in-memory checkpoint).
- Initial integration test completed for global transfer tool call routing.

## Phase 1: Business Hours Subgraph
- Implement `BusinessHoursProvider` + service.
- Handle “today”, explicit dates, weekday queries.
- Return clear open/closed messaging with next-open suggestion.

Deliverable:
- Reliable hours Q&A for single-location restaurant.

## Phase 2: Reservation Subgraph
- Slot filling for required fields.
- Validate business rules (capacity windows, min/max party size).
- Add availability check flow before reservation commit and when caller explicitly asks.
- Confirmation step before commit.
- Integrate reservation provider adapter.
- Add lookup by phone + name (or confirmation ID).
- Add modify flow (date/time/party size updates with re-validation).
- Add cancel flow with explicit caller confirmation.
- Offer nearest alternative slots when requested time is unavailable.
- Keep get-availability/create/lookup/modify/cancel as tool-callable actions from a single conversational LLM call.

Deliverable:
- Reservation availability/create/lookup/modify/cancel flows are operational.

## Phase 3: Transfer Subgraph
- Transfer triggers: global `transfer_handoff` tool callable from any conversational node.
- Map intents to target lines (host stand, manager, voicemail).
- Execute transfer deterministically after the tool call (no extra LLM classifier call).

Deliverable:
- Stable transfer behavior with spoken handoff.

## Phase 4: Reliability and Observability
- Add retries/circuit breaking for external adapters.
- Add tracing hooks and metrics around graph nodes.
- Add cancellation handling for call hangup.

Deliverable:
- Operational visibility + resilient failure behavior.

## Phase 5: Test and Hardening
- Unit tests for nodes/services.
- Integration tests for graph transitions.
- Contract tests for Retell inbound/outbound payloads.
- Load test with concurrent call sessions.

Deliverable:
- MVP release candidate.

---

## 9) Engineering Best Practices (Applied)

- **Graph-first orchestration**: encode workflow as explicit nodes/edges, not hidden in prompts.
- **Subgraph modularity**: isolate domain workflows to avoid monolithic agent logic.
- **Strict adapters**: hide third-party APIs behind interfaces.
- **Idempotency**: reservation commit must prevent duplicate bookings on retry.
- **Guardrails**: confirmations before side effects, policy checks before transfer.
- **Single-call tooling**: include global and domain tools in each conversational node to avoid extra LLM round trips.
- **Prompt hygiene**: short system prompts, domain constraints, concise voice responses.
- **State discipline**: no uncontrolled message growth; summarize history when needed.
- **Observability by default**: structured logs and per-node latency metrics.

---

## 10) API/Interface Contracts (Initial)

### BusinessHoursProvider
- `BusinessHoursResult getHours(LocalDate date, String locationId)`

### ReservationProvider
- `AvailabilityResult checkAvailability(ReservationRequest request)`
- `ReservationConfirmation createReservation(ReservationRequest request)`
- `ReservationRecord lookupReservation(ReservationLookupRequest request)`
- `ReservationConfirmation modifyReservation(ReservationModifyRequest request)`
- `CancellationResult cancelReservation(ReservationCancelRequest request)`

### GlobalActionPolicy
- `TransferTarget resolveTransferTarget(ReceptionistState state, ToolCall toolCall)`
- `boolean allowEndCall(ReceptionistState state, ToolCall toolCall)`

### LlmClient (Provider-Agnostic)
- `LlmTurnResult runTurn(ReceptionistState state, List<ToolSpec> tools)`

### OpenAiCompatibleLlmClient (Preferred)
- Uses OpenAI Java SDK with configurable `baseUrl`, `apiKey`, and `model`.
- Default model target: `gemini-3.1-flash-lite-preview`.

### GeminiNativeLlmClient (Optional)
- Uses Google GenAI Java client directly when native Gemini-specific features are needed.

### TransferRoutingService
- `TransferTarget resolveTarget(String transferReason, ReceptionistState state)`

### GraphRunner
- `GraphOutput handleEvent(String threadId, RetellInboundEvent event)`

---

## 11) Configuration and Secrets

Required env vars (example):
- `RETELL_API_KEY`
- `RETELL_WEBHOOK_SECRET` (if signature verification applies on selected endpoints)
- `LLM_PROVIDER=openai_compat` (or `gemini_native`)
- `OPENAI_API_KEY` (for OpenAI SDK mode)
- `OPENAI_BASE_URL` (set when using non-OpenAI providers via compatible endpoint)
- `LLM_MODEL=gemini-3.1-flash-lite-preview`
- `GOOGLE_API_KEY` (only needed for `gemini_native` mode)
- `RESERVATION_API_KEY`
- `DEFAULT_TRANSFER_NUMBER`
- `TIMEZONE=America/New_York` (or restaurant local timezone)

---

## 12) Risks and Mitigations

1. **Latency spikes**
- Mitigation: one LLM call per conversational step, short prompts, cap retries, prefetch known business hours data.

2. **Duplicate reservations on retries**
- Mitigation: idempotency keys by `call_id + normalized_slot_hash`.

3. **Ambiguous caller input**
- Mitigation: deterministic slot clarification prompts and fallback transfer rules.

4. **Incorrect tool invocation from model**
- Mitigation: strict tool schema validation + action allowlist before execution.

5. **Session drift across reconnects**
- Mitigation: durable checkpoint + strict `threadId` mapping.

---

## 13) Definition of Done (MVP)

- Caller can ask hours and get correct answer for current/explicit day.
- Caller can complete a reservation with confirmation ID.
- Caller can request and receive availability options for a requested date/time/party size.
- Caller can lookup, modify, and cancel an existing reservation.
- Caller can request transfer and be routed correctly.
- Graph state persists across websocket event turns.
- Logs/metrics allow troubleshooting by `call_id`.
- Test suite passes for core graph + adapters + websocket contracts.

---

## 14) Next Build Step

Implement skeleton code for:
1. Replace placeholder `GeminiClient` with `OpenAiCompatibleLlmClient` using provider-configurable `baseUrl/apiKey/model`
2. Add optional `GeminiNativeLlmClient` adapter
3. Integrate real `BusinessHoursProvider` and `ReservationProvider` backends
4. Add a real websocket runtime (Spring WebFlux or Jetty) and Retell session lifecycle handling
5. Expand tests for reservation lifecycle and transfer edge cases
