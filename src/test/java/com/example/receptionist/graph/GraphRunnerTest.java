package com.example.receptionist.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.receptionist.domain.hours.BusinessHoursResult;
import com.example.receptionist.domain.hours.BusinessHoursService;
import com.example.receptionist.domain.reservation.AvailabilityResult;
import com.example.receptionist.domain.reservation.CancellationResult;
import com.example.receptionist.domain.reservation.ReservationCancelRequest;
import com.example.receptionist.domain.reservation.ReservationConfirmation;
import com.example.receptionist.domain.reservation.ReservationLookupRequest;
import com.example.receptionist.domain.reservation.ReservationModifyRequest;
import com.example.receptionist.domain.reservation.ReservationProvider;
import com.example.receptionist.domain.reservation.ReservationRecord;
import com.example.receptionist.domain.reservation.ReservationRequest;
import com.example.receptionist.domain.reservation.ReservationService;
import com.example.receptionist.domain.reservation.ReservationValidator;
import com.example.receptionist.domain.transfer.GlobalActionPolicy;
import com.example.receptionist.domain.transfer.TransferRoutingService;
import com.example.receptionist.graph.state.ReceptionistState;
import com.example.receptionist.llm.LlmClient;
import com.example.receptionist.llm.LlmClient.LlmTurnResult;
import com.example.receptionist.llm.LlmClient.ToolCall;
import com.example.receptionist.llm.LlmClient.ToolSpec;
import com.example.receptionist.model.retell.RetellInboundEvent;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class GraphRunnerTest {

    @Test
    void transferSubgraphRoutesGlobalHandoffTool() {
        TestHarness harness = buildHarness(
                new LlmTurnResult("I will transfer you now.", new ToolCall("transfer_handoff", Map.of("reason", "caller_requested_human")))
        );

        GraphOutput out = harness.runner().handleEvent("call-transfer", inbound("call-transfer", "I want to talk to a human"));

        assertTrue(out.assistantResponse().toLowerCase().contains("transfer"));
        assertEquals("+15550001111", out.transferNumber());
        assertFalse(out.endCall());
        assertEquals(1, harness.callCount().get(), "should use one llm call for this turn");
    }

    @Test
    void businessHoursSubgraphHandlesCheckHoursAction() {
        TestHarness harness = buildHarness(
                new LlmTurnResult("Checking hours.", new ToolCall("check_hours", Map.of("date", "2026-03-10", "location", "main")))
        );

        GraphOutput out = harness.runner().handleEvent("call-hours", inbound("call-hours", "What time are you open tomorrow?"));

        assertTrue(out.assistantResponse().contains("10 AM") || out.assistantResponse().contains("open"));
        assertFalse(out.endCall());
        assertEquals(1, harness.callCount().get());
    }

    @Test
    void reservationSubgraphHandlesAvailabilityAction() {
        TestHarness harness = buildHarness(
                new LlmTurnResult(
                        "Let me check.",
                        new ToolCall("get_availability", Map.of(
                                "date", "2026-03-10",
                                "time", "19:00",
                                "partySize", 2,
                                "name", "Alex",
                                "phone", "+15550000000",
                                "location", "main"
                        ))
                )
        );

        GraphOutput out = harness.runner().handleEvent(
                "call-reservation",
                inbound("call-reservation", "Do you have availability for two tonight?")
        );

        assertTrue(out.assistantResponse().contains("availability") || out.assistantResponse().contains("Slots"));
        assertFalse(out.endCall());
        assertEquals(1, harness.callCount().get());
    }

    @Test
    void reservationSubgraphSupportsInterruptStyleSlotFillingAcrossTurns() {
        AtomicInteger callCount = new AtomicInteger();
        LlmClient llmClient = new LlmClient() {
            @Override
            public LlmTurnResult runTurn(ReceptionistState state, List<ToolSpec> tools) {
                callCount.incrementAndGet();
                String latest = state.getMessages().isEmpty() ? "" : state.getMessages().getLast().toLowerCase();

                if (latest.contains("make a reservation")) {
                    return new LlmTurnResult(
                            "Sure, let's book that.",
                            new ToolCall("create_reservation", Map.of(
                                    "date", "2026-03-10",
                                    "time", "19:00"
                            ))
                    );
                }
                if (latest.contains("2 people")) {
                    return new LlmTurnResult(
                            "Updating reservation details.",
                            new ToolCall("update_reservation_draft", Map.of(
                                    "partySize", 2,
                                    "name", "Alex",
                                    "phone", "+15550000000"
                            ))
                    );
                }
                return LlmTurnResult.messageOnly("Okay.");
            }
        };

        TestHarness harness = buildHarness(llmClient, callCount);

        GraphOutput t1 = harness.runner().handleEvent(
                "call-res-slot",
                inbound("call-res-slot", "I want to make a reservation")
        );
        assertTrue(t1.assistantResponse().toLowerCase().contains("how many people"));

        GraphOutput t2 = harness.runner().handleEvent(
                "call-res-slot",
                inbound("call-res-slot", "For 2 people. Name is Alex and phone is +15550000000")
        );
        assertTrue(t2.assistantResponse().toLowerCase().contains("please confirm"));

        GraphOutput t3 = harness.runner().handleEvent(
                "call-res-slot",
                inbound("call-res-slot", "yes, confirm it")
        );
        assertEquals("Created", t3.assistantResponse());
        assertFalse(t3.endCall());
        assertEquals(2, harness.callCount().get(), "top-level + one reservation extraction llm call expected");
    }

    @Test
    void nonInterruptedTurnsStillInvokeLlmEachTime() {
        AtomicInteger callCount = new AtomicInteger();
        LlmClient llmClient = new LlmClient() {
            @Override
            public LlmTurnResult runTurn(ReceptionistState state, List<ToolSpec> tools) {
                callCount.incrementAndGet();
                String latest = state.getMessages().isEmpty() ? "" : state.getMessages().getLast();
                return LlmTurnResult.messageOnly("echo:" + latest);
            }
        };

        TestHarness harness = buildHarness(llmClient, callCount);

        GraphOutput t1 = harness.runner().handleEvent(
                "call-generic",
                inbound("call-generic", "Hi there")
        );
        GraphOutput t2 = harness.runner().handleEvent(
                "call-generic",
                inbound("call-generic", "I need a reservation")
        );

        assertEquals("echo:user: Hi there", t1.assistantResponse());
        assertEquals("echo:user: I need a reservation", t2.assistantResponse());
        assertEquals(2, harness.callCount().get(), "llm should run for each non-interrupted turn");
    }

    private TestHarness buildHarness(LlmTurnResult llmResult) {
        AtomicInteger callCount = new AtomicInteger();
        LlmClient llmClient = new LlmClient() {
            @Override
            public LlmTurnResult runTurn(ReceptionistState state, List<ToolSpec> tools) {
                callCount.incrementAndGet();
                return llmResult;
            }
        };
        return buildHarness(llmClient, callCount);
    }

    private TestHarness buildHarness(LlmClient llmClient, AtomicInteger callCount) {
        BusinessHoursService hoursService = new BusinessHoursService((date, location) ->
                new BusinessHoursResult(true, "09:00", "22:00", "We are open from 9 AM to 10 PM.")
        );

        ReservationProvider reservationProvider = new ReservationProvider() {
            @Override
            public AvailabilityResult checkAvailability(ReservationRequest request) {
                return new AvailabilityResult(true, List.of("19:00", "19:30"), "We have availability around 7 PM.");
            }

            @Override
            public ReservationConfirmation createReservation(ReservationRequest request) {
                return new ReservationConfirmation("RES-1", "Created");
            }

            @Override
            public ReservationRecord lookupReservation(ReservationLookupRequest request) {
                return null;
            }

            @Override
            public ReservationConfirmation modifyReservation(ReservationModifyRequest request) {
                return new ReservationConfirmation("RES-1", "Modified");
            }

            @Override
            public CancellationResult cancelReservation(ReservationCancelRequest request) {
                return new CancellationResult(true, "Cancelled");
            }
        };

        ReservationService reservationService = new ReservationService(reservationProvider, new ReservationValidator());
        GlobalActionPolicy actionPolicy = new GlobalActionPolicy(
                new TransferRoutingService(reason -> new com.example.receptionist.domain.transfer.TransferTarget("host", "+15550001111"), "+15550001111")
        );

        GraphRunner runner = new GraphRunner(
                llmClient,
                hoursService,
                reservationService,
                actionPolicy
        );

        return new TestHarness(runner, callCount);
    }

    private RetellInboundEvent inbound(String callId, String transcript) {
        return new RetellInboundEvent(
                "response_required",
                callId,
                1L,
                System.currentTimeMillis() / 1000L,
                transcript,
                Map.of("source", "test")
        );
    }

    private record TestHarness(GraphRunner runner, AtomicInteger callCount) {
    }
}
