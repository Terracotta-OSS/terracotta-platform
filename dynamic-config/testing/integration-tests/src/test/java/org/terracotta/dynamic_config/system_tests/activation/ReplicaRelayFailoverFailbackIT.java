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
package org.terracotta.dynamic_config.system_tests.activation;

import org.junit.Ignore;
import org.junit.Test;
import org.terracotta.dynamic_config.test_support.ClusterDefinition;
import org.terracotta.dynamic_config.test_support.DynamicConfigIT;

import java.util.function.BiConsumer;
import java.util.function.IntConsumer;
import java.util.stream.IntStream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.terracotta.angela.client.support.hamcrest.AngelaMatchers.containsOutput;
import static org.terracotta.angela.client.support.hamcrest.AngelaMatchers.successful;

@ClusterDefinition(stripes = 2, nodesPerStripe = 5, autoStart = false)
@Ignore("Requires new core version")
public class ReplicaRelayFailoverFailbackIT extends DynamicConfigIT {
  private static final Cluster PRIMARY = new Cluster("primary-cluster", 1, 3);
  private static final Cluster DR = new Cluster("dr-cluster", 4, 5);

  private static final int STRIPE_1 = 1;
  private static final int STRIPE_2 = 2;

  // Initial roles of the nodes of the PRIMARY cluster
  private static final int PRIMARY_ACTIVE = 1;
  private static final int PRIMARY_PASSIVE = 2;
  private static final int PRIMARY_RELAY = 3;

  // Initial roles of the nodes of the DR cluster
  private static final int DR_REPLICA = 4;
  private static final int DR_PEER = 5;

  // The relay needs a replica port when it is configured, but the DR cluster is not up yet.
  // This placeholder is replaced by the real replica port once the DR cluster is activated.
  private static final int PLACEHOLDER_REPLICA_PORT = 1234;

  @Test
  public void test_failover_to_dr_cluster_and_failback_to_primary_cluster() throws Exception {
    startAndFormPrimaryCluster();
    configureRelaysAndActivatePrimaryCluster();
    activateDrClusterAndLinkToPrimaryRelays();
    failoverToDrCluster();

    // failback
    configureRelaysInDrCluster();
    convertPrimaryClusterToReplica();
    failbackToPrimaryCluster();
  }

  /**
   * State after: PRIMARY nodes 1,2,3 are started and form a 2-stripe cluster. Not activated yet.
   */
  private void startAndFormPrimaryCluster() {
    forEachNode(PRIMARY, this::startNode);

    forEachStripe(stripeId -> {
      assertThat(configTool("attach", "-to-stripe", address(stripeId, PRIMARY_ACTIVE), "-node", address(stripeId, PRIMARY_PASSIVE)), is(successful()));
      assertThat(configTool("attach", "-to-stripe", address(stripeId, PRIMARY_ACTIVE), "-node", address(stripeId, PRIMARY_RELAY)), is(successful()));
    });
    assertThat(configTool("attach", "-to-cluster", address(STRIPE_1, PRIMARY_ACTIVE), "-stripe", address(STRIPE_2, PRIMARY_ACTIVE)), is(successful()));
  }

  /**
   * State after: PRIMARY is active. In each stripe: 1=active, 2=passive, 3=passive relay (not linked to a replica yet)
   */
  private void configureRelaysAndActivatePrimaryCluster() {
    // set the relay node of each stripe as relay
    assertThat(configTool("set", "-connect-to", address(STRIPE_1, PRIMARY_ACTIVE),
      "-setting", getNodeName(STRIPE_1, PRIMARY_RELAY) + ":relay=true", "-setting", getNodeName(STRIPE_1, PRIMARY_RELAY) + ":replica-hostname=localhost", "-setting", getNodeName(STRIPE_1, PRIMARY_RELAY) + ":replica-port=" + PLACEHOLDER_REPLICA_PORT,
      "-setting", getNodeName(STRIPE_2, PRIMARY_RELAY) + ":relay=true", "-setting", getNodeName(STRIPE_2, PRIMARY_RELAY) + ":replica-hostname=localhost", "-setting", getNodeName(STRIPE_2, PRIMARY_RELAY) + ":replica-port=" + PLACEHOLDER_REPLICA_PORT), is(successful()));

    // activate the primary cluster
    assertThat(configTool("activate", "-s", address(STRIPE_1, PRIMARY_ACTIVE), "-n", PRIMARY.name), is(successful()));

    // wait for cluster to be active
    waitForActive(STRIPE_1);
    waitForActive(STRIPE_2);
    waitForNPassives(STRIPE_1, 1);
    waitForNPassives(STRIPE_2, 1);
    waitForPassiveRelay(STRIPE_1, PRIMARY_RELAY);
    waitForPassiveRelay(STRIPE_2, PRIMARY_RELAY);

    assertThat(getUpcomingCluster("localhost", getNodePort(STRIPE_1, PRIMARY_ACTIVE)).getNodeCount(), is(equalTo(6)));
  }

