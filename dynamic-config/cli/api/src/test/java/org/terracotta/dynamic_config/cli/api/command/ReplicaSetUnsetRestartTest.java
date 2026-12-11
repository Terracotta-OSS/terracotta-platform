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
import org.junit.Ignore;
import org.junit.Test;
import org.terracotta.diagnostic.model.LogicalServerState;
import org.terracotta.dynamic_config.api.model.Cluster;
import org.terracotta.dynamic_config.api.model.Node;
import org.terracotta.dynamic_config.api.model.Node.Endpoint;
import org.terracotta.dynamic_config.api.model.NodeContext;
import org.terracotta.dynamic_config.api.model.Testing;
import org.terracotta.dynamic_config.cli.api.BaseTest;
import org.terracotta.dynamic_config.cli.api.nomad.NomadManager;
import org.terracotta.dynamic_config.cli.api.output.OutputService;
import org.terracotta.dynamic_config.cli.api.restart.RestartProgress;
import org.terracotta.dynamic_config.cli.api.restart.RestartService;
import org.terracotta.inet.HostPort;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static java.util.Arrays.asList;
import static java.util.function.Function.identity;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toMap;
import static java.util.stream.Collectors.toSet;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyZeroInteractions;
import static org.mockito.Mockito.when;
import static org.terracotta.diagnostic.model.LogicalServerState.ACTIVE;
import static org.terracotta.diagnostic.model.LogicalServerState.DIAGNOSTIC;
import static org.terracotta.diagnostic.model.LogicalServerState.PASSIVE;
import static org.terracotta.diagnostic.model.LogicalServerState.RELAY;
import static org.terracotta.diagnostic.model.LogicalServerState.REPLICA;
import static org.terracotta.diagnostic.model.LogicalServerState.REPLICA_START;
import static org.terracotta.diagnostic.model.LogicalServerState.REPLICA_SUSPENDED;
import static org.terracotta.dynamic_config.api.model.Testing.newTestCluster;
import static org.terracotta.dynamic_config.api.model.Testing.newTestStripe;
import static org.terracotta.dynamic_config.cli.api.command.Injector.inject;
import static org.terracotta.testing.ExceptionMatcher.throwing;

/**
 * Tests for replica set command restart behavior on an activated cluster.
 */
public class ReplicaSetUnsetRestartTest extends BaseTest {

  @SuppressWarnings("unchecked")
  @Override
  @Before
  public void setUp() throws Exception {
    super.setUp();
    nomadManager = mock(NomadManager.class);
    restartService = mock(RestartService.class);
    outputService = mock(OutputService.class);
  }

  @Test
  public void test_set_replica_restarts_all_nodes_at_once() throws Exception {
    Cluster cluster = testCluster1x2();
    mockCluster(cluster, ACTIVE, PASSIVE);

    RestartProgress progress = successfulProgress(cluster.determineEndpoints());
    when(restartService.restartNodes(any(), any(), any())).thenReturn(progress);

    createSetCommand(HostPort.create("localhost", 9411),
      "stripe.1.node.1.replica=true",
      "stripe.1.node.1.relay-hostname=relay-host",
      "stripe.1.node.1.relay-port=9510",
      "stripe.1.node.1.relay-group-port=9530"
    ).run();

    // All nodes (node1 and node2) are restarted together at once
    verify(restartService).restartNodes(
      argThat(endpoints -> names(endpoints).equals(Set.of("node1", "node2"))),
      any(),
      eq(EnumSet.of(REPLICA_START, REPLICA, REPLICA_SUSPENDED, DIAGNOSTIC))
    );

    // Verified that info message for replica conversion restart was output
    verify(outputService).info(
      eq("Performing automatic restart of nodes: {}. " +
        "This change converts the cluster to a disaster recovery replica. " +
        "If any node fails to restart, it will continue running with its previous configuration until restarted. " +
        "Please verify the node status or restart manually."),
      eq("node1@localhost:9411, node2@localhost:9412")
    );

    // No warnings logged
    verify(outputService, never()).warn(anyString(), any());
  }

  @Test
  public void test_set_replica_fails_when_relay_is_enabled_on_cluster() {
    Node node1 = Testing.newTestNode("node1", "localhost", 9411, Testing.N_UIDS[1]);
    Node node2 = Testing.newTestNode("node2", "localhost", 9412, Testing.N_UIDS[2])
      .setRelay(true)
      .setReplicaHostname("replica-host")
      .setReplicaPort(9510);
    Cluster cluster = newTestCluster("my-cluster", newTestStripe("stripe1", Testing.S_UIDS[1]).addNodes(node1, node2));
    mockCluster(cluster, ACTIVE, RELAY);

    SetAction command = createSetCommand(HostPort.create("localhost", 9411),
      "stripe.1.node.1.replica=true",
      "stripe.1.node.1.relay-hostname=relay-host",
      "stripe.1.node.1.relay-port=9510",
      "stripe.1.node.1.relay-group-port=9530"
    );

    assertThat(
      command::run,
      is(throwing(instanceOf(IllegalStateException.class)).andMessage(is(equalTo(
        "Cannot set replica on nodes: node1 while relay is enabled on nodes: node2. " +
          "Please disable relay on all nodes first, then set replica in a separate command.")))));

    verify(nomadManager, never()).runConfigurationChange(any(), any(), any(), any());
    verifyZeroInteractions(restartService);
  }

