package io.hensu.core.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.hensu.core.agent.Agent;
import io.hensu.core.agent.AgentConfig;
import io.hensu.core.agent.AgentResponse;
import io.hensu.core.execution.parallel.Branch;
import io.hensu.core.execution.parallel.ConsensusStrategy;
import io.hensu.core.execution.result.ExecutionResult;
import io.hensu.core.execution.result.ExitStatus;
import io.hensu.core.workflow.Workflow;
import io.hensu.core.workflow.node.Node;
import io.hensu.core.workflow.node.ParallelNode;
import io.hensu.core.workflow.node.StandardNode;
import io.hensu.core.workflow.transition.BoundedTransition;
import io.hensu.core.workflow.transition.FailureTransition;
import io.hensu.core.workflow.transition.NoConsensusTransition;
import io.hensu.core.workflow.transition.SuccessTransition;
import io.hensu.core.workflow.transition.TransitionRule;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;

class WorkflowExecutorParallelTest extends WorkflowExecutorTestBase {

    // — Yields merge: the core new feature ———————————————————————————————

    @Test
    void shouldLetLastDeclaredBranchWinOnSharedYield() throws Exception {
        // Both branches yield "api_schema". Vote strategies merge every branch in declaration
        // order, so the last declared value stands however the branches were scheduled.
        var agent1 = mock(Agent.class);
        var agent2 = mock(Agent.class);
        when(agentRegistry.getAgent("a1")).thenReturn(Optional.of(agent1));
        when(agentRegistry.getAgent("a2")).thenReturn(Optional.of(agent2));
        when(agent1.execute(any(), any()))
                .thenReturn(
                        AgentResponse.TextResponse.of(
                                """
                {"score": 90, "approved": true, "recommendation": "Good",\
                 "api_schema": "openapi: 3.0"}"""));
        when(agent2.execute(any(), any()))
                .thenReturn(
                        AgentResponse.TextResponse.of(
                                """
                {"score": 85, "approved": true, "recommendation": "Solid",\
                 "api_schema": "openapi: 3.1"}"""));

        var agents =
                Map.of(
                        "a1", AgentConfig.builder().id("a1").role("Agent").model("test").build(),
                        "a2", AgentConfig.builder().id("a2").role("Agent").model("test").build());
        var nodes = new HashMap<String, Node>();
        nodes.put(
                "parallel",
                ParallelNode.builder("parallel")
                        .branch(new Branch("b1", "a1", "Analyze", null, 1.0, List.of("api_schema")))
                        .branch(new Branch("b2", "a2", "Review", null, 1.0, List.of("api_schema")))
                        .consensus(null, ConsensusStrategy.UNANIMOUS)
                        .transitionRules(List.of(new SuccessTransition("end")))
                        .build());
        nodes.put("end", end("end"));
        var workflow =
                Workflow.builder()
                        .id("yields-merge")
                        .agents(agents)
                        .nodes(nodes)
                        .startNode("parallel")
                        .build();

        var result = executor.execute(workflow, new HashMap<>());

        var completed = (ExecutionResult.Completed) result;
        assertThat(completed.getExitStatus()).isEqualTo(ExitStatus.SUCCESS);
        assertThat(completed.getFinalState().getContext())
                .containsEntry("api_schema", "openapi: 3.1");
    }

