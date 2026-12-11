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
import org.terracotta.diagnostic.client.DiagnosticOperationUnsupportedException;
import org.terracotta.diagnostic.model.LogicalServerState;
import org.terracotta.dynamic_config.api.model.Cluster;
import org.terracotta.dynamic_config.api.model.Node;
import org.terracotta.dynamic_config.api.model.Node.Endpoint;
import org.terracotta.dynamic_config.api.model.NodeContext;
import org.terracotta.dynamic_config.api.model.Testing;
import org.terracotta.dynamic_config.api.model.UID;
import org.terracotta.dynamic_config.api.model.nomad.MultiSettingNomadChange;
import org.terracotta.dynamic_config.cli.api.BaseTest;
import org.terracotta.dynamic_config.cli.api.nomad.NomadManager;
import org.terracotta.dynamic_config.cli.api.output.OutputService;
import org.terracotta.dynamic_config.cli.api.restart.RestartProgress;
import org.terracotta.dynamic_config.cli.api.restart.RestartService;
import org.terracotta.inet.HostPort;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static java.util.Arrays.asList;
import static java.util.function.Function.identity;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toMap;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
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
 * Tests that the relay nodes targeted by a change validated against the node's own machine (i.e. a directory)
 * are asked to validate it before the change is committed.
 */
public class RelayLocalValidationTest extends BaseTest {

  private static final String REJECTION = "Directory: /bad doesn't have write permissions for the user: tc running the server process";

  @SuppressWarnings("unchecked")
  @Override
  @Before
  public void setUp() throws Exception {
    super.setUp();
    nomadManager = mock(NomadManager.class);
    restartService = mock(RestartService.class);
    outputService = mock(OutputService.class);

    // relay nodes are automatically restarted after a change
    lenient().when(restartService.restartNodesIfPassives(any(), any(), any())).thenAnswer(invocation -> {
      Collection<Endpoint> endpoints = invocation.getArgument(0);
      RestartProgress progress = mock(RestartProgress.class);
      when(progress.await(any(Duration.class))).thenReturn(endpoints.stream().collect(toMap(identity(), endpoint -> RELAY)));
      return progress;
    });
  }

  @Test
  public void test_relay_targeted_at_node_level_validates_change_before_commit() {
    mockCluster(cluster1x3(), ACTIVE, PASSIVE, RELAY);

    createSetCommand("node3:log-dir=/good").run();

    verify(dynamicConfigServiceMock("localhost", 9413)).validateChange(any(MultiSettingNomadChange.class));
    verify(nomadManager).runConfigurationChange(any(), any(), any(), any());
  }

  @Test
  public void test_relay_targeted_at_cluster_level_validates_change_before_commit() {
    mockCluster(cluster1x3(), ACTIVE, PASSIVE, RELAY);

    createSetCommand("log-dir=/good").run();

    verify(dynamicConfigServiceMock("localhost", 9413)).validateChange(any(MultiSettingNomadChange.class));
    // active and passive are not asked: they validate the change during the Nomad prepare
    verify(dynamicConfigServiceMock("localhost", 9411), never()).validateChange(any());
    verify(dynamicConfigServiceMock("localhost", 9412), never()).validateChange(any());
    verify(nomadManager).runConfigurationChange(any(), any(), any(), any());
  }

  @Test
  public void test_relay_targeted_at_stripe_level_only_validates_on_relay_of_this_stripe() {
    mockCluster(cluster2x3(), ACTIVE, PASSIVE, RELAY, ACTIVE, PASSIVE, RELAY);

    createSetCommand("stripe.1.log-dir=/good").run();

    verify(dynamicConfigServiceMock("localhost", 9413)).validateChange(any(MultiSettingNomadChange.class));
    verify(dynamicConfigServiceMock("localhost", 9416), never()).validateChange(any());
    verify(nomadManager).runConfigurationChange(any(), any(), any(), any());
  }

  @Test
  public void test_relay_not_targeted_is_not_asked_to_validate() {
    mockCluster(cluster1x3(), ACTIVE, PASSIVE, RELAY);

    createSetCommand("node1:log-dir=/good").run();

    verify(dynamicConfigServiceMock("localhost", 9413), never()).validateChange(any());
    verify(nomadManager).runConfigurationChange(any(), any(), any(), any());
  }