  @Test
  public void test_set_replica_fails_when_relay_is_disabled_in_same_command() {
    Node node1 = Testing.newTestNode("node1", "localhost", 9411, Testing.N_UIDS[1]);
    Node node2 = Testing.newTestNode("node2", "localhost", 9412, Testing.N_UIDS[2])
      .setRelay(true)
      .setReplicaHostname("replica-host")
      .setReplicaPort(9510);
    Cluster cluster = newTestCluster("my-cluster", newTestStripe("stripe1", Testing.S_UIDS[1]).addNodes(node1, node2));
    mockCluster(cluster, ACTIVE, RELAY);

    SetAction command = createSetCommand(HostPort.create("localhost", 9411),
      "stripe.1.node.2.relay=false",
      "stripe.1.node.1.replica=true",
      "stripe.1.node.1.relay-hostname=relay-host",
      "stripe.1.node.1.relay-port=9510",
      "stripe.1.node.1.relay-group-port=9530"
    );

    assertThat(
      command::run,
      is(throwing(instanceOf(IllegalStateException.class)).andMessage(is(equalTo(
        "Cannot set replica on nodes: node1 while relay is enabled on nodes: node2. " +
          "Please disable relay on all nodes first, then set replica in a separate command.")))));

    verify(nomadManager, never()).runConfigurationChange(any(), any(), any(), any());
    verifyZeroInteractions(restartService);
  }

  @Test
  public void test_set_replica_multistripe_restarts_all_nodes_at_once() throws Exception {
    Cluster cluster = testCluster2x2();
    mockCluster(cluster, ACTIVE, PASSIVE, ACTIVE, PASSIVE);

    RestartProgress progress = successfulProgress(cluster.determineEndpoints());
    when(restartService.restartNodes(any(), any(), any())).thenReturn(progress);

    createSetCommand(HostPort.create("localhost", 9411),
      "stripe.1.node.1.replica=true",
      "stripe.1.node.1.relay-hostname=relay-host1",
      "stripe.1.node.1.relay-port=9511",
      "stripe.1.node.1.relay-group-port=9531",
      "stripe.2.node.1.replica=true",
      "stripe.2.node.1.relay-hostname=relay-host2",
      "stripe.2.node.1.relay-port=9512",
      "stripe.2.node.1.relay-group-port=9532"
    ).run();

    verify(restartService).restartNodes(
      argThat(endpoints -> names(endpoints).equals(Set.of("node1", "node2", "node3", "node4"))),
      any(),
      eq(EnumSet.of(REPLICA_START, REPLICA, REPLICA_SUSPENDED, DIAGNOSTIC))
    );
  }

  @Test
  public void test_set_replica_fails_when_some_stripe_missing_replica() {
    Cluster cluster = testCluster2x2();
    mockCluster(cluster, ACTIVE, PASSIVE, ACTIVE, PASSIVE);

    SetAction command = createSetCommand(HostPort.create("localhost", 9411),
      "stripe.1.node.1.replica=true",
      "stripe.1.node.1.relay-hostname=relay-host1",
      "stripe.1.node.1.relay-port=9511",
      "stripe.1.node.1.relay-group-port=9531"
    );

    assertThat(
      command::run,
      is(throwing(instanceOf(org.terracotta.dynamic_config.api.service.MalformedClusterException.class)).andMessage(is(equalTo(
        "If any stripe has a replica node, all stripes must have exactly 1 replica node. " +
          "Stripes with a replica: [stripe1]. Stripes missing a replica: [stripe2]")))));

    verify(nomadManager, never()).runConfigurationChange(any(), any(), any(), any());
    verifyZeroInteractions(restartService);
  }

  @Test
  public void test_set_command_cannot_change_replica_of_the_same_node_twice() {
    mockCluster(testCluster1x2(), ACTIVE, PASSIVE);

    SetAction command = createSetCommand(HostPort.create("localhost", 9411),
      "stripe.1.node.1.replica=false",
      "node1:replica=true");

    assertThat(
      command::run,
      is(throwing(instanceOf(IllegalArgumentException.class)).andMessage(startsWith("Duplicate configurations found"))));

    verify(nomadManager, never()).runConfigurationChange(any(), any(), any(), any());
    verifyZeroInteractions(restartService);
  }

  @Test
  public void test_unset_replica_directly_is_blocked() throws Exception {
    mockCluster(replicaCluster1x2(), REPLICA, DIAGNOSTIC);

    UnsetAction command = createCommand(new UnsetAction(), HostPort.create("localhost", 9411), "node1:replica");

    assertThat(
      command::run,
      is(throwing(instanceOf(IllegalStateException.class)).andMessage(startsWith("Unset of 'replica' is not allowed"))));

    verify(nomadManager, never()).runConfigurationChangeViaDiagnostic(any(), any(), any());
    verifyZeroInteractions(restartService);
  }