    @Test
    void shouldMergeAllBranchYieldsForVoteStrategies() throws Exception {
        // b1+b3 approve → consensus reached, b2 rejects.
        // Vote strategies merge ALL yields – the vote gates the transition,
        // not the data. Every branch's domain output flows to downstream nodes.
        // 3 branches needed: majority requires >50% (strict), so 2/3 > 1.5 passes.
        var agent1 = mock(Agent.class);
        var agent2 = mock(Agent.class);
        var agent3 = mock(Agent.class);
        when(agentRegistry.getAgent("a1")).thenReturn(Optional.of(agent1));
        when(agentRegistry.getAgent("a2")).thenReturn(Optional.of(agent2));
        when(agentRegistry.getAgent("a3")).thenReturn(Optional.of(agent3));
        when(agent1.execute(any(), any()))
                .thenReturn(
                        AgentResponse.TextResponse.of(
                                """
                {"score": 90, "approved": true, "recommendation": "Good",\
                 "winner_data": "from-b1"}"""));
        when(agent2.execute(any(), any()))
                .thenReturn(
                        AgentResponse.TextResponse.of(
                                """
                {"score": 20, "approved": false, "recommendation": "Bad",\
                 "loser_data": "from-b2"}"""));
        when(agent3.execute(any(), any()))
                .thenReturn(
                        AgentResponse.TextResponse.of(
                                """
                {"score": 80, "approved": true, "recommendation": "Solid"}"""));

        var agents =
                Map.of(
                        "a1", AgentConfig.builder().id("a1").role("Agent").model("test").build(),
                        "a2", AgentConfig.builder().id("a2").role("Agent").model("test").build(),
                        "a3", AgentConfig.builder().id("a3").role("Agent").model("test").build());
        var nodes = new HashMap<String, Node>();
        nodes.put(
                "parallel",
                ParallelNode.builder("parallel")
                        .branch(new Branch("b1", "a1", "Work", null, 1.0, List.of("winner_data")))
                        .branch(new Branch("b2", "a2", "Work", null, 1.0, List.of("loser_data")))
                        .branch(new Branch("b3", "a3", "Work", null, 1.0, List.of()))
                        .consensus(null, ConsensusStrategy.MAJORITY_VOTE)
                        .transitionRules(
                                List.of(
                                        new SuccessTransition("end"),
                                        new FailureTransition("fail-end")))
                        .build());
        nodes.put("end", end("end"));
        nodes.put("fail-end", failEnd("fail-end"));
        var workflow =
                Workflow.builder()
                        .id("loser-isolation")
                        .agents(agents)
                        .nodes(nodes)
                        .startNode("parallel")
                        .build();

        var result = executor.execute(workflow, new HashMap<>());

        var completed = (ExecutionResult.Completed) result;
        assertThat(completed.getExitStatus()).isEqualTo(ExitStatus.SUCCESS);
        assertThat(completed.getFinalState().getContext()).containsEntry("winner_data", "from-b1");
        assertThat(completed.getFinalState().getContext()).containsEntry("loser_data", "from-b2");
    }

    // — Branch isolation ————————————————————————————————————————————————————

    @Test
    void shouldIsolateBranchContextFromSiblings() throws Exception {
        // Both branches read a shared "input" key from parent context.
        // Each produces a different yield. If isolation breaks, one branch
        // could see the other's extracted values during execution.
        var agent1 = mock(Agent.class);
        var agent2 = mock(Agent.class);
        when(agentRegistry.getAgent("a1")).thenReturn(Optional.of(agent1));
        when(agentRegistry.getAgent("a2")).thenReturn(Optional.of(agent2));
        when(agent1.execute(any(), any()))
                .thenReturn(
                        AgentResponse.TextResponse.of(
                                """
                {"score": 90, "approved": true, "recommendation": "Good",\
                 "branch1_out": "from-branch-1"}"""));
        when(agent2.execute(any(), any()))
                .thenReturn(
                        AgentResponse.TextResponse.of(
                                """
                {"score": 85, "approved": true, "recommendation": "OK",\
                 "branch2_out": "from-branch-2"}"""));

        var agents =
                Map.of(
                        "a1", AgentConfig.builder().id("a1").role("Agent").model("test").build(),
                        "a2", AgentConfig.builder().id("a2").role("Agent").model("test").build());
        var nodes = new HashMap<String, Node>();
        nodes.put(
                "parallel",
                ParallelNode.builder("parallel")
                        .branch(
                                new Branch(
                                        "b1",
                                        "a1",
                                        "Work on {input}",
                                        null,
                                        1.0,
                                        List.of("branch1_out")))
                        .branch(
                                new Branch(
                                        "b2",
                                        "a2",
                                        "Work on {input}",
                                        null,
                                        1.0,
                                        List.of("branch2_out")))
                        .consensus(null, ConsensusStrategy.UNANIMOUS)
                        .transitionRules(List.of(new SuccessTransition("end")))
                        .build());
        nodes.put("end", end("end"));
        var workflow =
                Workflow.builder()
                        .id("isolation-test")
                        .agents(agents)
                        .nodes(nodes)
                        .startNode("parallel")
                        .build();

        var initialContext = new HashMap<String, Object>();
        initialContext.put("input", "shared-data");

        var result = executor.execute(workflow, initialContext);

        var completed = (ExecutionResult.Completed) result;
        assertThat(completed.getExitStatus()).isEqualTo(ExitStatus.SUCCESS);
        // Both winners' yields merged
        assertThat(completed.getFinalState().getContext())
                .containsEntry("branch1_out", "from-branch-1")
                .containsEntry("branch2_out", "from-branch-2");
        // Parent input survived untouched
        assertThat(completed.getFinalState().getContext()).containsEntry("input", "shared-data");
    }

