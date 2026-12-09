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

import java.util.stream.IntStream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.terracotta.angela.client.support.hamcrest.AngelaMatchers.containsOutput;
import static org.terracotta.angela.client.support.hamcrest.AngelaMatchers.successful;

/*
 * Primary cluster (2x3) and DR cluster (2x2)
 */
@ClusterDefinition(stripes = 2, nodesPerStripe = 5, autoStart = false)
@Ignore("Requires new core version")
public class ReplicaRelayFailoverFailbackIT extends DynamicConfigIT {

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

  private void startAndFormPrimaryCluster() {
    // start nodes 3-5 in both stripes as part of primary cluster
    IntStream.rangeClosed(1, 2).forEach(stripeId ->
      IntStream.rangeClosed(3, 5).forEach(nodeId ->
        startNode(stripeId, nodeId)
      )
    );

    assertThat(configTool("attach", "-to-stripe", "localhost:" + getNodePort(1, 3), "-node", "localhost:" + getNodePort(1, 4)), is(successful()));
    assertThat(configTool("attach", "-to-stripe", "localhost:" + getNodePort(1, 3), "-node", "localhost:" + getNodePort(1, 5)), is(successful()));
    assertThat(configTool("attach", "-to-stripe", "localhost:" + getNodePort(2, 3), "-node", "localhost:" + getNodePort(2, 4)), is(successful()));
    assertThat(configTool("attach", "-to-stripe", "localhost:" + getNodePort(2, 3), "-node", "localhost:" + getNodePort(2, 5)), is(successful()));
    assertThat(configTool("attach", "-to-cluster", "localhost:" + getNodePort(1, 3), "-stripe", "localhost:" + getNodePort(2, 3)), is(successful()));
  }

  private void configureRelaysAndActivatePrimaryCluster() {
    // set node 5 in each stripe as relay nodes
    assertThat(configTool("set", "-connect-to", "localhost:" + getNodePort(1, 3),
      "-setting", "node-1-5:relay=true", "-setting", "node-1-5:replica-hostname=localhost", "-setting", "node-1-5:replica-port=1234",
      "-setting", "node-2-5:relay=true", "-setting", "node-2-5:replica-hostname=localhost", "-setting", "node-2-5:replica-port=1234"), is(successful()));

    // activate the primary cluster
    assertThat(configTool("activate", "-s", "localhost:" + getNodePort(1, 3), "-n", "primary-cluster"), is(successful()));

    // wait for cluster to be active
    waitForActive(1);
    waitForActive(2);
    waitForNPassives(1, 1);
    waitForNPassives(2, 1);
    waitForPassiveRelay(1, 5);
    waitForPassiveRelay(2, 5);

    assertThat(getUpcomingCluster("localhost", getNodePort(1, 3)).getNodeCount(), is(equalTo(6)));
  }

  private void activateDrClusterAndLinkToPrimaryRelays() {
    // relay ports from primary cluster node 5
    int relay1Port = getNode(1, 5).getTsaPort();
    int relay1GroupPort = getNode(1, 5).getTsaGroupPort();
    int relay2Port = getNode(2, 5).getTsaPort();
    int relay2GroupPort = getNode(2, 5).getTsaGroupPort();

    // start replica nodes (1,1) and (2,1)
    startNode(1, 1, getNewOptions(getNode(1, 1),
      "-replica", "true", "-relay-hostname", "localhost", "-relay-port", relay1Port + "", "-relay-group-port", relay1GroupPort + ""));
    startNode(2, 1, getNewOptions(getNode(2, 1),
      "-replica", "true", "-relay-hostname", "localhost", "-relay-port", relay2Port + "", "-relay-group-port", relay2GroupPort + ""));

    // start node 2 in both stripes as extra nodes for DR cluster
    startNode(1, 2);
    startNode(2, 2);

    assertThat(configTool("attach", "-to-stripe", "localhost:" + getNodePort(1, 1), "-node", "localhost:" + getNodePort(1, 2)), is(successful()));
    assertThat(configTool("attach", "-to-stripe", "localhost:" + getNodePort(2, 1), "-node", "localhost:" + getNodePort(2, 2)), is(successful()));
    assertThat(configTool("attach", "-to-cluster", "localhost:" + getNodePort(1, 1), "-stripe", "localhost:" + getNodePort(2, 1)), is(successful()));

    // activate DR cluster
    assertThat(configTool("activate", "-s", "localhost:" + getNodePort(1, 1), "-n", "dr-cluster"), is(successful()));

    waitForPassiveReplicaStart(1, 1);
    waitForPassiveReplicaStart(2, 1);
    waitForDiagnostic(1, 2);
    waitForDiagnostic(2, 2);

    // replica node ports
    int replica1Port = getNode(1, 1).getTsaPort();
    int replica2Port = getNode(2, 1).getTsaPort();

    // set replica port in primary relay nodes to establish link
    assertThat(configTool("set", "-connect-to", "localhost:" + getNodePort(1, 3),
      "-setting", "node-1-5:replica-port=" + replica1Port, "-setting", "node-2-5:replica-port=" + replica2Port), is(successful()));

    waitForRelayChangeToSync(1, 5);
    waitForRelayChangeToSync(2, 5);
    waitForPassiveRelay(1, 5);
    waitForPassiveRelay(2, 5);

    // link should've been established between relay and replica nodes, replicas transition to PASSIVE-REPLICA
    waitUntilServerLogs(getNode(1, 1), "joined the cluster");
    waitUntilServerLogs(getNode(2, 1), "joined the cluster");
    waitForPassiveReplica(1, 1);
    waitForPassiveReplica(2, 1);
  }