  /**
   * State after: DR is active as a replica of PRIMARY. In each stripe: DR_REPLICA=passive replica
   * (receives data from the PRIMARY relay), DR_PEER=diagnostic peer
   */
  private void activateDrClusterAndLinkToPrimaryRelays() {
    // start the replica node (pointing to the primary relay) and the diagnostic peer of each stripe
    forEachStripe(stripeId -> {
      int relayPort = getNode(stripeId, PRIMARY_RELAY).getTsaPort();
      int relayGroupPort = getNode(stripeId, PRIMARY_RELAY).getTsaGroupPort();
      startNode(stripeId, DR_REPLICA, getNewOptions(getNode(stripeId, DR_REPLICA),
        "-replica", "true", "-relay-hostname", "localhost", "-relay-port", String.valueOf(relayPort), "-relay-group-port", String.valueOf(relayGroupPort)));
      startNode(stripeId, DR_PEER);
    });

    forEachStripe(stripeId ->
      assertThat(configTool("attach", "-to-stripe", address(stripeId, DR_REPLICA), "-node", address(stripeId, DR_PEER)), is(successful())));
    assertThat(configTool("attach", "-to-cluster", address(STRIPE_1, DR_REPLICA), "-stripe", address(STRIPE_2, DR_REPLICA)), is(successful()));

    // activate DR cluster
    assertThat(configTool("activate", "-s", address(STRIPE_1, DR_REPLICA), "-n", DR.name), is(successful()));

    waitForPassiveReplicaStart(STRIPE_1, DR_REPLICA);
    waitForPassiveReplicaStart(STRIPE_2, DR_REPLICA);
    waitForDiagnostic(STRIPE_1, DR_PEER);
    waitForDiagnostic(STRIPE_2, DR_PEER);

    // replica node ports
    int replica1Port = getNode(STRIPE_1, DR_REPLICA).getTsaPort();
    int replica2Port = getNode(STRIPE_2, DR_REPLICA).getTsaPort();

    // replace the placeholder replica port of the primary relay nodes with the real one, to establish the link
    assertThat(configTool("set", "-connect-to", address(STRIPE_1, PRIMARY_ACTIVE),
      "-setting", getNodeName(STRIPE_1, PRIMARY_RELAY) + ":replica-port=" + replica1Port, "-setting", getNodeName(STRIPE_2, PRIMARY_RELAY) + ":replica-port=" + replica2Port), is(successful()));

    waitForRelayChangeToSync(STRIPE_1, PRIMARY_RELAY);
    waitForRelayChangeToSync(STRIPE_2, PRIMARY_RELAY);
    waitForPassiveRelay(STRIPE_1, PRIMARY_RELAY);
    waitForPassiveRelay(STRIPE_2, PRIMARY_RELAY);

    // link should've been established between relay and replica nodes, replicas transition to PASSIVE-REPLICA
    waitUntilServerLogs(getNode(STRIPE_1, DR_REPLICA), "joined the cluster");
    waitUntilServerLogs(getNode(STRIPE_2, DR_REPLICA), "joined the cluster");
    waitForPassiveReplica(STRIPE_1, DR_REPLICA);
    waitForPassiveReplica(STRIPE_2, DR_REPLICA);
  }

