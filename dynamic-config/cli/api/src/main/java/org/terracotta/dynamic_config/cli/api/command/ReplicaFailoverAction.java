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

import org.terracotta.common.struct.Measure;
import org.terracotta.common.struct.TimeUnit;
import org.terracotta.diagnostic.client.DiagnosticService;
import org.terracotta.diagnostic.client.connection.DiagnosticServiceProviderException;
import org.terracotta.dynamic_config.api.model.Cluster;
import org.terracotta.dynamic_config.api.model.DisasterRecoveryMode;
import org.terracotta.dynamic_config.api.model.FailoverPriority;
import org.terracotta.dynamic_config.api.model.Node;
import org.terracotta.dynamic_config.api.model.SettingName;
import org.terracotta.dynamic_config.api.model.Stripe;
import org.terracotta.dynamic_config.cli.api.command.Injector.Inject;
import org.terracotta.diagnostic.model.LogicalServerState;
import org.terracotta.dynamic_config.api.model.Node.Endpoint;
import org.terracotta.inet.HostPort;

import java.time.Duration;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.util.Collections.emptyList;
import static java.util.stream.Collectors.joining;
import static org.terracotta.diagnostic.model.LogicalServerState.DIAGNOSTIC;
import static org.terracotta.diagnostic.model.LogicalServerState.PASSIVE;
import static org.terracotta.diagnostic.model.LogicalServerState.PASSIVE_SUSPENDED;
import static org.terracotta.diagnostic.model.LogicalServerState.SYNCHRONIZING;
import static org.terracotta.diagnostic.model.LogicalServerState.UNREACHABLE;
import static org.terracotta.dynamic_config.api.model.FailoverPriority.Type.CONSISTENCY;

public class ReplicaFailoverAction extends RemoteAction {

  private static final Duration FAILOVER_POLL_INTERVAL = Duration.ofSeconds(1);
  private static final Duration DIAGNOSTIC_CONNECTION_RETRY_INTERVAL = Duration.ofMillis(100);
  private static final int DIAGNOSTIC_CONNECTION_MAX_ATTEMPTS = 20;

  @Inject
  public UnsetAction unsetAction = new UnsetAction();

  private List<HostPort> nodes = emptyList();
  private Measure<TimeUnit> failoverWaitTime = Measure.of(60, TimeUnit.SECONDS);

  public void setNodes(List<HostPort> nodes) {
    this.nodes = nodes;
  }

  public void setFailoverWaitTime(Measure<TimeUnit> failoverWaitTime) {
    this.failoverWaitTime = failoverWaitTime;
  }

  @Override
  public void run() {
    Cluster originalCluster = getRuntimeCluster(nodes);
    Map<Endpoint, LogicalServerState> allNodes = findRuntimePeersStatus(originalCluster, nodes);
    Set<Endpoint> unreachableNodes = filter(allNodes, (endpoint, state) -> state == UNREACHABLE).keySet();
    if (!unreachableNodes.isEmpty()) {
      throw new IllegalStateException("Cannot execute replica-failover: the following nodes are unreachable: "
        + toString(unreachableNodes) + ". Ensure all nodes are online and try again.");
    }
    validateStripes(originalCluster, allNodes);

    Set<Endpoint> nodesToPromote = filter(allNodes, (endpoint, state) -> state.isReplica() || state.isReplicaStart() || state.isReplicaSuspended()).keySet();
    triggerFailover(nodesToPromote);
    waitForFailover(nodesToPromote, isConsistencyMode(originalCluster));

    unsetAction.setAllowReplicaUnset(true);
    unsetAction.setNodes(nodes);
    List<ConfigurationInput> inputs = originalCluster.getNodes().stream().filter(DisasterRecoveryMode.REPLICA::isEnabled)
      .map(node -> new ConfigurationInput(node.getName() + ":" + SettingName.REPLICA))
      .toList();
    unsetAction.setConfigurationInputs(inputs);
    // The replica or replica-start nodes state return ACTIVE after failover, but all Active services might not be completely up yet
    // so diagnostic connections made by the unset action can fail for a short while, so retry in that case.
    retryOnDiagnosticConnectionFailure(unsetAction);
    // restart only diagnostic servers
    restartDiagnosticNodes(filter(allNodes, (endpoint, state) -> state == DIAGNOSTIC).keySet());
  }

  private void retryOnDiagnosticConnectionFailure(Runnable action) {
    for (int i = 0; i < DIAGNOSTIC_CONNECTION_MAX_ATTEMPTS; i++) {
      try {
        action.run();
        return;
      } catch (DiagnosticServiceProviderException e) {
        if (i == DIAGNOSTIC_CONNECTION_MAX_ATTEMPTS - 1) {
          throw e;
        }
        try {
          Thread.sleep(DIAGNOSTIC_CONNECTION_RETRY_INTERVAL.toMillis());
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          throw e;
        }
      }
    }
  }