  @Test
  public void test_set_replica_false_directly_is_blocked() throws Exception {
    mockCluster(replicaCluster1x2(), REPLICA, DIAGNOSTIC);

    SetAction command = createCommand(new SetAction(), HostPort.create("localhost", 9411), "stripe.1.node.1.replica=false");

    assertThat(
      command::run,
      is(throwing(instanceOf(IllegalStateException.class)).andMessage(startsWith("Unset of 'replica' is not allowed"))));

    verify(nomadManager, never()).runConfigurationChangeViaDiagnostic(any(), any(), any());
    verifyZeroInteractions(restartService);
  }

  @Test
  public void test_unset_replica_allowed_when_explicitly_permitted() throws Exception {
    mockCluster(replicaCluster1x2(), REPLICA, DIAGNOSTIC);

    UnsetAction command = createCommand(new UnsetAction(), HostPort.create("localhost", 9411), "node1:replica");
    command.setAllowReplicaUnset(true);
    command.run();

    verify(nomadManager).runConfigurationChangeViaDiagnostic(any(), any(), any());
    verifyZeroInteractions(restartService);
  }

  // node1 is the replica, node2 is its stripe peer which runs in diagnostic mode
  private Cluster replicaCluster1x2() {
    return newTestCluster("my-cluster", newTestStripe("stripe1", Testing.S_UIDS[1]).addNodes(
      Testing.newTestNode("node1", "localhost", 9411, Testing.N_UIDS[1])
        .setReplica(true)
        .setRelayHostname("relay-host")
        .setRelayPort(9510)
        .setRelayGroupPort(9530),
      Testing.newTestNode("node2", "localhost", 9412, Testing.N_UIDS[2])
    ));
  }

  private Cluster testCluster1x2() {
    return newTestCluster("my-cluster", newTestStripe("stripe1", Testing.S_UIDS[1]).addNodes(
      Testing.newTestNode("node1", "localhost", 9411, Testing.N_UIDS[1]),
      Testing.newTestNode("node2", "localhost", 9412, Testing.N_UIDS[2])
    ));
  }

  private Cluster testCluster2x2() {
    return newTestCluster("my-cluster",
      newTestStripe("stripe1", Testing.S_UIDS[1]).addNodes(
        Testing.newTestNode("node1", "localhost", 9411, Testing.N_UIDS[1]),
        Testing.newTestNode("node2", "localhost", 9412, Testing.N_UIDS[2])),
      newTestStripe("stripe2", Testing.S_UIDS[2]).addNodes(
        Testing.newTestNode("node3", "localhost", 9413, Testing.N_UIDS[3]),
        Testing.newTestNode("node4", "localhost", 9414, Testing.N_UIDS[4])));
  }

  private void mockCluster(Cluster cluster, LogicalServerState... states) {
    List<Node> nodes = new ArrayList<>(cluster.getNodes());
    for (int i = 0; i < nodes.size(); i++) {
      Node n = nodes.get(i);
      LogicalServerState state = states[i];
      String hostname = n.getHostname();
      int port = n.getPort().orDefault();
      when(topologyServiceMock(hostname, port).getRuntimeNodeContext()).thenReturn(new NodeContext(cluster, n.getUID()));
      when(topologyServiceMock(hostname, port).getUpcomingNodeContext()).thenReturn(new NodeContext(cluster, n.getUID()));
      when(topologyServiceMock(hostname, port).isActivated()).thenReturn(true);
      when(diagnosticServiceMock(hostname, port).getLogicalServerState()).thenReturn(state);
    }
  }

  private RestartProgress successfulProgress(Collection<Endpoint> endpoints) throws InterruptedException {
    RestartProgress progress = mock(RestartProgress.class);
    when(progress.await(any(Duration.class))).thenReturn(
      endpoints.stream().collect(toMap(
        identity(),
        endpoint -> endpoint.getNodeName().equals("node1") || endpoint.getNodeName().equals("node3") ? REPLICA : DIAGNOSTIC
      ))
    );
    return progress;
  }

  private SetAction createSetCommand(HostPort hostPort, String... configurationInputs) {
    return createCommand(new SetAction(), hostPort, configurationInputs);
  }

  private <T extends ConfigurationMutationAction> T createCommand(T command, HostPort hostPort, String... configurationInputs) {
    inject(command, asList(diagnosticServiceProvider, multiDiagnosticServiceProvider, nomadManager, restartService, stopService, nomadEntityProvider, outputService, jsonFactory, json));
    command.setNodes(List.of(hostPort));
    command.setConfigurationInputs(Stream.of(configurationInputs).map(ConfigurationInput::new).collect(toList()));
    return command;
  }

  private static Set<String> names(Collection<Endpoint> endpoints) {
    return endpoints.stream().map(Endpoint::getNodeName).collect(toSet());
  }
}