  @Test
  public void test_relay_targeted_by_setting_without_local_validation_is_not_asked_to_validate() {
    // relay is not reachable: this must not prevent the change since logger-overrides is not validated against the node's machine
    mockCluster(cluster1x3(), ACTIVE, PASSIVE, UNREACHABLE);

    createSetCommand("stripe.1.node.3.logger-overrides=org.terracotta.foo:TRACE").run();

    verify(dynamicConfigServiceMock("localhost", 9413), never()).validateChange(any());
    verify(nomadManager).runConfigurationChange(any(), any(), any(), any());
  }

  @Test
  public void test_relay_rejecting_change_fails_command() {
    mockCluster(cluster1x3(), ACTIVE, PASSIVE, RELAY);
    when(dynamicConfigServiceMock("localhost", 9413).validateChange(any())).thenReturn(Optional.of(REJECTION));

    SetAction command = createSetCommand("log-dir=/bad");

    assertThat(command::run, is(throwing(instanceOf(IllegalStateException.class)).andMessage(allOf(
        startsWith("The change cannot be applied because it was rejected by relay node(s):"),
        containsString("node3: " + REJECTION)))));
    verify(nomadManager, never()).runConfigurationChange(any(), any(), any(), any());
    verify(restartService, never()).restartNodesIfPassives(any(), any(), any());
  }

  @Test
  public void test_relay_rejecting_change_fails_command_even_with_force() {
    mockCluster(cluster1x3(), ACTIVE, PASSIVE, RELAY);
    when(dynamicConfigServiceMock("localhost", 9413).validateChange(any())).thenReturn(Optional.of(REJECTION));

    SetAction command = createSetCommand("log-dir=/bad");
    command.setForce(true);

    assertThat(command::run, is(throwing(instanceOf(IllegalStateException.class)).andMessage(containsString("node3: " + REJECTION))));
    verify(nomadManager, never()).runConfigurationChange(any(), any(), any(), any());
  }

  @Test
  public void test_all_rejecting_relays_are_reported() {
    mockCluster(cluster2x3(), ACTIVE, PASSIVE, RELAY, ACTIVE, PASSIVE, RELAY);
    when(dynamicConfigServiceMock("localhost", 9413).validateChange(any())).thenReturn(Optional.of(REJECTION));
    when(dynamicConfigServiceMock("localhost", 9416).validateChange(any())).thenReturn(Optional.of(REJECTION));

    SetAction command = createSetCommand("log-dir=/bad");

    assertThat(command::run, is(throwing(instanceOf(IllegalStateException.class)).andMessage(allOf(
        containsString("node3: " + REJECTION),
        containsString("node6: " + REJECTION)))));
    verify(nomadManager, never()).runConfigurationChange(any(), any(), any(), any());
  }

  @Test
  public void test_mixed_command_is_rejected_as_a_whole_when_relay_rejects() {
    mockCluster(cluster1x3(), ACTIVE, PASSIVE, RELAY);
    when(dynamicConfigServiceMock("localhost", 9413).validateChange(any())).thenReturn(Optional.of(REJECTION));

    SetAction command = createSetCommand("node1:log-dir=/good", "node3:log-dir=/bad");

    assertThat(command::run, is(throwing(instanceOf(IllegalStateException.class)).andMessage(containsString("node3: " + REJECTION))));
    verify(nomadManager, never()).runConfigurationChange(any(), any(), any(), any());
  }

  @Test
  public void test_unreachable_relay_fails_command_without_force() {
    mockCluster(cluster1x3(), ACTIVE, PASSIVE, UNREACHABLE);

    SetAction command = createSetCommand("log-dir=/good");

    assertThat(command::run, is(throwing(instanceOf(IllegalStateException.class)).andMessage(allOf(
        startsWith("The change targets relay node(s) that must validate it, but they could not be asked to:"),
        containsString("node3: node is not reachable"),
        containsString("Please ensure these relay nodes are online.")))));
    verify(nomadManager, never()).runConfigurationChange(any(), any(), any(), any());
  }

  @Test
  public void test_unreachable_relay_is_skipped_with_force() {
    mockCluster(cluster1x3(), ACTIVE, PASSIVE, UNREACHABLE);

    SetAction command = createSetCommand("log-dir=/good");
    command.setForce(true);
    command.run();

    verify(outputService).warn(argThat(message -> message.contains("The change was not validated on relay node(s):") && message.contains("node3: node is not reachable")));
    verify(nomadManager).runConfigurationChange(any(), any(), any(), any());
  }