  /**
   * State after: PRIMARY is stopped. DR is the live cluster. In each stripe: DR_REPLICA=active, DR_PEER=passive.
   */
  private void failoverToDrCluster() {
    // simulate a disaster: stop all the nodes of the primary cluster
    stopCluster(PRIMARY);

    // promote the DR cluster
    assertThat(configTool("replica-failover", "-connect-to", address(STRIPE_1, DR_REPLICA)), is(successful()));

    // replica flag is unset
    waitUntil(() -> configTool("log", "-s", address(STRIPE_1, DR_REPLICA)), allOf(is(successful()), containsOutput("unset replica")));
    waitUntil(() -> configTool("log", "-s", address(STRIPE_2, DR_REPLICA)), allOf(is(successful()), containsOutput("unset replica")));

    // replicas should transition to active state, and diagnostic peer nodes transition to passive state
    waitForActive(STRIPE_1, DR_REPLICA);
    waitForActive(STRIPE_2, DR_REPLICA);
    waitForPassive(STRIPE_1, DR_PEER);
    waitForPassive(STRIPE_2, DR_PEER);
  }
  /**
   * State after: DR is active and has its own relay. In each stripe: DR_REPLICA=active, DR_PEER=passive relay.
   * The relay points to PRIMARY_ACTIVE (the node of the primary cluster that will become the replica).
   */
  private void configureRelaysInDrCluster() {
    // in DR cluster, DR_PEER becomes the relay pointing to PRIMARY_ACTIVE as the new replica
    int newReplica = PRIMARY_ACTIVE;
    int drRelay = DR_PEER;

    int replica1Port = getNode(STRIPE_1, newReplica).getTsaPort();
    int replica2Port = getNode(STRIPE_2, newReplica).getTsaPort();

    // auto-restart for server to automatically transition to relay mode (as relay setting requires a restart)
    assertThat(configTool("set", "-connect-to", address(STRIPE_1, DR_REPLICA), "-auto-restart",
      "-setting", getNodeName(STRIPE_1, drRelay) + ":relay=true", "-setting", getNodeName(STRIPE_1, drRelay) + ":replica-hostname=localhost", "-setting", getNodeName(STRIPE_1, drRelay) + ":replica-port=" + replica1Port,
      "-setting", getNodeName(STRIPE_2, drRelay) + ":relay=true", "-setting", getNodeName(STRIPE_2, drRelay) + ":replica-hostname=localhost", "-setting", getNodeName(STRIPE_2, drRelay) + ":replica-port=" + replica2Port), is(successful()));

    waitForPassiveRelay(STRIPE_1, drRelay);
    waitForPassiveRelay(STRIPE_2, drRelay);
    waitForActive(STRIPE_1, DR_REPLICA);
    waitForActive(STRIPE_2, DR_REPLICA);
  }