  private void failoverToDrCluster() {
    // Stop all primary cluster nodes (nodes 3-5 in both stripes)
    IntStream.rangeClosed(1, 2).forEach(stripeId ->
      IntStream.rangeClosed(3, 5).forEach(nodeId -> {
        stopNode(stripeId, nodeId);
        waitForStopped(stripeId, nodeId);
      })
    );

    // activate DR cluster via failover
    assertThat(configTool("replica-failover", "-connect-to", "localhost:" + getNodePort(1, 1)), is(successful()));

    // replica flag is unset
    waitUntil(() -> configTool("log", "-s", "localhost:" + getNodePort(1, 1)), allOf(is(successful()), containsOutput("unset replica")));
    waitUntil(() -> configTool("log", "-s", "localhost:" + getNodePort(2, 1)), allOf(is(successful()), containsOutput("unset replica")));

    // replicas should transition to active state, and diagnostic peer nodes transition to passive state
    waitForActive(1, 1);
    waitForActive(2, 1);
    waitForPassive(1, 2);
    waitForPassive(2, 2);
  }

  private void configureRelaysInDrCluster() {
    // In DR cluster, convert node 2 in each stripe to relay, pointing to the primary cluster's node 3 as the replica
    int replica1Port = getNode(1, 3).getTsaPort();
    int replica2Port = getNode(2, 3).getTsaPort();

    assertThat(configTool("set", "-connect-to", "localhost:" + getNodePort(1, 1), "-auto-restart",
      "-setting", "node-1-2:relay=true", "-setting", "node-1-2:replica-hostname=localhost", "-setting", "node-1-2:replica-port=" + replica1Port,
      "-setting", "node-2-2:relay=true", "-setting", "node-2-2:replica-hostname=localhost", "-setting", "node-2-2:replica-port=" + replica2Port), is(successful()));

    waitForPassiveRelay(1, 2);
    waitForPassiveRelay(2, 2);
    waitForActive(1, 1);
    waitForActive(2, 1);
  }

  private void convertPrimaryClusterToReplica() {
    // Restart stopped primary cluster nodes
    IntStream.rangeClosed(1, 2).forEach(stripeId ->
      IntStream.rangeClosed(3, 5).forEach(nodeId -> {
        startNode(stripeId, nodeId);
      })
    );

    waitForActive(1);
    waitForActive(2);
    waitForNPassives(1, 1);
    waitForNPassives(2, 1);
    waitForPassiveRelay(1, 5);
    waitForPassiveRelay(2, 5);

    // 1. First disable relay on primary nodes 5 (required before setting replica)
    assertThat(configTool("unset", "-connect-to", "localhost:" + getNodePort(1, 3),
      "-setting", "node-1-5:relay", "-setting", "node-2-5:relay"), is(successful()));

    waitForNPassives(1, 2);
    waitForNPassives(2, 2);

    // Relay ports on DR cluster node 2
    int drRelay1Port = getNode(1, 2).getTsaPort();
    int drRelay1GroupPort = getNode(1, 2).getTsaGroupPort();
    int drRelay2Port = getNode(2, 2).getTsaPort();
    int drRelay2GroupPort = getNode(2, 2).getTsaGroupPort();

    // 2. Set node 3 in each stripe as replica pointing to DR relay
    assertThat(configTool("set", "-connect-to", "localhost:" + getNodePort(1, 3),
      "-setting", "node-1-3:replica=true", "-setting", "node-1-3:relay-hostname=localhost",
      "-setting", "node-1-3:relay-port=" + drRelay1Port, "-setting", "node-1-3:relay-group-port=" + drRelay1GroupPort,
      "-setting", "node-2-3:replica=true", "-setting", "node-2-3:relay-hostname=localhost",
      "-setting", "node-2-3:relay-port=" + drRelay2Port, "-setting", "node-2-3:relay-group-port=" + drRelay2GroupPort), is(successful()));

    // Automatic restart turns node 3 into replica and peer nodes 4 and 5 into diagnostic
    // link established
    waitForPassiveReplica(1, 3);
    waitForPassiveReplica(2, 3);
    waitForDiagnostic(1, 4);
    waitForDiagnostic(1, 5);
    waitForDiagnostic(2, 4);
    waitForDiagnostic(2, 5);
  }

  private void failbackToPrimaryCluster() {
    // Stop all DR cluster nodes (1-2 in both stripes)
    IntStream.rangeClosed(1, 2).forEach(stripeId ->
      IntStream.rangeClosed(1, 2).forEach(nodeId -> {
        stopNode(stripeId, nodeId);
        waitForStopped(stripeId, nodeId);
      })
    );

    // Failover back to primary cluster
    assertThat(configTool("replica-failover", "-connect-to", "localhost:" + getNodePort(1, 3)), is(successful()));

    waitUntil(() -> configTool("log", "-s", "localhost:" + getNodePort(1, 3)), allOf(is(successful()), containsOutput("unset replica")));
    waitUntil(() -> configTool("log", "-s", "localhost:" + getNodePort(2, 3)), allOf(is(successful()), containsOutput("unset replica")));

    waitForActive(1, 3);
    waitForActive(2, 3);
    waitForNPassives(1, 2);
    waitForNPassives(2, 2);
  }

  private void waitForRelayChangeToSync(int stripeId, int nodeId) {
    waitUntilServerLogs(getNode(stripeId, nodeId), "No configuration change left to sync");
  }
}