  @Test
  public void test_relay_unable_to_validate_fails_command_without_force() {
    mockCluster(cluster1x3(), ACTIVE, PASSIVE, RELAY);
    when(dynamicConfigServiceMock("localhost", 9413).validateChange(any())).thenThrow(new DiagnosticOperationUnsupportedException("UNKNOWN CMD"));

    SetAction command = createSetCommand("log-dir=/good");

    assertThat(command::run, is(throwing(instanceOf(IllegalStateException.class)).andMessage(allOf(
        startsWith("The change targets relay node(s) that must validate it, but they could not be asked to:"),
        containsString("node3: unable to validate the change: UNKNOWN CMD")))));
    verify(nomadManager, never()).runConfigurationChange(any(), any(), any(), any());
  }

  @Test
  public void test_relay_unable_to_validate_is_skipped_with_force() {
    mockCluster(cluster1x3(), ACTIVE, PASSIVE, RELAY);
    when(dynamicConfigServiceMock("localhost", 9413).validateChange(any())).thenThrow(new DiagnosticOperationUnsupportedException("UNKNOWN CMD"));

    SetAction command = createSetCommand("log-dir=/good");
    command.setForce(true);
    command.run();

    verify(outputService).warn(argThat(message -> message.contains("The change was not validated on relay node(s):") && message.contains("node3: unable to validate the change")));
    verify(nomadManager).runConfigurationChange(any(), any(), any(), any());
  }

  @Test
  public void test_relay_accepting_change_does_not_warn() {
    mockCluster(cluster1x3(), ACTIVE, PASSIVE, RELAY);

    createSetCommand("log-dir=/good").run();

    verify(outputService, never()).warn(argThat(message -> message.contains("was not validated on relay")));
    verify(nomadManager).runConfigurationChange(any(), any(), any(), any());
  }

  // stripe1: node1 (active), node2 (passive), node3 (relay)
  private static Cluster cluster1x3() {
    return newTestCluster("my-cluster", newTestStripe("stripe1", Testing.S_UIDS[1]).addNodes(
        Testing.newTestNode("node1", "localhost", 9411, Testing.N_UIDS[1]),
        Testing.newTestNode("node2", "localhost", 9412, Testing.N_UIDS[2]),
        relayNode("node3", 9413, Testing.N_UIDS[3])));
  }

  // stripe1: node1 (active), node2 (passive), node3 (relay)
  // stripe2: node4 (active), node5 (passive), node6 (relay)
  private static Cluster cluster2x3() {
    return newTestCluster("my-cluster",
        newTestStripe("stripe1", Testing.S_UIDS[1]).addNodes(
            Testing.newTestNode("node1", "localhost", 9411, Testing.N_UIDS[1]),
            Testing.newTestNode("node2", "localhost", 9412, Testing.N_UIDS[2]),
            relayNode("node3", 9413, Testing.N_UIDS[3])),
        newTestStripe("stripe2", Testing.S_UIDS[2]).addNodes(
            Testing.newTestNode("node4", "localhost", 9414, Testing.N_UIDS[4]),
            Testing.newTestNode("node5", "localhost", 9415, Testing.N_UIDS[5]),
            relayNode("node6", 9416, Testing.N_UIDS[6])));
  }

  private static Node relayNode(String name, int port, UID uid) {
    return Testing.newTestNode(name, "localhost", port, uid)
        .setRelay(true)
        .setReplicaHostname("replica-host")
        .setReplicaPort(9510);
  }

  private void mockCluster(Cluster cluster, LogicalServerState... states) {
    List<Node> nodes = new ArrayList<>(cluster.getNodes());
    for (int i = 0; i < nodes.size(); i++) {
      Node n = nodes.get(i);
      String hostname = n.getHostname();
      int port = n.getPort().orDefault();
      lenient().when(topologyServiceMock(hostname, port).getRuntimeNodeContext()).thenReturn(new NodeContext(cluster, n.getUID()));
      lenient().when(topologyServiceMock(hostname, port).getUpcomingNodeContext()).thenReturn(new NodeContext(cluster, n.getUID()));
      lenient().when(topologyServiceMock(hostname, port).isActivated()).thenReturn(true);
      lenient().when(diagnosticServiceMock(hostname, port).getLogicalServerState()).thenReturn(states[i]);
    }
  }

  private SetAction createSetCommand(String... configurationInputs) {
    SetAction command = new SetAction();
    inject(command, asList(diagnosticServiceProvider, multiDiagnosticServiceProvider, nomadManager, restartService, stopService, nomadEntityProvider, outputService, jsonFactory, json));
    command.setNodes(List.of(HostPort.create("localhost", 9411)));
    command.setConfigurationInputs(Stream.of(configurationInputs).map(ConfigurationInput::new).collect(toList()));
    return command;
  }
}
