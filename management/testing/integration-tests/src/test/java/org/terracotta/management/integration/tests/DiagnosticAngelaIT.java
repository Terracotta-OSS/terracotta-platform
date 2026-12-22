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
package org.terracotta.management.integration.tests;

import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.junit.rules.Timeout;
import org.junit.runners.model.MultipleFailureException;
import org.terracotta.angela.client.config.ConfigurationContext;
import org.terracotta.angela.client.support.junit.AngelaOrchestratorRule;
import org.terracotta.angela.client.support.junit.AngelaRule;
import org.terracotta.angela.common.TerracottaCommandLineEnvironment;
import org.terracotta.angela.common.tcconfig.TerracottaServer;
import org.terracotta.angela.common.topology.Topology;
import org.terracotta.connection.Connection;
import org.terracotta.connection.ConnectionFactory;
import org.terracotta.connection.ConnectionPropertyNames;
import org.terracotta.connection.Diagnostics;
import org.terracotta.connection.DiagnosticsFactory;
import org.terracotta.connection.entity.EntityRef;
import org.terracotta.management.entity.nms.NmsConfig;
import org.terracotta.management.entity.nms.client.NmsEntityFactory;
import org.terracotta.management.entity.sample.client.CacheFactory;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;

import static org.hamcrest.core.StringContains.containsString;
import static org.junit.Assert.fail;
import static org.terracotta.angela.client.config.custom.CustomConfigurationContext.customConfigurationContext;
import static org.terracotta.angela.common.AngelaProperties.DISTRIBUTION;
import static org.terracotta.angela.common.distribution.Distribution.distribution;
import static org.terracotta.angela.common.dynamic_cluster.Stripe.stripe;
import static org.terracotta.angela.common.provider.DynamicConfigManager.dynamicCluster;
import static org.terracotta.angela.common.tcconfig.TerracottaServer.server;
import static org.terracotta.angela.common.topology.LicenseType.TERRACOTTA_OS;
import static org.terracotta.angela.common.topology.PackageType.KIT;
import static org.terracotta.angela.common.topology.Version.version;

/**
 * Angela equivalent of {@link DiagnosticIT#cluster_state_dump()}: one active server, the NMS entity and two
 * "pet-clinic" nodes with the "pets" and "clients" caches, then the root diagnostics cluster state is compared with
 * {@code state-dump-partial.txt}.
 */


public class DiagnosticAngelaIT {

  private static final String CLUSTER_NAME = "tc-cluster";
  private static final String NODE_NAME = "testServer0";
  private static final String STRIPE_NAME = "stripe[0]";
  // the fixture expects the NMS entity (and the management connection) to be named after the original test class
  private static final String NMS_ENTITY_NAME = "DiagnosticIT";
  private static final long TEST_TIMEOUT_SECONDS = 120;

  @ClassRule
  public static final AngelaOrchestratorRule ANGELA_ORCHESTRATOR_RULE = new AngelaOrchestratorRule().igniteFree();

  private final AngelaRule angela = new AngelaRule(ANGELA_ORCHESTRATOR_RULE::getAngelaOrchestrator, createConfigurationContext(), false, false);

  // The angela rule is the outer rule: it stops the servers after the test has closed the client resources
  @Rule
  public final RuleChain rules = RuleChain.outerRule(angela).around(Timeout.seconds(TEST_TIMEOUT_SECONDS));

  private final List<CacheFactory> webappNodes = new ArrayList<>();
  private Connection managementConnection;

  @Test
  @SuppressWarnings("try")
  public void cluster_state_dump() throws Exception {
    try (AutoCloseable ignored = this::tearDown) {
      setUp();

      Properties properties = new Properties();
      properties.setProperty(ConnectionPropertyNames.CONNECTION_TIMEOUT, "10000");
      properties.setProperty(ConnectionPropertyNames.CONNECTION_NAME, "diagnostic");
      properties.setProperty(DiagnosticsFactory.REQUEST_TIMEOUT, "10000");
      properties.setProperty(DiagnosticsFactory.REQUEST_TIMEOUT_MESSAGE, "10000");
      URI uri = URI.create("diagnostic://" + authority());

      List<String> expectedLines = Files.readAllLines(Paths.get(getClass().getResource("/state-dump-partial.txt").toURI()), StandardCharsets.UTF_8);

      // retries until every line is found in the same dump; the JUnit timeout bounds the loop
      while (true) {
        String dump;
        try (Connection connection = ConnectionFactory.connect(uri, properties)) {
          EntityRef<Diagnostics, Object, Void> ref = connection.getEntityRef(Diagnostics.class, 1, "root");
          Diagnostics diagnostics = ref.fetchEntity(null);
          dump = diagnostics.getClusterState();
        }
        System.out.println(dump);

        Set<String> missing = new LinkedHashSet<>();
        for (String line : expectedLines) {
          if (!containsString(line).matches(dump)) {
            System.out.println("==> MISSING: " + line);
            missing.add(line);
          }
        }
        if (missing.isEmpty()) {
          return;
        }

        try {
          Thread.sleep(1_000);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          fail("interrupted, " + missing.size() + " line(s) of state-dump-partial.txt still missing from the cluster state dump:\n" + String.join("\n", missing));
        }
      }
    }
  }

