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
import org.terracotta.diagnostic.model.LogicalServerState;
import org.terracotta.dynamic_config.api.model.Cluster;
import org.terracotta.dynamic_config.api.model.Node;
import org.terracotta.dynamic_config.api.model.Node.Endpoint;
import org.terracotta.dynamic_config.api.model.NodeContext;
import org.terracotta.dynamic_config.api.model.Testing;
import org.terracotta.dynamic_config.api.service.MalformedClusterException;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.verifyZeroInteractions;
import static org.mockito.Mockito.when;
import static org.terracotta.diagnostic.model.LogicalServerState.ACTIVE;
import static org.terracotta.diagnostic.model.LogicalServerState.PASSIVE;
import static org.terracotta.diagnostic.model.LogicalServerState.RELAY;
import static org.terracotta.diagnostic.model.LogicalServerState.UNREACHABLE;
import static org.terracotta.dynamic_config.api.model.Testing.newTestCluster;
import static org.terracotta.dynamic_config.api.model.Testing.newTestStripe;
import static org.terracotta.dynamic_config.cli.api.command.Injector.inject;
import static org.terracotta.testing.ExceptionMatcher.throwing;

/**
 * Tests the automatic restart of nodes on which relay is enabled on an activated cluster.
 */
public class RelaySetRestartTest extends BaseTest {

  private static final String CANNOT_ENABLE_RELAY_ON_ACTIVE_NODE1 = "Cannot enable relay on active node(s): node1. Relay can only be enabled on passive nodes.";

  @SuppressWarnings("unchecked")
  @Override
  @Before
  public void setUp() throws Exception {
    super.setUp();
    nomadManager = mock(NomadManager.class);
    restartService = mock(RestartService.class);
    outputService = mock(OutputService.class);

    // nodes on which relay is enabled are restarted at once
    lenient().when(restartService.restartNodes(any(), any(), any())).thenAnswer(invocation -> restartedAsRelays(invocation.getArgument(0)));
    // existing relay nodes are restarted after any change
    lenient().when(restartService.restartNodesIfPassives(any(), any(), any())).thenAnswer(invocation -> restartedAsRelays(invocation.getArgument(0)));
  }

  @Test
  public void test_set_relay_on_passive_restarts_it_without_auto_restart() {
    mockCluster(cluster1x2(), ACTIVE, PASSIVE);

    enableRelay("node2").run();

    verify(nomadManager).runConfigurationChange(any(), any(), any(), any());
    verify(restartService).restartNodes(argThat(endpoints -> names(endpoints).equals(Set.of("node2"))), any(), eq(EnumSet.of(RELAY)));
    verifyNoMoreInteractions(restartService);
    verify(outputService).info(
      contains("This change enables relay on these nodes, which must restart to become relay."),
      eq("node2@localhost:9412"));
  }

  @Test
  public void test_set_relay_with_auto_restart_restarts_the_node_only_once() {
    mockCluster(cluster1x2(), ACTIVE, PASSIVE);

    SetAction command = enableRelay("node2");
    command.setAutoRestart(true);
    command.run();

    // relay, replica-hostname and replica-port all require a node restart: the node must not be restarted again
    verify(restartService).restartNodes(argThat(endpoints -> names(endpoints).equals(Set.of("node2"))), any(), eq(EnumSet.of(RELAY)));
    verifyNoMoreInteractions(restartService);
  }

  @Test
  public void test_set_relay_on_passives_restarts_them_together() {
    mockCluster(cluster1x3(), ACTIVE, PASSIVE, PASSIVE);

    enableRelay("node2", "node3").run();

    // node1 stays active and non-relay
    verify(restartService).restartNodes(argThat(endpoints -> names(endpoints).equals(Set.of("node2", "node3"))), any(), eq(EnumSet.of(RELAY)));
    verifyNoMoreInteractions(restartService);
  }

  @Test
  public void test_set_relay_on_active_is_rejected() {
    mockCluster(cluster1x3(), ACTIVE, PASSIVE, PASSIVE);

    assertThat(enableRelay("node1")::run, is(throwing(instanceOf(IllegalStateException.class)).andMessage(is(equalTo(CANNOT_ENABLE_RELAY_ON_ACTIVE_NODE1)))));
    verify(nomadManager, never()).runConfigurationChange(any(), any(), any(), any());
    verifyZeroInteractions(restartService);
  }

  @Test
  public void test_set_relay_on_active_and_passive_is_rejected() {
    mockCluster(cluster1x3(), ACTIVE, PASSIVE, PASSIVE);

    assertThat(enableRelay("node1", "node2")::run, is(throwing(instanceOf(IllegalStateException.class)).andMessage(is(equalTo(CANNOT_ENABLE_RELAY_ON_ACTIVE_NODE1)))));
    verify(nomadManager, never()).runConfigurationChange(any(), any(), any(), any());
    verifyZeroInteractions(restartService);
  }

  @Test
  public void test_change_on_existing_relay_does_not_restart_it_as_a_new_relay() {
    Cluster cluster = cluster1x2();
    cluster.getNode(Testing.N_UIDS[2]).get().setRelay(true).setReplicaHostname("replica-host").setReplicaPort(9510);
    mockCluster(cluster, ACTIVE, RELAY);

    createCommand("node2:replica-port=9511").run();

    // restarted like any other existing relay
    verify(restartService).restartNodesIfPassives(argThat(endpoints -> names(endpoints).equals(Set.of("node2"))), any(), any());
    verify(restartService, never()).restartNodes(any(), any(), any());
    verifyNoMoreInteractions(restartService);
  }