  /**
   * State after: DR is active and PRIMARY is back as its replica. In each stripe:
   * PRIMARY_ACTIVE=passive replica (receives data from the DR relay), PRIMARY_PASSIVE and PRIMARY_RELAY=diagnostic peers
   */
  private void convertPrimaryClusterToReplica() {
    // the node that becomes the replica of the primary cluster is its former active
    int newReplica = PRIMARY_ACTIVE;
    // the DR relay nodes are the nodes the new replica will pull from
    int drRelay = DR_PEER;

    // restart the stopped primary cluster nodes. They still run with their previous roles
    forEachNode(PRIMARY, this::startNode);

    waitForActive(STRIPE_1);
    waitForActive(STRIPE_2);
    waitForNPassives(STRIPE_1, 1);
    waitForNPassives(STRIPE_2, 1);
    waitForPassiveRelay(STRIPE_1, PRIMARY_RELAY);
    waitForPassiveRelay(STRIPE_2, PRIMARY_RELAY);

    // 1. First disable relay on the primary relay nodes (required before setting replica)
    assertThat(configTool("unset", "-connect-to", address(STRIPE_1, PRIMARY_ACTIVE),
      "-setting", getNodeName(STRIPE_1, PRIMARY_RELAY) + ":relay", "-setting", getNodeName(STRIPE_2, PRIMARY_RELAY) + ":relay"), is(successful()));

    waitForNPassives(STRIPE_1, 2);
    waitForNPassives(STRIPE_2, 2);

    // Relay ports on the DR cluster relay nodes
    int drRelay1Port = getNode(STRIPE_1, drRelay).getTsaPort();
    int drRelay1GroupPort = getNode(STRIPE_1, drRelay).getTsaGroupPort();
    int drRelay2Port = getNode(STRIPE_2, drRelay).getTsaPort();
    int drRelay2GroupPort = getNode(STRIPE_2, drRelay).getTsaGroupPort();

    // 2. Set the new replica node of each stripe, pointing to the DR relay of the same stripe
    String replica1 = getNodeName(STRIPE_1, newReplica);
    String replica2 = getNodeName(STRIPE_2, newReplica);
    assertThat(configTool("set", "-connect-to", address(STRIPE_1, PRIMARY_ACTIVE),
      "-setting", replica1 + ":replica=true", "-setting", replica1 + ":relay-hostname=localhost",
      "-setting", replica1 + ":relay-port=" + drRelay1Port, "-setting", replica1 + ":relay-group-port=" + drRelay1GroupPort,
      "-setting", replica2 + ":replica=true", "-setting", replica2 + ":relay-hostname=localhost",
      "-setting", replica2 + ":relay-port=" + drRelay2Port, "-setting", replica2 + ":relay-group-port=" + drRelay2GroupPort), is(successful()));

    // Automatic restart turns the new replica into a replica and its peers into diagnostic peers
    // link established
    waitForPassiveReplica(STRIPE_1, newReplica);
    waitForPassiveReplica(STRIPE_2, newReplica);
    waitForDiagnostic(STRIPE_1, PRIMARY_PASSIVE);
    waitForDiagnostic(STRIPE_1, PRIMARY_RELAY);
    waitForDiagnostic(STRIPE_2, PRIMARY_PASSIVE);
    waitForDiagnostic(STRIPE_2, PRIMARY_RELAY);
  }

  /**
   * State after: DR is stopped. PRIMARY is the live cluster again. In each stripe: PRIMARY_ACTIVE=active,
   * PRIMARY_PASSIVE and PRIMARY_RELAY=passive
   */
  private void failbackToPrimaryCluster() {
    // simulate a disaster in the DR cluster
    stopCluster(DR);

    // Failover back to primary cluster: it is the same replica-failover command, run on the cluster that holds the replica
    assertThat(configTool("replica-failover", "-connect-to", address(STRIPE_1, PRIMARY_ACTIVE)), is(successful()));

    waitUntil(() -> configTool("log", "-s", address(STRIPE_1, PRIMARY_ACTIVE)), allOf(is(successful()), containsOutput("unset replica")));
    waitUntil(() -> configTool("log", "-s", address(STRIPE_2, PRIMARY_ACTIVE)), allOf(is(successful()), containsOutput("unset replica")));

    waitForActive(STRIPE_1, PRIMARY_ACTIVE);
    waitForActive(STRIPE_2, PRIMARY_ACTIVE);
    waitForNPassives(STRIPE_1, 2);
    waitForNPassives(STRIPE_2, 2);
  }

  private void waitForRelayChangeToSync(int stripeId, int nodeId) {
    waitUntilServerLogs(getNode(stripeId, nodeId), "No configuration change left to sync");
  }

  private void stopCluster(Cluster cluster) {
    forEachNode(cluster, (stripeId, nodeId) -> {
      stopNode(stripeId, nodeId);
      waitForStopped(stripeId, nodeId);
    });
  }

  private static void forEachNode(Cluster cluster, BiConsumer<Integer, Integer> action) {
    forEachStripe(stripeId -> cluster.nodeIds().forEach(nodeId -> action.accept(stripeId, nodeId)));
  }

  private static void forEachStripe(IntConsumer action) {
    IntStream.rangeClosed(STRIPE_1, STRIPE_2).forEach(action);
  }

  private String address(int stripeId, int nodeId) {
    return "localhost:" + getNodePort(stripeId, nodeId);
  }

  private static final class Cluster {
    final String name;
    final int firstNodeId;
    final int lastNodeId;

    Cluster(String name, int firstNodeId, int lastNodeId) {
      this.name = name;
      this.firstNodeId = firstNodeId;
      this.lastNodeId = lastNodeId;
    }

    IntStream nodeIds() {
      return IntStream.rangeClosed(firstNodeId, lastNodeId);
    }
  }
}
