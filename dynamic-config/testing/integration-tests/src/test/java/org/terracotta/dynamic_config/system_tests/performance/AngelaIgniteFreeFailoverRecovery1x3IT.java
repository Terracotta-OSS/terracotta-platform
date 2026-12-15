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
package org.terracotta.dynamic_config.system_tests.performance;

import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;
import org.terracotta.angela.client.config.ConfigurationContext;
import org.terracotta.angela.client.support.junit.AngelaOrchestratorRule;
import org.terracotta.angela.client.support.junit.AngelaRule;
import org.terracotta.angela.common.tcconfig.TerracottaServer;
import org.terracotta.angela.common.topology.Topology;
import org.terracotta.dynamic_config.cli.config_tool.ConfigTool;

import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.List;

import static org.terracotta.angela.client.config.custom.CustomConfigurationContext.customConfigurationContext;
import static org.terracotta.angela.common.AngelaProperties.DISTRIBUTION;
import static org.terracotta.angela.common.distribution.Distribution.distribution;
import static org.terracotta.angela.common.dynamic_cluster.Stripe.stripe;
import static org.terracotta.angela.common.provider.DynamicConfigManager.dynamicCluster;
import static org.terracotta.angela.common.tcconfig.TerracottaServer.server;
import static org.terracotta.angela.common.topology.LicenseType.TERRACOTTA_OS;
import static org.terracotta.angela.common.topology.PackageType.KIT;
import static org.terracotta.angela.common.topology.Version.version;

public class AngelaIgniteFreeFailoverRecovery1x3IT {

  private static final String CLUSTER_NAME = "tc-cluster";

  @ClassRule
  public static final AngelaOrchestratorRule ANGELA_ORCHESTRATOR_RULE = new AngelaOrchestratorRule().igniteFree();

  @Rule
  public final AngelaRule angela = new AngelaRule(ANGELA_ORCHESTRATOR_RULE::getAngelaOrchestrator, createConfigurationContext(), false, false);

  @Test
  public void failoverAndRecoveryOneStripeThreeServers() throws Exception {
    angela.startNode(1, 1);
    angela.startNode(1, 2);
    angela.startNode(1, 3);
    int port1 = angela.getNodePort(1, 1);
    int port2 = angela.getNodePort(1, 2);
    int port3 = angela.getNodePort(1, 3);
    new ConfigTool().run(
        "-connect-timeout", "30s",
        "attach",
        "-to-stripe", "localhost:" + port1,
        "-node", "localhost:" + port2,
        "-restart-wait-time", "120s");
    new ConfigTool().run(
        "-connect-timeout", "30s",
        "attach",
        "-to-stripe", "localhost:" + port1,
        "-node", "localhost:" + port3,
        "-restart-wait-time", "120s");
    new ConfigTool().run(
        "-connect-timeout", "30s",
        "activate",
        "-connect-to", "localhost:" + port1,
        "-cluster-name", CLUSTER_NAME,
        "-restart-wait-time", "120s");

    // wait for the cluster to settle before timing
    int activeId = angela.waitForActive(1);
    int[] passiveIds = angela.waitForNPassives(1, 2);
    int passiveId1 = passiveIds[0];
    int passiveId2 = passiveIds[1];
    InetSocketAddress activeAddress = angela.getNodeAddress(1, activeId);
    InetSocketAddress passiveAddress1 = angela.getNodeAddress(1, passiveId1);
    InetSocketAddress passiveAddress2 = angela.getNodeAddress(1, passiveId2);
    DiagnosticsRootStateAssert.waitForState(activeAddress, "ACTIVE-COORDINATOR");
    DiagnosticsRootStateAssert.waitForState(passiveAddress1, "PASSIVE-STANDBY");
    DiagnosticsRootStateAssert.waitForState(passiveAddress2, "PASSIVE-STANDBY");

    // failover: stop the active, wait for either former passive to become active
    List<InetSocketAddress> passiveAddresses = Arrays.asList(passiveAddress1, passiveAddress2);
    long failoverStartNanos = System.nanoTime();
    angela.stopNode(1, activeId);
    InetSocketAddress promotedAddress = DiagnosticsRootStateAssert.waitForAnyState(passiveAddresses, "ACTIVE-COORDINATOR");
    long failoverElapsedNanos = System.nanoTime() - failoverStartNanos;

    // the surviving passive must be in standby before recovery starts; this wait is not timed
    InetSocketAddress remainingPassiveAddress = otherAddress(passiveAddresses, promotedAddress);
    DiagnosticsRootStateAssert.waitForState(remainingPassiveAddress, "PASSIVE-STANDBY");

    // recovery: restart the former active, wait for it to become passive
    long recoveryStartNanos = System.nanoTime();
    angela.startNode(1, activeId);
    DiagnosticsRootStateAssert.waitForState(activeAddress, "PASSIVE-STANDBY");
    long recoveryElapsedNanos = System.nanoTime() - recoveryStartNanos;

    System.out.println(
        "FRAMEWORK_PERF framework=angela orchestrator=ignite-free stripes=1 serversPerStripe=3 operation=failover elapsed_ns=" + failoverElapsedNanos);
    System.out.println(
        "FRAMEWORK_PERF framework=angela orchestrator=ignite-free stripes=1 serversPerStripe=3 operation=recovery elapsed_ns=" + recoveryElapsedNanos);
  }

  private static InetSocketAddress otherAddress(List<InetSocketAddress> addresses, InetSocketAddress selectedAddress) {
    int selectedCount = 0;
    InetSocketAddress other = null;
    for (InetSocketAddress address : addresses) {
      if (address.equals(selectedAddress)) {
        selectedCount++;
      } else {
        other = address;
      }
    }
    if (addresses.size() != 2 || selectedCount != 1 || other == null) {
      throw new AssertionError("Expected exactly two addresses containing the selected address once but found addresses "
          + addresses + " and selected address " + selectedAddress);
    }
    return other;
  }

  private static ConfigurationContext createConfigurationContext() {
    TerracottaServer node1 = createNode("node-1-1");
    TerracottaServer node2 = createNode("node-1-2");
    TerracottaServer node3 = createNode("node-1-3");

    return customConfigurationContext()
        .tsa(tsa -> tsa
            .clusterName(CLUSTER_NAME)
            .terracottaCommandLineEnvironment(
                AngelaPerformanceServerEnvironment.serverHeap512())
            .topology(new Topology(
                distribution(version(DISTRIBUTION.getValue()), KIT, TERRACOTTA_OS),
                dynamicCluster(stripe(node1, node2, node3)))));
  }

  private static TerracottaServer createNode(String name) {
    return server(name, "localhost")
        .configRepo("config")
        .logs("logs")
        .dataDir("main:data-dir")
        .offheap("main:512MB,foo:1GB")
        .metaData("metadata")
        .failoverPriority("availability")
        .clientReconnectWindow("10s")
        .clusterName(CLUSTER_NAME);
  }
}
