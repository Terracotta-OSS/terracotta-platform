/*
 * Copyright Terracotta, Inc.
 * Copyright IBM Corp. 2026
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.terracotta.dynamic_config.cli.api.command;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.junit.MockitoJUnitRunner;
import org.terracotta.common.struct.MemoryUnit;
import org.terracotta.common.struct.Measure;
import org.terracotta.common.struct.TimeUnit;
import org.terracotta.diagnostic.client.connection.DiagnosticServiceProviderException;
import org.terracotta.dynamic_config.api.model.Cluster;
import org.terracotta.dynamic_config.api.model.FailoverPriority;
import org.terracotta.dynamic_config.api.model.Node;
import org.terracotta.dynamic_config.api.model.NodeContext;
import org.terracotta.dynamic_config.api.model.Testing;
import org.terracotta.dynamic_config.cli.api.BaseTest;
import org.terracotta.inet.HostPort;

import java.util.concurrent.atomic.AtomicInteger;

import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.terracotta.diagnostic.model.LogicalServerState.ACTIVE;
import static org.terracotta.diagnostic.model.LogicalServerState.DIAGNOSTIC;
import static org.terracotta.diagnostic.model.LogicalServerState.PASSIVE;
import static org.terracotta.diagnostic.model.LogicalServerState.REPLICA;
import static org.terracotta.diagnostic.model.LogicalServerState.REPLICA_START;
import static org.terracotta.diagnostic.model.LogicalServerState.REPLICA_SUSPENDED;
import static org.terracotta.diagnostic.model.LogicalServerState.UNREACHABLE;
import static org.terracotta.dynamic_config.api.model.Testing.newTestCluster;
import static org.terracotta.dynamic_config.api.model.Testing.newTestStripe;
import static org.terracotta.dynamic_config.cli.api.command.Injector.inject;
import static org.terracotta.testing.ExceptionMatcher.throwing;

@RunWith(MockitoJUnitRunner.class)
public class ReplicaFailoverActionTest extends BaseTest {
  private final Node node1_1 = Testing.newTestNode("node1_1", "localhost", 9410, Testing.N_UIDS[1]);
  private final Node node2_1 = Testing.newTestNode("node2_1", "localhost", 9411, Testing.N_UIDS[2]);
  Cluster cluster = newTestCluster("my-cluster",
    newTestStripe("stripe1", Testing.S_UIDS[1]).addNodes(node1_1),
    newTestStripe("stripe2", Testing.S_UIDS[2]).addNodes(node2_1))
    .putOffheapResource("foo", 1, MemoryUnit.GB);

  @Override
  @Before
  public void setUp() throws Exception {
    super.setUp();
    when(topologyServiceMock("localhost", 9410).getRuntimeNodeContext()).thenReturn(new NodeContext(cluster, node1_1.getUID()));
    when(topologyServiceMock("localhost", 9410).getUpcomingNodeContext()).thenReturn(new NodeContext(cluster, node1_1.getUID()));
    when(topologyServiceMock("localhost", 9411).getUpcomingNodeContext()).thenReturn(new NodeContext(cluster, node2_1.getUID()));
    when(topologyServiceMock("localhost", 9411).getRuntimeNodeContext()).thenReturn(new NodeContext(cluster, node2_1.getUID()));
    when(diagnosticServiceMock("localhost", 9410).replicaFailoverToActive()).thenReturn(true);
    when(diagnosticServiceMock("localhost", 9411).replicaFailoverToActive()).thenReturn(true);
  }

  @Test
  public void test_replica_failover_fails_if_any_node_is_unreachable() {
    when(diagnosticServiceMock("localhost", 9410).getLogicalServerState()).thenReturn(UNREACHABLE);
    when(diagnosticServiceMock("localhost", 9411).getLogicalServerState()).thenReturn(REPLICA);

    ReplicaFailoverAction command = command();
    command.setNodes(singletonList(HostPort.create("localhost", 9410)));
    assertThat(
      command::run,
      is(throwing(instanceOf(IllegalStateException.class)).andMessage(containsString("Cannot execute replica-failover: the following nodes are unreachable:"))));
  }

  @Test
  public void test_replica_failover_fails_if_stripe_has_no_primary_nodes() {
    Node node1_2 = Testing.newTestNode("node1_2", "localhost", 9412, Testing.N_UIDS[3]);
    Cluster twoNodesStripe = newTestCluster("my-cluster",
      newTestStripe("stripe1", Testing.S_UIDS[1]).addNodes(node1_1, node1_2),
      newTestStripe("stripe2", Testing.S_UIDS[2]).addNodes(node2_1));
    when(topologyServiceMock("localhost", 9410).getRuntimeNodeContext()).thenReturn(new NodeContext(twoNodesStripe, node1_1.getUID()));
    when(topologyServiceMock("localhost", 9410).getUpcomingNodeContext()).thenReturn(new NodeContext(twoNodesStripe, node1_1.getUID()));
    when(diagnosticServiceMock("localhost", 9410).getLogicalServerState()).thenReturn(DIAGNOSTIC);
    when(diagnosticServiceMock("localhost", 9412).getLogicalServerState()).thenReturn(DIAGNOSTIC);
    when(diagnosticServiceMock("localhost", 9411).getLogicalServerState()).thenReturn(REPLICA);

    ReplicaFailoverAction command = command();
    command.setNodes(singletonList(HostPort.create("localhost", 9410)));
    assertThat(
      command::run,
      is(throwing(instanceOf(IllegalStateException.class)).andMessage(containsString("the nodes are not in the expected states: stripe1{node1_1=DIAGNOSTIC, node1_2=DIAGNOSTIC}"))));
    verify(diagnosticServiceMock("localhost", 9411), never()).replicaFailoverToActive();
  }

  @Test
  public void test_replica_failover_accepts_replica_or_active_with_diagnostic_nodes() {
    Node node1_2 = Testing.newTestNode("node1_2", "localhost", 9412, Testing.N_UIDS[3]);
    Cluster twoNodesStripe = newTestCluster("my-cluster",
      newTestStripe("stripe1", Testing.S_UIDS[1]).addNodes(node1_1, node1_2),
      newTestStripe("stripe2", Testing.S_UIDS[2]).addNodes(node2_1));
    when(topologyServiceMock("localhost", 9410).getRuntimeNodeContext()).thenReturn(new NodeContext(twoNodesStripe, node1_1.getUID()));
    when(topologyServiceMock("localhost", 9410).getUpcomingNodeContext()).thenReturn(new NodeContext(twoNodesStripe, node1_1.getUID()));
    when(diagnosticServiceMock("localhost", 9410).getLogicalServerState()).thenReturn(REPLICA, ACTIVE);
    when(diagnosticServiceMock("localhost", 9412).getLogicalServerState()).thenReturn(DIAGNOSTIC);
    when(diagnosticServiceMock("localhost", 9411).getLogicalServerState()).thenReturn(ACTIVE);
    doAnswer(invocation -> {
      when(diagnosticServiceMock("localhost", 9412).getLogicalServerState()).thenReturn(PASSIVE);
      return null;
    }).when(dynamicConfigServiceMock("localhost", 9412)).restart(any());

    ReplicaFailoverAction command = command();
    command.setNodes(singletonList(HostPort.create("localhost", 9410)));
    command.run();

    // only the replica is triggered. The stripe that is already active is left untouched.
    verify(diagnosticServiceMock("localhost", 9410)).replicaFailoverToActive();
    verify(diagnosticServiceMock("localhost", 9411), never()).replicaFailoverToActive();
    // diagnostic server is restarted, so just check whether it passes with PASSIVE
    when(diagnosticServiceMock("localhost", 9412).getLogicalServerState()).thenReturn(PASSIVE);
  }

  @Test
  public void test_replica_failover_does_not_trigger_anything_if_all_stripes_are_active() {
    when(diagnosticServiceMock("localhost", 9410).getLogicalServerState()).thenReturn(ACTIVE);
    when(diagnosticServiceMock("localhost", 9411).getLogicalServerState()).thenReturn(ACTIVE);

    ReplicaFailoverAction command = command();
    command.setNodes(singletonList(HostPort.create("localhost", 9410)));
    command.run();

    verify(diagnosticServiceMock("localhost", 9410), never()).replicaFailoverToActive();
    verify(diagnosticServiceMock("localhost", 9411), never()).replicaFailoverToActive();
  }

  @Test
  public void test_replica_failover_calls_replicaFailoverToActive_on_all_replica_or_replica_start_nodes() {
    when(diagnosticServiceMock("localhost", 9410).getLogicalServerState()).thenReturn(REPLICA, ACTIVE);
    when(diagnosticServiceMock("localhost", 9411).getLogicalServerState()).thenReturn(REPLICA_START, ACTIVE);

    ReplicaFailoverAction command = command();
    command.setNodes(singletonList(HostPort.create("localhost", 9410)));
    command.run();

    verify(diagnosticServiceMock("localhost", 9410)).replicaFailoverToActive();
    verify(diagnosticServiceMock("localhost", 9411)).replicaFailoverToActive();
  }

  @Test
  public void test_replica_failover_fails_if_a_node_does_not_become_active() {
    when(diagnosticServiceMock("localhost", 9410).getLogicalServerState()).thenReturn(REPLICA, ACTIVE);
    when(diagnosticServiceMock("localhost", 9411).getLogicalServerState()).thenReturn(REPLICA);

    ReplicaFailoverAction command = command();
    command.setFailoverWaitTime(Measure.of(1, TimeUnit.SECONDS));
    command.setNodes(singletonList(HostPort.create("localhost", 9410)));
    assertThat(
      command::run,
      is(throwing(instanceOf(IllegalStateException.class))
        .andMessage(allOf(
          containsString("Replica failover is not complete: the following nodes did not become ACTIVE within 1 seconds: node2_1=REPLICA."),
          containsString("Please run the command again. If they still do not become ACTIVE, please seek support.")))));
  }

  @Test
  public void test_replica_failover_allows_blocked_transition_in_consistency_mode() {
    cluster.setFailoverPriority(FailoverPriority.consistency());
    when(diagnosticServiceMock("localhost", 9410).getLogicalServerState()).thenReturn(REPLICA, REPLICA_SUSPENDED, ACTIVE);
    when(diagnosticServiceMock("localhost", 9411).getLogicalServerState()).thenReturn(REPLICA, ACTIVE);

    ReplicaFailoverAction command = command();
    command.setNodes(singletonList(HostPort.create("localhost", 9410)));
    command.run();

    verify(diagnosticServiceMock("localhost", 9410)).allowRequestedTransition();
    verify(diagnosticServiceMock("localhost", 9411), never()).allowRequestedTransition();
  }

  @Test
  public void test_replica_failover_retries_unset_if_diagnostic_connection_fails() {
    when(diagnosticServiceMock("localhost", 9410).getLogicalServerState()).thenReturn(REPLICA, ACTIVE);
    when(diagnosticServiceMock("localhost", 9411).getLogicalServerState()).thenReturn(REPLICA, ACTIVE);

    AtomicInteger calls = new AtomicInteger();
    ReplicaFailoverAction command = command();
    command.unsetAction = new UnsetAction() {
      @Override
      public void run() {
        if (calls.getAndIncrement() == 0) {
          throw new DiagnosticServiceProviderException("Failed to connect to: localhost:9410: connection closed");
        }
      }
    };
    command.setNodes(singletonList(HostPort.create("localhost", 9410)));
    command.run();
    assertThat(calls.get(), is(2));
  }

  private ReplicaFailoverAction command() {
    ReplicaFailoverAction command = new ReplicaFailoverAction();
    inject(command, asList(diagnosticServiceProvider, multiDiagnosticServiceProvider, nomadManager, restartService, stopService, nomadEntityProvider, outputService, jsonFactory, json));
    return command;
  }
}
