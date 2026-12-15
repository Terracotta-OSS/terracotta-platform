/*
 * Copyright Terracotta, Inc.
 * Copyright IBM Corp. 2024, 2026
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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.terracotta.common.struct.TimeUnit;
import org.terracotta.common.struct.Tuple2;
import org.terracotta.diagnostic.client.connection.DiagnosticServices;
import org.terracotta.diagnostic.model.LogicalServerState;
import org.terracotta.dynamic_config.api.model.Cluster;
import org.terracotta.dynamic_config.api.model.Configuration;
import org.terracotta.dynamic_config.api.model.DisasterRecoveryMode;
import org.terracotta.dynamic_config.api.model.Node;
import org.terracotta.dynamic_config.api.model.Node.Endpoint;
import org.terracotta.dynamic_config.api.model.Operation;
import org.terracotta.dynamic_config.api.model.PropertyHolder;
import org.terracotta.dynamic_config.api.model.UID;
import org.terracotta.dynamic_config.api.model.Setting;
import org.terracotta.dynamic_config.api.model.nomad.MultiSettingNomadChange;
import org.terracotta.dynamic_config.api.model.nomad.SettingNomadChange;
import org.terracotta.dynamic_config.api.service.ClusterValidator;
import org.terracotta.dynamic_config.cli.api.restart.RestartProgress;
import org.terracotta.inet.HostPort;

import java.time.Duration;
import java.util.Collection;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static java.lang.System.lineSeparator;
import static java.util.function.Function.identity;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toMap;
import static org.terracotta.diagnostic.model.LogicalServerState.ACTIVE;
import static org.terracotta.diagnostic.model.LogicalServerState.ACTIVE_RECONNECTING;
import static org.terracotta.diagnostic.model.LogicalServerState.DIAGNOSTIC;
import static org.terracotta.diagnostic.model.LogicalServerState.PASSIVE;
import static org.terracotta.diagnostic.model.LogicalServerState.RELAY;
import static org.terracotta.diagnostic.model.LogicalServerState.REPLICA;
import static org.terracotta.diagnostic.model.LogicalServerState.REPLICA_START;
import static org.terracotta.diagnostic.model.LogicalServerState.REPLICA_SUSPENDED;
import static org.terracotta.dynamic_config.api.model.ClusterState.ACTIVATED;
import static org.terracotta.dynamic_config.api.model.ClusterState.CONFIGURING;
import static org.terracotta.dynamic_config.api.model.Requirement.CLUSTER_ONLINE;
import static org.terracotta.dynamic_config.api.model.Requirement.CLUSTER_RESTART;
import static org.terracotta.dynamic_config.api.model.Requirement.NODE_LOCAL_VALIDATION;
import static org.terracotta.dynamic_config.api.model.Requirement.NODE_RESTART;
import static org.terracotta.dynamic_config.api.model.Scope.NODE;

public abstract class ConfigurationMutationAction extends ConfigurationAction {

  private static final Logger LOGGER = LoggerFactory.getLogger(ConfigurationMutationAction.class);

  protected boolean autoRestart;
  protected boolean force;
  protected boolean allowReplicaUnset;

  protected ConfigurationMutationAction(Operation operation) {
    super(operation);
  }

  public void setAutoRestart(boolean autoRestart) {
    this.autoRestart = autoRestart;
  }

  public void setForce(boolean force) {
    this.force = force;
  }

  public void setAllowReplicaUnset(boolean allowReplicaUnset) {
    this.allowReplicaUnset = allowReplicaUnset;
  }

  @Override
  public void run() {
    validate();
    if (configurations.isEmpty()) {
      // no remaining configuration changes left to process
      output.info("Command successful!");
      return;
    }
    LOGGER.debug("Validating the new configuration change(s) against the topology of: {}", node);

    // get the remote topology, apply the parameters, and validate that the cluster is still valid
    Cluster originalCluster = getUpcomingCluster(node);
    Cluster updatedCluster = originalCluster.clone();

    // will keep track of the targeted nodes for the changes of a node setting
    Collection<String> nodesRequiringRestart = new TreeSet<>();
    Collection<String> targetedNodes = new TreeSet<>();
    // relay nodes targeted by a change that must be validated against their own machine
    Collection<String> relayNodesToValidate = new TreeSet<>();

    // applying the set/unset operation to the cluster in memory for validation
    for (Configuration c : configurations) {
      Collection<? extends PropertyHolder> targets = c.apply(updatedCluster);

      // keep track of the node targeted by this configuration line
      // remember: a node setting can be set using a cluster or stripe namespace to target several nodes at once
      // Note: this validation is only for node-specific settings
      targets.stream()
          .filter(o -> o.getScope() == NODE)
          .map(PropertyHolder::getName)
          .filter(originalCluster::containsNode)
          .forEach(name -> {
            if (originalCluster.is(name, DisasterRecoveryMode.RELAY)) {
              // relay nodes are not contacted to apply configuration changes at runtime
              // Instead, they will be automatically restarted to sync configuration changes during passive sync.
              // But they must validate beforehand the changes validated against their own machine (i.e. a directory),
              // otherwise they might not be able to restart.
              if (c.getSetting().requires(NODE_LOCAL_VALIDATION)) {
                relayNodesToValidate.add(name);
              }
            } else {
              targetedNodes.add(name);
              if (c.getSetting().requires(NODE_RESTART)) {
                nodesRequiringRestart.add(name);
              }
            }
          });
    }

    ensureRelayIsDisabledBeforeSettingReplica(originalCluster, updatedCluster);

    if (updatedCluster.equals(originalCluster)) {
      String message = "The requested update will not result in any change to the cluster configuration.";
      output.out(message);
      LOGGER.warn(lineSeparator() +
          "=======================================================================================" + lineSeparator() +
          message + lineSeparator() +
          "=======================================================================================" + lineSeparator());
      return;
    }

    // get the current state of the nodes
    // this call can take some time, and we can have some timeout
    Map<Endpoint, LogicalServerState> onlineNodes = findOnlineRuntimePeers(node);
    LOGGER.debug("Online nodes: {}", onlineNodes);

    boolean allOnlineNodesActivated = areAllNodesActivated(onlineNodes.keySet());

    new ClusterValidator(updatedCluster).validate(allOnlineNodesActivated ? ACTIVATED : CONFIGURING);

    if (allOnlineNodesActivated) {
      licenseValidation(node, updatedCluster);
      ensureReplicaIsNotDisabledDirectly();
    }

    // ensure that the nodes targeted by the set or unset command in the namespaces are all online so that they can validate the change
    Collection<String> missingTargetedNodes = new TreeSet<>(targetedNodes);
    onlineNodes.keySet().stream().map(Endpoint::getNodeName).forEach(missingTargetedNodes::remove);
    if (!missingTargetedNodes.isEmpty()) {
      throw new IllegalStateException("Some nodes that are targeted by the change are not reachable and thus cannot be validated. " +
          "Please ensure these nodes are online, or remove them from the request: " + toString(missingTargetedNodes));
    }

    LOGGER.debug("New configuration change(s) can be sent");

    if (allOnlineNodesActivated) {
      // Filter out relay nodes from onlineNodes, they are not contacted to apply configuration changes at runtime
      // onlineRelayNodes will contain the list of relay nodes we will automatically restart
      // to sync configuration changes during passive sync
      final Collection<Endpoint> onlineRelayNodes = removeRelayNodes(onlineNodes);

      // nodes on which relay is enabled by this change: they are still running as actives or passives and are restarted automatically to become relays
      final Collection<Endpoint> nodesBecomingRelay = findNodesBecomingRelay(originalCluster, updatedCluster, onlineNodes.keySet());

      // cluster is active, we need to run a nomad change and eventually a restart
      MultiSettingNomadChange changes = getNomadChanges(updatedCluster);
      ensureClusterIsReadyForChange(originalCluster, onlineNodes, requiresAllNodesAlive());
      ensureRelayIsNotEnabledOnActive(onlineNodes, nodesBecomingRelay);
      validateChangeOnRelayNodes(relayNodesToValidate, onlineRelayNodes, changes);
      output.info("Applying new configuration change(s) to activated nodes: {}", toString(onlineNodes.keySet()));
      runConfigurationChange(originalCluster, updatedCluster, onlineNodes, changes);

      // display unreachable nodes
      final Set<String> unreachableRelayNodes = originalCluster.getNodes()
        .stream()
        .filter(DisasterRecoveryMode::isRelay)
        .filter(node -> node.getEndpoints().stream().noneMatch(onlineRelayNodes::contains))
        .map(Node::getName)
        .collect(Collectors.toSet());
      if (!unreachableRelayNodes.isEmpty()) {
        output.info("Relay nodes: {} are unreachable. Please restart them manually to apply the configuration changes.", toString(unreachableRelayNodes));
      }

      RestartProgress relayRestartProgress = null;
      if (!onlineRelayNodes.isEmpty()) {
        output.info("Performing automatic restart of relay nodes: {}. " +
          "If the restart fails, please verify the nodes status or restart manually.", toString(onlineRelayNodes));
        relayRestartProgress = restartService.restartNodesIfPassives(
          onlineRelayNodes,
          Duration.ofMillis(restartDelay.getQuantity(TimeUnit.MILLISECONDS)),
          EnumSet.of(ACTIVE, ACTIVE_RECONNECTING, PASSIVE, RELAY));
      }
      if (!nodesBecomingRelay.isEmpty()) {
        // are excluded from the restarts below so that they are not restarted twice
        nodesBecomingRelay.forEach(onlineNodes::remove);
        nodesBecomingRelay.stream().map(Endpoint::getNodeName).forEach(nodesRequiringRestart::remove);
        restartNodesForRelayConversion(nodesBecomingRelay);
      }
      // do we need to restart to apply the changes ?
      if (isConvertedToReplica(originalCluster, updatedCluster)) {
        // the cluster becomes a DR replica site, all the nodes are restarted automatically, at once (not a rolling restart)
        // because the replica nodes starts as replicas and the other nodes of their stripe starts in diagnostic mode.
        // Like activation, this restart is done regardless of -auto-restart: the nodes cannot run with the new configuration
        // until they restart. without -force, all the nodes are online at this point.
        restartNodesForReplicaConversion(onlineNodes.keySet());
      } else if (changes.getChanges().stream().map(SettingNomadChange::getSetting).anyMatch(setting -> setting.requires(CLUSTER_RESTART))) {
        output.out("Restart required for cluster");
        if (autoRestart) {
          if (isReplicaCluster(originalCluster)) {
            restartNodes(onlineNodes.keySet());
          } else {
            rollingRestart(updatedCluster, onlineNodes.keySet().stream().collect(toMap(Endpoint::getNodeName, identity())));
          }
        } else {
          LOGGER.warn(lineSeparator() +
              "====================================================================" + lineSeparator() +
              "IMPORTANT: A manual restart of the cluster is required to apply the changes" + lineSeparator() +
              "====================================================================" + lineSeparator());
        }
      } else {
        final long numberOfDifferentSettingsToChange = configurations.stream()
            .map(Configuration::getSetting)
            .distinct()
            .count();
        final long numberOfDifferentSettingsRequiringRestart = configurations.stream()
            .map(Configuration::getSetting)
            .distinct()
            .filter(setting -> setting.requires(NODE_RESTART))
            .count();

        if (numberOfDifferentSettingsToChange != numberOfDifferentSettingsRequiringRestart) {
          // if the user updates more than 1 setting that does not require a restart, or a mix of settings which
          // do and do not require a restart, we will go there.
          // I.e. set backup-dir
          // I.e. set log-dir + backup-dir
          // In that case, we might already have some nodes inside nodesRequiringRestart.
          // But we need to add into this collection the other nodes that are targeted AND could have vetoed a change to be applied at runtime
          for (Endpoint endpoint : new LinkedHashSet<>(onlineNodes.keySet())) {
            try {
              if (targetedNodes.contains(endpoint.getNodeName()) && mustBeRestarted(endpoint)) {
                nodesRequiringRestart.add(endpoint.getNodeName());
              }
            } catch (RuntimeException e) {
              // some nodes might have failed over and not be reachable anymore
              LOGGER.warn("Node: " + endpoint + " is not reachable anymore: {}", e.getMessage(), e);
              onlineNodes.remove(endpoint);
            }
          }
        }

        if (!nodesRequiringRestart.isEmpty()) {
          List<HostPort> addresses = onlineNodes.keySet()
              .stream()
              .filter(endpoint -> nodesRequiringRestart.contains(endpoint.getNodeName()))
              .map(Endpoint::getHostPort)
              .collect(toList());
          output.out("Restart required for nodes: {} ", toString(addresses));
          if (autoRestart) {
            if (isReplicaCluster(originalCluster)) {
              restartNodes(onlineNodes.keySet().stream()
                .filter(endpoint -> nodesRequiringRestart.contains(endpoint.getNodeName()))
                .collect(toList()));
            } else {
              rollingRestart(updatedCluster, onlineNodes.keySet().stream()
                .filter(endpoint -> nodesRequiringRestart.contains(endpoint.getNodeName()))
                .collect(toMap(Endpoint::getNodeName, identity())));
            }
          } else {
            LOGGER.warn(lineSeparator() +
                "=======================================================================================" + lineSeparator() +
                "IMPORTANT: A manual restart of nodes: " + toString(nodesRequiringRestart) + " is required to apply the changes" + lineSeparator() +
                "=======================================================================================" + lineSeparator());
          }
        }
      }

      if (!onlineRelayNodes.isEmpty()) {
        followRestart(relayRestartProgress, onlineRelayNodes);
      }
    } else {
      // cluster is not active, we just need to replace the topology
      output.info("Applying new configuration change(s) to nodes: {}", toString(onlineNodes.keySet()));
      try (DiagnosticServices<UID> diagnosticServices = multiDiagnosticServiceProvider.fetchOnlineDiagnosticServices(endpointsToMap(onlineNodes.keySet()))) {
        dynamicConfigServices(diagnosticServices)
            .map(Tuple2::getT2)
            .forEach(dynamicConfigService -> dynamicConfigService.setUpcomingCluster(updatedCluster));
      }
    }

    output.info("Command successful!");
  }

  private MultiSettingNomadChange getNomadChanges(Cluster cluster) {
    // MultiSettingNomadChange will apply to whole change set given by the user as an atomic operation
    return new MultiSettingNomadChange(configurations.stream()
        .map(configuration -> {
          configuration.validate(clusterState, operation);
          return SettingNomadChange.fromConfiguration(configuration, operation, cluster);
        })
        .collect(toList()));
  }

  private boolean requiresAllNodesAlive() {
    // By default, we require all nodes to be up to allow a DC change: the consensus system needs all nodes to be able to vote and prepare the change.
    // This will also solve any potential partitioned config to happen (or loosing a change if a failover happens just after),
    // in the case a nomad change is prepared at the same time a passive is synchronizing the DC configuration from active server.
    // This can be overridden by the user if he knows what he is doing with: -force
    // In any case, if the changes requires all nodes to be up (like SSL), we will require all nodes to be up even if -force is used.
    return !force || configurations.stream().map(Configuration::getSetting).anyMatch(setting -> setting.requires(CLUSTER_ONLINE));
  }

  private void rollingRestart(Cluster cluster, Map<String, Endpoint> onlineNodesToRestart) {
    // node that we cannot restart
    Collection<Endpoint> cannotRestart = new LinkedHashSet<>();

    Collection<Endpoint> attempted = rollingRestart(cluster, onlineNodesToRestart.values(), cannotRestart);

    // let's check if some nodes were not restarted because their state has changed from the last time we got their state
    attempted.stream()
        .filter(endpoint -> {
          try {
            return mustBeRestarted(endpoint);
          } catch (RuntimeException e) {
            LOGGER.warn("Node: {} is not reachable anymore: {}", endpoint, e.getMessage(), e);
            return true;
          }
        }).forEach(cannotRestart::add);

    if (!cannotRestart.isEmpty()) {
      LOGGER.warn(lineSeparator() +
          "=======================================================================================" + lineSeparator() +
          "IMPORTANT: A manual restart of nodes: " + toString(cannotRestart) + " will be required to apply the changes" + lineSeparator() +
          "=======================================================================================" + lineSeparator());
    }
  }

  /**
   * Relay and replica cannot be changed in the same command, relay nodes are not contacted to apply configuration changes,
   * they only get them by restarting and syncing from the active. Once a stripe has a replica, its other nodes restart
   * in diagnostic mode, so a relay node that missed the change would never be able to sync it.
   * Relay must be disabled on all nodes first, then replica can be set in a separate command.
   */
  private void ensureRelayIsDisabledBeforeSettingReplica(Cluster original, Cluster updated) {
    List<String> relayNodes = original.getNodes().stream().filter(DisasterRecoveryMode::isRelay).map(Node::getName).collect(toList());
    List<String> replicaNodes = updated.getNodes().stream().filter(DisasterRecoveryMode::isReplica).map(Node::getName).collect(toList());
    if (!relayNodes.isEmpty() && !replicaNodes.isEmpty()) {
      throw new IllegalStateException("Cannot set replica on nodes: " + toString(replicaNodes) + " while relay is enabled on nodes: " + toString(relayNodes) + ". " +
        "Please disable relay on all nodes first, then set replica in a separate command.");
    }
  }

  /**
   * Relay can only be enabled on passive nodes: an active node would have to restart to become a relay,
   * giving up the active role, it cannot be ensured another node is able to take over from it
   * (e.g. a relay swap such as {@code set A:relay=true B:relay=false}, where B is still running as a relay, leaves nothing to take over from A)
   */
  private void ensureRelayIsNotEnabledOnActive(Map<Endpoint, LogicalServerState> onlineNodes, Collection<Endpoint> nodesBecomingRelay) {
    Collection<String> activeNodes = nodesBecomingRelay.stream()
      .filter(endpoint -> onlineNodes.get(endpoint).isActive())
      .map(Endpoint::getNodeName)
      .collect(Collectors.toCollection(TreeSet::new));
    if (!activeNodes.isEmpty()) {
      throw new IllegalStateException("Cannot enable relay on active node(s): " + toString(activeNodes) +
        ". Relay can only be enabled on passive nodes.");
    }
  }

  private void ensureReplicaIsNotDisabledDirectly() {
    if (allowReplicaUnset) {
      return;
    }
    boolean unsetReplica = configurations.stream()
        .filter(c -> c.getSetting() == Setting.REPLICA)
        .anyMatch(c -> operation == Operation.UNSET || "false".equals(c.getValue().orElse("")));
    if (unsetReplica) {
      throw new IllegalStateException("Unset of 'replica' is not allowed as it can lead to premature replica failover if nodes restart. "
          + "Please use 'replica-failover' command.");
    }
  }

  /**
   * Asks targeted relay nodes to validate machine-local changes before committing.
   * <p>
   * Relay nodes are not part of the Nomad transaction and only receive changes by restarting and syncing.
   * Pre-validating prevents a relay from syncing an invalid config or unwritable directory and failing to restart.
   * A rejection always fails the command; an unreachable relay fails unless force is enabled.
   */
  private void validateChangeOnRelayNodes(Collection<String> relayNodes, Collection<Endpoint> onlineRelayNodes, MultiSettingNomadChange changes) {
    if (relayNodes.isEmpty()) {
      return;
    }

    Map<String, Endpoint> onlineRelayEndpoints = onlineRelayNodes.stream()
      .filter(Objects::nonNull).filter(e -> e.getNodeName() != null)
      .collect(toMap(Endpoint::getNodeName, identity(), (e1, e2) -> e1));
    Map<String, String> rejections = new TreeMap<>();
    Map<String, String> notValidated = new TreeMap<>();

    for (String relayNode : relayNodes) {
      Endpoint endpoint = onlineRelayEndpoints.get(relayNode);
      if (endpoint == null) {
        notValidated.put(relayNode, "node is not reachable");
        continue;
      }
      output.info("Validating new configuration change(s) on relay node: {}", relayNode);
      try {
        withDynamicConfigService(endpoint, dynamicConfigService -> dynamicConfigService.validateChange(changes))
            .ifPresent(reason -> rejections.put(relayNode, reason));
      } catch (RuntimeException e) {
        LOGGER.debug("Unable to validate change on relay node: {}", relayNode, e);
        notValidated.put(relayNode, "unable to validate the change: " + e.getMessage());
      }
    }

    if (!rejections.isEmpty()) {
      throw new IllegalStateException("The change cannot be applied because it was rejected by relay node(s):" + lineSeparator() +
          rejections.entrySet().stream().map(e -> " - " + e.getKey() + ": " + e.getValue()).collect(Collectors.joining(lineSeparator())));
    }

    if (!notValidated.isEmpty()) {
      String details = notValidated.entrySet().stream().map(e -> " - " + e.getKey() + ": " + e.getValue()).collect(Collectors.joining(lineSeparator()));
      if (!force) {
        throw new IllegalStateException("The change targets relay node(s) that must validate it, but they could not be asked to:" + lineSeparator() +
            details + lineSeparator() +
            "Please ensure these relay nodes are online.");
      } else {
        output.warn(lineSeparator() +
            "=======================================================================================" + lineSeparator() +
            "WARNING: The change was not validated on relay node(s):" + lineSeparator() +
            details + lineSeparator() +
            "These relay nodes might not be able to restart with the new configuration." + lineSeparator() +
            "=======================================================================================" + lineSeparator());
      }
    }
  }

  private void restartNodesForReplicaConversion(Collection<Endpoint> endpoints) {
    output.info("Performing automatic restart of nodes: {}." + lineSeparator() +
      "This change converts the cluster to a disaster recovery replica." + lineSeparator() +
      "If any node fails to restart, please verify the node status or restart manually.", toString(endpoints));
    restartNodes(endpoints, EnumSet.of(REPLICA_START, REPLICA, REPLICA_SUSPENDED, DIAGNOSTIC));
  }

  private Collection<Endpoint> findNodesBecomingRelay(Cluster originalCluster, Cluster updatedCluster, Collection<Endpoint> onlineEndpoints) {
    Set<String> names = updatedCluster.getNodes().stream()
      .filter(DisasterRecoveryMode::isRelay)
      .filter(node -> originalCluster.getNode(node.getUID()).map(n -> !DisasterRecoveryMode.isRelay(n)).orElse(false))
      .map(Node::getName)
      .collect(Collectors.toSet());
    return onlineEndpoints.stream().filter(endpoint -> names.contains(endpoint.getNodeName())).collect(toList());
  }

  private void restartNodesForRelayConversion(Collection<Endpoint> endpoints) {
    output.info("Performing automatic restart of nodes: {}." + lineSeparator() +
      "This change enables relay on these nodes, which must restart to become relay." + lineSeparator() +
      "If any node fails to restart, please verify the node status or restart manually.", toString(endpoints));
    restartNodes(endpoints, EnumSet.of(RELAY));
  }

  /**
   * @return true if at least one node is a replica in the updated cluster but was not one in the original cluster
   */
  private boolean isConvertedToReplica(Cluster originalCluster, Cluster updatedCluster) {
    return updatedCluster.getNodes().stream()
      .filter(DisasterRecoveryMode::isReplica)
      .anyMatch(node -> originalCluster.getNode(node.getUID()).map(n -> !DisasterRecoveryMode.isReplica(n)).orElse(true));
  }
}
