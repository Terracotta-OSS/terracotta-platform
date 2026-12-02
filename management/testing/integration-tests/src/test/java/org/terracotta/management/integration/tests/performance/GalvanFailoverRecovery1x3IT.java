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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static java.util.stream.Collectors.toList;
import static org.terracotta.testing.rules.BasicExternalClusterBuilder.newCluster;

/**
 * Measures Galvan's one-stripe, three-server failover and recovery path using
 * configuration aligned with the Angela comparison tests.
 * Failover ends when either former passive reports ACTIVE-COORDINATOR. Recovery
 * ends when the former active reports PASSIVE-STANDBY. Cluster startup,
 * role discovery and teardown are excluded from both measurements.
 */
public class GalvanFailoverRecovery1x3IT {

  private static final String NAME = "GalvanFailoverRecovery1x3IT";
  // Match the off-heap resources configured by Angela comparison tests
  private static final String RESOURCE_CONFIG =
      "<config xmlns:ohr='http://www.terracotta.org/config/offheap-resource'>"
          + "<ohr:offheap-resources>"
          + "<ohr:resource name=\"main\" unit=\"MB\">512</ohr:resource>"
          + "<ohr:resource name=\"foo\" unit=\"GB\">1</ohr:resource>"
          + "</ohr:offheap-resources>"
          + "</config>\n";

  @Test
  public void failoverAndRecoveryOneStripeThreeServers() throws Exception {
    BasicExternalCluster cluster = (BasicExternalCluster) newCluster(3)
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

      // Wait for an active and both passives in standby before timing
      cluster.getClusterControl().waitForActive();
      cluster.getClusterControl().waitForRunningPassivesInStandby();

      // ServerInfo carries no role, so identify the roles with root Diagnostics
      List<InetSocketAddress> addresses = cluster.getClusterInfo().getServersInfo()
          .stream()
          .map(ServerInfo::getAddress)
          .collect(toList());
      if (addresses.size() != 3 || new HashSet<>(addresses).size() != 3) {
        throw new AssertionError("Expected three distinct server addresses but found " + addresses);
      }
      InetSocketAddress activeAddress = findOnlyAddressInState(addresses, "ACTIVE-COORDINATOR");
      List<InetSocketAddress> passiveAddresses = findAddressesInState(addresses, "PASSIVE-STANDBY", 2);

      // failover: terminate the active and wait for either former passive to take over
      long failoverStartNanos = System.nanoTime();
      cluster.getClusterControl().terminateActive();
      InetSocketAddress promotedAddress = DiagnosticsRootStateAssert.waitForAnyState(passiveAddresses, "ACTIVE-COORDINATOR");
      long failoverElapsedNanos = System.nanoTime() - failoverStartNanos;

      // the surviving passive must be in standby before recovery starts; this wait is not timed
      InetSocketAddress remainingPassiveAddress = otherAddress(passiveAddresses, promotedAddress);
      DiagnosticsRootStateAssert.waitForState(remainingPassiveAddress, "PASSIVE-STANDBY");

      // recovery: restart the former active and wait for it to rejoin as passive
      long recoveryStartNanos = System.nanoTime();
      cluster.getClusterControl().startOneServer();
      DiagnosticsRootStateAssert.waitForState(activeAddress, "PASSIVE-STANDBY");
      long recoveryElapsedNanos = System.nanoTime() - recoveryStartNanos;

      System.out.println(
          "FRAMEWORK_PERF framework=galvan stripes=1 serversPerStripe=3 operation=failover elapsed_ns=" + failoverElapsedNanos);
      System.out.println(
          "FRAMEWORK_PERF framework=galvan stripes=1 serversPerStripe=3 operation=recovery elapsed_ns=" + recoveryElapsedNanos);
    } finally {
      cluster.manualStop();
    }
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

  private static InetSocketAddress findOnlyAddressInState(List<InetSocketAddress> addresses, String expectedState) throws Exception {
    return findAddressesInState(addresses, expectedState, 1).get(0);
  }

  private static List<InetSocketAddress> findAddressesInState(List<InetSocketAddress> addresses, String expectedState, int expectedCount) throws Exception {
    List<InetSocketAddress> matches = new ArrayList<>();
    List<String> observed = new ArrayList<>();
    for (InetSocketAddress address : addresses) {
      String state = DiagnosticsRootStateAssert.readState(address);
      observed.add(address + "=" + state);
      if (expectedState.equals(state)) {
        matches.add(address);
      }
    }
    if (matches.size() != expectedCount) {
      throw new AssertionError("Expected exactly " + expectedCount + " server(s) reporting root diagnostics state <"
          + expectedState + "> but found " + matches.size() + ". Observed states: " + observed);
    }
    return matches;
  }
}