  private void setUp() throws Exception {
    // The node is started activated, with its whole configuration given on the command line, instead of being
    // started unconfigured and activated with the config-tool: the sample plugin MapProvider requires the
    // OffHeapResources service when the server starts, which only exists once the node is configured (as with Galvan).
    startActivatedNode();
    angela.waitForActive(1, 1);

    URI uri = URI.create("terracotta://" + authority());

    connectManagementClient(uri);

    addWebappNode(uri, "pet-clinic");
    addWebappNode(uri, "pet-clinic");

    for (String cache : new String[]{"pets", "clients"}) {
      for (CacheFactory webappNode : webappNodes) {
        webappNode.getCache(cache);
      }
    }
  }

  private void tearDown() throws Exception {
    List<Throwable> exceptions = new ArrayList<>();
    for (CacheFactory webappNode : webappNodes) {
      // the connection is null if the node failed to connect
      Connection connection = webappNode.getConnection();
      if (connection != null) {
        try {
          webappNode.close();
        } catch (Exception e) {
          exceptions.add(e);
          try {
            connection.close();
          } catch (Exception ce) {
            exceptions.add(ce);
          }
        }
      }
    }
    if (managementConnection != null) {
      try {
        managementConnection.close();
      } catch (Exception e) {
        exceptions.add(e);
      }
    }
    MultipleFailureException.assertEmpty(exceptions);
  }

  // same command line as the one angela builds for the node (see its server log), plus -auto-activate and the stripe
  // name: Galvan names its stripe "stripe[0]" (the fixture expects it) whereas an auto-activated node gets a generated name
  private void startActivatedNode() {
    TerracottaServer node = angela.getNode(1, 1);
    angela.startNode(1, 1,
        "-name", node.getServerSymbolicName().getSymbolicName(),
        "-hostname", node.getHostName(),
        "-port", String.valueOf(node.getTsaPort()),
        "-group-port", String.valueOf(node.getTsaGroupPort()),
        "-config-dir", node.getConfigRepo(),
        "-metadata-dir", node.getMetaData(),
        "-offheap-resources", String.join(",", node.getOffheap()),
        "-log-dir", node.getLogs(),
        "-failover-priority", node.getFailoverPriority(),
        "-tc-properties", node.getProperties(),
        "-cluster-name", node.getClusterName(),
        "-stripe-name", STRIPE_NAME,
        "-auto-activate");
  }

  private String authority() {
    InetSocketAddress address = angela.getNodeAddress(1, 1);
    return address.getHostString() + ":" + address.getPort();
  }

  private void connectManagementClient(URI uri) throws Exception {
    Properties properties = new Properties();
    properties.setProperty(ConnectionPropertyNames.CONNECTION_NAME, NMS_ENTITY_NAME);
    properties.setProperty(ConnectionPropertyNames.CONNECTION_TIMEOUT, "20000");
    managementConnection = ConnectionFactory.connect(uri, properties);

    NmsEntityFactory nmsEntityFactory = new NmsEntityFactory(managementConnection, NMS_ENTITY_NAME);
    nmsEntityFactory.retrieveOrCreate(new NmsConfig());
  }

  private void addWebappNode(URI uri, String path) throws Exception {
    CacheFactory cacheFactory = new CacheFactory("instance-" + webappNodes.size(), uri, path);
    // registered before init() so that a partially initialized node is closed by tearDown()
    webappNodes.add(cacheFactory);
    cacheFactory.init();
  }


  private static ConfigurationContext createConfigurationContext() {
    return customConfigurationContext()
        .tsa(tsa -> tsa
            .clusterName(CLUSTER_NAME)
            .terracottaCommandLineEnvironment(serverEnvironment())
            .topology(new Topology(
                distribution(version(DISTRIBUTION.getValue()), KIT, TERRACOTTA_OS),
                dynamicCluster(stripe(createNode())))));
  }

  private static TerracottaServer createNode() {
    return server(NODE_NAME, "localhost")
        .configRepo("config")
        .logs("logs")
        .metaData("metadata")
        .offheap("primary-server-resource:64MB")
        .failoverPriority("availability")
        .tcProperties("terracotta.management.assert:true")
        .clusterName(CLUSTER_NAME);
  }

  private static TerracottaCommandLineEnvironment serverEnvironment() {
    Set<String> opts = new LinkedHashSet<>(TerracottaCommandLineEnvironment.DEFAULT.getJavaOpts());
    opts.add("-Dterracotta.management.assert=true");
    return TerracottaCommandLineEnvironment.DEFAULT.withJavaOpts(opts.toArray(new String[0]));
  }
}