  private void restartDiagnosticNodes(Set<Endpoint> diagnosticNodes) {
    if (diagnosticNodes.isEmpty()) {
      return;
    }
    output.info("Restarting DIAGNOSTIC nodes: {}", toString(diagnosticNodes));
    restartNodes(diagnosticNodes, EnumSet.of(PASSIVE, PASSIVE_SUSPENDED, SYNCHRONIZING));
    output.info("All DIAGNOSTIC nodes came back up");
  }

  private void triggerFailover(Set<Endpoint> nodesToPromote) {
    for (Endpoint node : nodesToPromote) {
      boolean electionStarted;
      try (DiagnosticService diagnosticService = diagnosticServiceProvider.fetchDiagnosticService(node.getHostPort().createInetSocketAddress())) {
        electionStarted = diagnosticService.replicaFailoverToActive();
      } catch (Exception e) {
        throw new IllegalStateException("Failed to trigger the failover of node " + node.getNodeName() + ": " + e.getMessage(), e);
      }
      if (!electionStarted) {
        throw new IllegalStateException("Failed to trigger the failover of node " + node.getNodeName() + ": the node did not start an election.");
      }
    }
  }

  private static boolean isConsistencyMode(Cluster cluster) {
    FailoverPriority failoverPriority = cluster.getFailoverPriority().orElse(null);
    return failoverPriority != null && failoverPriority.getType() == CONSISTENCY;
  }

  private void waitForFailover(Set<Endpoint> nodesToPromote, boolean consistencyMode) {
    if (nodesToPromote.isEmpty()) {
      return;
    }
    Duration maximumWaitTime = Duration.ofMillis(failoverWaitTime.getQuantity(TimeUnit.MILLISECONDS));
    output.info("Waiting for nodes to become ACTIVE: {}", toString(nodesToPromote));
    long deadline = System.nanoTime() + maximumWaitTime.toNanos();
    while (true) {
      Map<Endpoint, LogicalServerState> notActives = filter(getLogicalServerStates(nodesToPromote), (endpoint, state) -> !state.isActive());
      if (notActives.isEmpty()) {
        output.info("All replica nodes became ACTIVE. Proceeding to unset the replica setting");
        return;
      }
      if (System.nanoTime() >= deadline) {
        throw new IllegalStateException("Replica failover is not complete: the following nodes did not become ACTIVE within "
          + maximumWaitTime.getSeconds() + " seconds: " + notActives.entrySet().stream().map(e -> e.getKey().getNodeName() + "=" + e.getValue()).collect(joining(", ")) + "."
          + " Please run the command again. If they still do not become ACTIVE, please seek support.");
      }
      if (consistencyMode) {
        Set<Endpoint> blocked = new LinkedHashSet<>(filter(notActives, (endpoint, state) -> state.isReplicaSuspended()).keySet());
        if (!blocked.isEmpty()) {
          allowTransitions(blocked);
        }
      }
      try {
        Thread.sleep(FAILOVER_POLL_INTERVAL.toMillis());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new RuntimeException("Interrupted while waiting for nodes: " + toString(nodesToPromote), e);
      }
    }
  }

  /**
   * Sends a voter override to the nodes blocked on consistency votes.
   * The override is only sent when the node is in REPLICA_SUSPENDED state i.e. blocked for consistency votes
   * Sending it prior to an election has no effect, as starting an election clears all existing vote states.
   */
  private void allowTransitions(Set<Endpoint> blockedNodes) {
    blockedNodes.forEach(endpoint -> {
      try (DiagnosticService diagnosticService = diagnosticServiceProvider.fetchDiagnosticService(endpoint.getHostPort().createInetSocketAddress())) {
        diagnosticService.allowRequestedTransition();
      } catch (Exception e) {
        throw new IllegalStateException("Failed to allow the transition to ACTIVE of node " + endpoint.getNodeName() + ": " + e.getMessage(), e);
      }
    });
  }

  /**
   * Each stripe must have exactly one node that is either ACTIVE, PASSIVE-REPLICA or PASSIVE-REPLICA-START
   * and all the other nodes of the stripe must be in DIAGNOSTIC state.
   */
  private void validateStripes(Cluster cluster, Map<Endpoint, LogicalServerState> allNodes) {
    for (Stripe stripe : cluster.getStripes()) {
      Map<String, LogicalServerState> stripeStates = new LinkedHashMap<>();
      for (Node node : stripe.getNodes()) {
        allNodes.forEach((endpoint, state) -> {
          if (endpoint.getNodeUID().equals(node.getUID())) {
            stripeStates.put(node.getName(), state);
          }
        });
      }
      long primaryNodes = stripeStates.values().stream().filter(ReplicaFailoverAction::isAcceptedPrimaryStates).count();
      boolean othersAreDiagnostic = stripeStates.values().stream().filter(state -> !isAcceptedPrimaryStates(state)).allMatch(state -> state == DIAGNOSTIC);
      if (primaryNodes != 1 || !othersAreDiagnostic) {
        throw new IllegalStateException("Cannot execute replica-failover: the nodes are not in the expected states: " + stripe.getName() + stripeStates);
      }
    }
  }

  private static boolean isAcceptedPrimaryStates(LogicalServerState state) {
    return state.isActive() || state.isReplica() || state.isReplicaStart() || state.isReplicaSuspended();
  }

}