    // — Branch crash under StructuredTaskScope ————————————————————————————

    @Test
    void shouldProduceFailureWhenBranchThrowsRuntimeException() throws Exception {
        // If an agent throws a RuntimeException mid-flight, the branch must catch it
        // and return a FAILURE BranchResult — consistent with ForkNodeExecutor's
        // sub-flow error handling. The consensus evaluator then sees the failure and
        // routes via FailureTransition.
        var agent1 = mock(Agent.class);
        var agent2 = mock(Agent.class);
        when(agentRegistry.getAgent("reviewer1")).thenReturn(Optional.of(agent1));
        when(agentRegistry.getAgent("reviewer2")).thenReturn(Optional.of(agent2));
        when(agent1.execute(any(), any())).thenThrow(new RuntimeException("Simulated agent crash"));
        when(agent2.execute(any(), any()))
                .thenReturn(
                        AgentResponse.TextResponse.of(
                                """
                {"score": 90, "approved": true, "recommendation": "Good"}"""));

        var agents =
                Map.of(
                        "reviewer1",
                                AgentConfig.builder()
                                        .id("reviewer1")
                                        .role("Reviewer")
                                        .model("test")
                                        .build(),
                        "reviewer2",
                                AgentConfig.builder()
                                        .id("reviewer2")
                                        .role("Reviewer")
                                        .model("test")
                                        .build());
        var nodes = new HashMap<String, Node>();
        nodes.put(
                "parallel",
                ParallelNode.builder("parallel")
                        .branch("b1", "reviewer1", "Review")
                        .branch("b2", "reviewer2", "Review")
                        .consensus(null, ConsensusStrategy.UNANIMOUS)
                        .transitionRules(
                                List.of(
                                        new SuccessTransition("end"),
                                        new NoConsensusTransition("fail-end"),
                                        new FailureTransition("fail-end")))
                        .build());
        nodes.put("end", end("end"));
        nodes.put("fail-end", failEnd("fail-end"));
        var workflow =
                Workflow.builder()
                        .id("branch-crash")
                        .agents(agents)
                        .nodes(nodes)
                        .startNode("parallel")
                        .build();

        var result = executor.execute(workflow, new HashMap<>());

        // Crashed branch produces FAILURE, consensus fails → FailureTransition
        assertThat(result).isInstanceOf(ExecutionResult.Completed.class);
        assertThat(((ExecutionResult.Completed) result).getExitStatus())
                .isEqualTo(ExitStatus.FAILURE);
    }

    // — Consensus retry feedback ——————————————————————————————————————————

