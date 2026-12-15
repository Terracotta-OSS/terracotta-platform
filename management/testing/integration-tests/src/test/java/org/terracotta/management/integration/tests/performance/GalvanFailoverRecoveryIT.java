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
package org.terracotta.management.integration.tests.performance;

import org.junit.Test;
import org.terracotta.testing.config.ConfigRepoStartupBuilder;
import org.terracotta.testing.config.ServerInfo;
import org.terracotta.testing.rules.BasicExternalCluster;

import java.net.InetSocketAddress;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static java.util.stream.Collectors.toList;
import static org.terracotta.testing.rules.BasicExternalClusterBuilder.newCluster;

/**
 * Measures Galvan's one-stripe, two-server failover and recovery path using
 * configuration aligned with the Angela comparison tests.
 * Failover ends when the former passive reports ACTIVE-COORDINATOR. Recovery
 * ends when the former active reports PASSIVE-STANDBY. Cluster startup and
 * teardown are excluded from both measurements.
 */
public class GalvanFailoverRecoveryIT {

  private static final String NAME = "GalvanFailoverRecoveryIT";
  // Match the off-heap resources configured by Angela comparison tests
  private static final String RESOURCE_CONFIG =
      "<config xmlns:ohr='http://www.terracotta.org/config/offheap-resource'>"
          + "<ohr:offheap-resources>"
          + "<ohr:resource name=\"main\" unit=\"MB\">512</ohr:resource>"
          + "<ohr:resource name=\"foo\" unit=\"GB\">1</ohr:resource>"
          + "</ohr:offheap-resources>"
          + "</config>\n";

  @Test
  public void failoverAndRecoveryOneStripeTwoServers() throws Exception {
    BasicExternalCluster cluster = (BasicExternalCluster) newCluster(2)
        // Run the servers in separate JVMs, matching the Angela server process model
        .inline(false)
        .withServerHeap(512)
        .withClientReconnectWindowTime(10)
        .withServiceFragment(RESOURCE_CONFIG)
        .startupBuilder(ConfigRepoStartupBuilder::new)
        .in(Paths.get("build", "galvan", "tests", NAME))
        .build();

    try {
      CompletableFuture<Void> failure = cluster.manualStart(NAME).toCompletableFuture();
      if (failure.isCompletedExceptionally()) {
        failure.join();
      }

      // Wait for an active and a passive in standby before timing
      cluster.getClusterControl().waitForActive();
      cluster.getClusterControl().waitForRunningPassivesInStandby();

      // ServerInfo carries no role, so identify the roles with root Diagnostics
      List<InetSocketAddress> addresses = cluster.getClusterInfo().getServersInfo()
          .stream()
          .map(ServerInfo::getAddress)
          .collect(toList());
      InetSocketAddress activeAddress = findAddressInState(addresses, "ACTIVE-COORDINATOR");
      InetSocketAddress passiveAddress = findAddressInState(addresses, "PASSIVE-STANDBY");

      // failover: terminate the active and wait for the former passive to take over
      long failoverStartNanos = System.nanoTime();
      cluster.getClusterControl().terminateActive();
      DiagnosticsRootStateAssert.waitForState(passiveAddress, "ACTIVE-COORDINATOR");
      long failoverElapsedNanos = System.nanoTime() - failoverStartNanos;

      // recovery: restart the former active and wait for it to rejoin as passive
      long recoveryStartNanos = System.nanoTime();
      cluster.getClusterControl().startOneServer();
      DiagnosticsRootStateAssert.waitForState(activeAddress, "PASSIVE-STANDBY");
      long recoveryElapsedNanos = System.nanoTime() - recoveryStartNanos;

      System.out.println(
          "FRAMEWORK_PERF framework=galvan stripes=1 serversPerStripe=2 operation=failover elapsed_ns=" + failoverElapsedNanos);
      System.out.println(
          "FRAMEWORK_PERF framework=galvan stripes=1 serversPerStripe=2 operation=recovery elapsed_ns=" + recoveryElapsedNanos);
    } finally {
      cluster.manualStop();
    }
  }

  private static InetSocketAddress findAddressInState(List<InetSocketAddress> addresses, String expectedState) throws Exception {
    for (InetSocketAddress address : addresses) {
      if (expectedState.equals(DiagnosticsRootStateAssert.readState(address))) {
        return address;
      }
    }
    throw new AssertionError("No server reports root diagnostics state <" + expectedState + "> among " + addresses);
  }
}