  @Test
  public void test_set_relay_on_all_nodes_of_a_stripe_is_rejected() {
    mockCluster(cluster1x2(), ACTIVE, PASSIVE);

    SetAction command = enableRelay("node1", "node2");

    assertThat(command::run, is(throwing(instanceOf(MalformedClusterException.class)).andMessage(is(equalTo(
      "Stripe with name: stripe1 has only relay nodes: [node1, node2]. A stripe must have at least 1 non-relay node.")))));
    verify(nomadManager, never()).runConfigurationChange(any(), any(), any(), any());
    verifyZeroInteractions(restartService);
  }

  @Test
  public void test_set_relay_on_active_is_rejected_even_with_force() {
    mockCluster(cluster1x3(), ACTIVE, PASSIVE, PASSIVE);

    SetAction command = enableRelay("node1");
    command.setForce(true);

    assertThat(command::run, is(throwing(instanceOf(IllegalStateException.class)).andMessage(is(equalTo(CANNOT_ENABLE_RELAY_ON_ACTIVE_NODE1)))));
    verify(nomadManager, never()).runConfigurationChange(any(), any(), any(), any());
    verifyZeroInteractions(restartService);
  }

  @Test
  public void test_swapping_relay_from_relay_to_passive_is_allowed() {
    Cluster cluster = cluster1x3();
    cluster.getNode(Testing.N_UIDS[3]).get().setRelay(true).setReplicaHostname("replica-host").setReplicaPort(9510);
    mockCluster(cluster, ACTIVE, PASSIVE, RELAY);

    createCommand("node2:relay=true", "node2:replica-hostname=replica-host", "node2:replica-port=9511", "node3:relay=false").run();

    // node2 restarts as a relay, node3 restarts like any other existing relay and comes back as a passive
    verify(nomadManager).runConfigurationChange(any(), any(), any(), any());
    verify(restartService).restartNodes(argThat(endpoints -> names(endpoints).equals(Set.of("node2"))), any(), eq(EnumSet.of(RELAY)));
    verify(restartService).restartNodesIfPassives(argThat(endpoints -> names(endpoints).equals(Set.of("node3"))), any(), any());
    verifyNoMoreInteractions(restartService);
  }

  private Cluster cluster1x2() {
    return newTestCluster("my-cluster", newTestStripe("stripe1", Testing.S_UIDS[1]).addNodes(
      Testing.newTestNode("node1", "localhost", 9411, Testing.N_UIDS[1]),
      Testing.newTestNode("node2", "localhost", 9412, Testing.N_UIDS[2])
    ));
  }

  private Cluster cluster1x3() {
    return newTestCluster("my-cluster", newTestStripe("stripe1", Testing.S_UIDS[1]).addNodes(
      Testing.newTestNode("node1", "localhost", 9411, Testing.N_UIDS[1]),
      Testing.newTestNode("node2", "localhost", 9412, Testing.N_UIDS[2]),
      Testing.newTestNode("node3", "localhost", 9413, Testing.N_UIDS[3])
    ));
  }

  private void mockCluster(Cluster cluster, LogicalServerState... states) {
    List<Node> nodes = new ArrayList<>(cluster.getNodes());
    for (int i = 0; i < nodes.size(); i++) {
      Node n = nodes.get(i);
      String hostname = n.getHostname();
      int port = n.getPort().orDefault();
      when(topologyServiceMock(hostname, port).getRuntimeNodeContext()).thenReturn(new NodeContext(cluster, n.getUID()));
      when(topologyServiceMock(hostname, port).getUpcomingNodeContext()).thenReturn(new NodeContext(cluster, n.getUID()));
      when(topologyServiceMock(hostname, port).isActivated()).thenReturn(true);
      when(diagnosticServiceMock(hostname, port).getLogicalServerState()).thenReturn(states[i]);
    }
  }

  private static RestartProgress restartedAsRelays(Collection<Endpoint> endpoints) throws InterruptedException {
    RestartProgress progress = mock(RestartProgress.class);
    when(progress.await(any(Duration.class))).thenReturn(endpoints.stream().collect(toMap(identity(), endpoint -> RELAY)));
    return progress;
  }

  private SetAction enableRelay(String... nodeNames) {
    return createCommand(Stream.of(nodeNames)
      .flatMap(name -> Stream.of(name + ":relay=true", name + ":replica-hostname=replica-host", name + ":replica-port=9510"))
      .toArray(String[]::new));
  }

  private SetAction createCommand(String... configurationInputs) {
    SetAction command = new SetAction();
    inject(command, asList(diagnosticServiceProvider, multiDiagnosticServiceProvider, nomadManager, restartService, stopService, nomadEntityProvider, outputService, jsonFactory, json));
    command.setNodes(List.of(HostPort.create("localhost", 9411)));
    command.setConfigurationInputs(Stream.of(configurationInputs).map(ConfigurationInput::new).collect(toList()));
    return command;
  }

  private static Set<String> names(Collection<Endpoint> endpoints) {
    return endpoints.stream().map(Endpoint::getNodeName).collect(toSet());
  }
}