    @Test
    void shouldFeedVoteDetailsToProducerOnNoConsensusRetry() throws Exception {
        // Failed consensus formats vote details to a plain string at write time
        // (snapshot-safe — a raw ConsensusResult would not survive a checkpoint
        // between failure and transition). The bounded no-consensus backtrack must
        // promote that string to recommendation so the producer's retry prompt
        // carries the reviewers' objections.
        var producer = mock(Agent.class);
        var reviewer = mock(Agent.class);
        when(agentRegistry.getAgent("producer")).thenReturn(Optional.of(producer));
        when(agentRegistry.getAgent("reviewer1")).thenReturn(Optional.of(reviewer));
        when(agentRegistry.getAgent("reviewer2")).thenReturn(Optional.of(reviewer));
        when(producer.execute(any(), any()))
                .thenReturn(AgentResponse.TextResponse.of("Draft article"));
        when(reviewer.execute(any(), any()))
                .thenReturn(
                        AgentResponse.TextResponse.of(
                                """
                {"score": 20, "approved": false, "recommendation": "Too shallow"}"""));

        var agents =
                Map.of(
                        "producer",
                                AgentConfig.builder()
                                        .id("producer")
                                        .role("Writer")
                                        .model("test")
                                        .build(),
                        "reviewer1",
                                AgentConfig.builder()
                                        .id("reviewer1")
                                        .role("Reviewer")
                                        .model("test")
                                        .build(),
                        "reviewer2",
                                AgentConfig.builder()
                                        .id("reviewer2")
                                        .role("Reviewer")
                                        .model("test")
                                        .build());
        var nodes = new HashMap<String, Node>();
        nodes.put(
                "produce",
                StandardNode.builder()
                        .id("produce")
                        .agentId("producer")
                        .prompt("Write an article")
                        .transitionRules(List.of(new SuccessTransition("parallel")))
                        .build());
        nodes.put(
                "parallel",
                ParallelNode.builder("parallel")
                        .branch("b1", "reviewer1", "Review")
                        .branch("b2", "reviewer2", "Review")
                        .consensus(null, ConsensusStrategy.MAJORITY_VOTE)
                        .transitionRules(
                                List.of(
                                        new SuccessTransition("end"),
                                        new BoundedTransition(
                                                new NoConsensusTransition("produce"),
                                                "consensus",
                                                1,
                                                "fail-end")))
                        .build());
        nodes.put("end", end("end"));
        nodes.put("fail-end", failEnd("fail-end"));
        var workflow =
                Workflow.builder()
                        .id("consensus-retry-feedback")
                        .agents(agents)
                        .nodes(nodes)
                        .startNode("produce")
                        .build();

        var result = executor.execute(workflow, new HashMap<>());

        // Both rounds reject → budget 1 exhausted → escalation to fail-end.
        assertThat(result).isInstanceOf(ExecutionResult.Completed.class);
        assertThat(((ExecutionResult.Completed) result).getExitStatus())
                .isEqualTo(ExitStatus.FAILURE);

        var prompts = ArgumentCaptor.forClass(String.class);
        verify(producer, times(2)).execute(prompts.capture(), any());
        assertThat(prompts.getAllValues().getFirst()).doesNotContain("Too shallow");
        assertThat(prompts.getAllValues().get(1)).contains("Too shallow");
    }

    private static final String VOTE_FEEDBACK = "Cite the source";
    private static final String JUDGE_REASONING = "Branch b1 argues better";

