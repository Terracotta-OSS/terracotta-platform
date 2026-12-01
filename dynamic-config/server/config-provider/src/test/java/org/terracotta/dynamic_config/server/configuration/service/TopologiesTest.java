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
package org.terracotta.dynamic_config.server.configuration.service;

import org.junit.Ignore;
import org.junit.Test;
import org.terracotta.dynamic_config.api.model.Cluster;
import org.terracotta.dynamic_config.api.model.NodeContext;
import org.terracotta.dynamic_config.api.model.nomad.SettingNomadChange;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.terracotta.dynamic_config.api.model.Setting.REPLICA;
import static org.terracotta.dynamic_config.api.model.Testing.N_UIDS;
import static org.terracotta.dynamic_config.api.model.Testing.S_UIDS;
import static org.terracotta.dynamic_config.api.model.Testing.newTestCluster;
import static org.terracotta.dynamic_config.api.model.Testing.newTestNode;
import static org.terracotta.dynamic_config.api.model.Testing.newTestStripe;
import static org.terracotta.dynamic_config.api.model.nomad.Applicability.node;
import static org.terracotta.dynamic_config.api.model.nomad.SettingNomadChange.set;
import static org.terracotta.dynamic_config.api.model.nomad.SettingNomadChange.unset;

public class TopologiesTest {

  private static Cluster getCluster() {
    return newTestCluster("cluster1",
      newTestStripe("stripe-1", S_UIDS[1])
        .addNode(newTestNode("node1", "localhost", 9410, N_UIDS[1]))
        .addNode(newTestNode("node2", "localhost", 9411, N_UIDS[2])),
      newTestStripe("stripe-2", S_UIDS[2])
        .addNode(newTestNode("node3", "localhost", 9412, N_UIDS[3]))
        .addNode(newTestNode("node4", "localhost", 9413, N_UIDS[4])));
  }

  private static Cluster getClusterWithReplicas() {
    Cluster cluster = getCluster();
    cluster.getNode(N_UIDS[1]).get().setReplica(true);
    cluster.getNode(N_UIDS[3]).get().setReplica(true);
    return cluster;
  }

  /**
   * @return the indexes (1 to 4) of the nodes that need a restart
   */
  private static Set<Integer> nodesRequiringRestart(Cluster cluster, List<SettingNomadChange> changes) {
    Set<Integer> restart = new TreeSet<>();
    for (int i = 1; i <= 4; i++) {
      Topologies topologies = new Topologies(new NodeContext(cluster, N_UIDS[i]));
      assertTrue(topologies.areSame());
      topologies.update(changes);
      if (!topologies.areSame()) {
        restart.add(i);
      }
    }
    return restart;
  }

  @Test
  public void test_unset_replica_restarts_only_the_stripe_peers_of_the_replicas() {
    // what replica-failover sends: an unset for each replica node
    List<SettingNomadChange> failover = List.of(
      unset(node(N_UIDS[1]), REPLICA),
      unset(node(N_UIDS[3]), REPLICA));

    // node1 and node3 become active at runtime, node2 and node4 must restart to leave diagnostic mode
    assertEquals(Set.of(2, 4), nodesRequiringRestart(getClusterWithReplicas(), failover));
  }

  @Test
  @Ignore("enable after allowing set for replicated cluster")
  public void test_set_replica_restarts_all_the_nodes() {
    List<SettingNomadChange> changes = List.of(
      set(node(N_UIDS[1]), REPLICA, "true"),
      set(node(N_UIDS[3]), REPLICA, "true"));

    // node1 and node3 must restart to start as replicas, node2 and node4 must restart to start in diagnostic mode
    assertEquals(Set.of(1, 2, 3, 4), nodesRequiringRestart(getCluster(), changes));
  }
}