    /// Every edge out of a consensus node hands its feedback on when marked, and only when
    /// marked: the branch votes, or the judge's reasoning in their place when a judge decides.
    @ParameterizedTest(name = "{0}")
    @MethodSource("consensusFeedbackEdges")
    void shouldCarryFeedbackForwardOnlyOnMarkedConsensusEdges(
            String edge,
            ConsensusStrategy strategy,
            boolean approved,
            TransitionRule rule,
            String expectedFeedback)
            throws Exception {
        var reviewer = mock(Agent.class);
        var writer = mock(Agent.class);
        when(agentRegistry.getAgent("reviewer")).thenReturn(Optional.of(reviewer));
        when(agentRegistry.getAgent("writer")).thenReturn(Optional.of(writer));
        when(reviewer.execute(any(), any()))
                .thenReturn(
                        AgentResponse.TextResponse.of(
                                "{\"score\": 50, \"approved\": "
                                        + approved
                                        + ", \"recommendation\": \""
                                        + VOTE_FEEDBACK
                                        + "\"}"));
        if (strategy == ConsensusStrategy.JUDGE_DECIDES) {
            var judge = mock(Agent.class);
            when(agentRegistry.getAgent("judge")).thenReturn(Optional.of(judge));
            when(judge.execute(any(), any()))
                    .thenReturn(
                            AgentResponse.TextResponse.of(
                                    "{\"decision\": "
                                            + approved
                                            + ", \"winning_branch\": \"b1\", \"reasoning\": \""
                                            + JUDGE_REASONING
                                            + "\"}"));
        }
        when(writer.execute(any(), any())).thenReturn(AgentResponse.TextResponse.of("done"));

        var nodes = new HashMap<String, Node>();
        nodes.put(
                "panel",
                ParallelNode.builder("panel")
                        .branch("b1", "reviewer", "Review")
                        .branch("b2", "reviewer", "Review")
                        .consensus(
                                strategy == ConsensusStrategy.JUDGE_DECIDES ? "judge" : null,
                                strategy)
                        .transitionRules(List.of(rule))
                        .build());
        nodes.put(
                "next",
                StandardNode.builder()
                        .id("next")
                        .agentId("writer")
                        .prompt("Polish")
                        .transitionRules(List.of(new SuccessTransition("end")))
                        .build());
        nodes.put("end", end("end"));
        var workflow =
                Workflow.builder()
                        .id("consensus-forward-feedback")
                        .agents(
                                Map.of(
                                        "reviewer",
                                        AgentConfig.builder()
                                                .id("reviewer")
                                                .role("Reviewer")
                                                .model("test")
                                                .build(),
                                        "writer",
                                        AgentConfig.builder()
                                                .id("writer")
                                                .role("Writer")
                                                .model("test")
                                                .build()))
                        .nodes(nodes)
                        .startNode("panel")
                        .build();

        var result = executor.execute(workflow, new HashMap<>());

        var prompt = ArgumentCaptor.forClass(String.class);
        verify(writer).execute(prompt.capture(), any());
        assertThat(prompt.getValue().contains("### Previous Feedback"))
                .isEqualTo(expectedFeedback != null);
        assertThat(prompt.getValue().contains(VOTE_FEEDBACK))
                .isEqualTo(VOTE_FEEDBACK.equals(expectedFeedback));
        assertThat(prompt.getValue().contains(JUDGE_REASONING))
                .isEqualTo(JUDGE_REASONING.equals(expectedFeedback));
        assertThat(((ExecutionResult.Completed) result).getFinalState().getContext())
                .doesNotContainKey("consensus_feedback:panel");
    }

    static Stream<Arguments> consensusFeedbackEdges() {
        var spent = new NoConsensusTransition("panel");
        return Stream.of(
                Arguments.of(
                        "reached, marked",
                        ConsensusStrategy.UNANIMOUS,
                        true,
                        new SuccessTransition("next", true),
                        VOTE_FEEDBACK),
                Arguments.of(
                        "reached, plain",
                        ConsensusStrategy.UNANIMOUS,
                        true,
                        new SuccessTransition("next"),
                        null),
                Arguments.of(
                        "not reached, marked",
                        ConsensusStrategy.UNANIMOUS,
                        false,
                        new NoConsensusTransition("next", true),
                        VOTE_FEEDBACK),
                Arguments.of(
                        "not reached, plain",
                        ConsensusStrategy.UNANIMOUS,
                        false,
                        new NoConsensusTransition("next"),
                        null),
                Arguments.of(
                        "escalation, marked",
                        ConsensusStrategy.UNANIMOUS,
                        false,
                        new BoundedTransition(spent, "consensus", 1, "next", true),
                        VOTE_FEEDBACK),
                Arguments.of(
                        "escalation, plain",
                        ConsensusStrategy.UNANIMOUS,
                        false,
                        new BoundedTransition(spent, "consensus", 1, "next"),
                        null),
                Arguments.of(
                        "judge approves, marked",
                        ConsensusStrategy.JUDGE_DECIDES,
                        true,
                        new SuccessTransition("next", true),
                        JUDGE_REASONING),
                Arguments.of(
                        "judge rejects, marked",
                        ConsensusStrategy.JUDGE_DECIDES,
                        false,
                        new NoConsensusTransition("next", true),
                        JUDGE_REASONING));
    }
}
