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
package org.terracotta.dynamic_config.api.service;

import org.junit.Test;
import org.terracotta.dynamic_config.api.model.Cluster;
import org.terracotta.dynamic_config.api.model.ClusterState;
import org.terracotta.dynamic_config.api.model.Node;
import org.terracotta.dynamic_config.api.model.Operation;
import org.terracotta.dynamic_config.api.model.RawPath;
import org.terracotta.dynamic_config.api.model.Testing;

import java.util.Random;
import java.util.stream.Stream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.terracotta.common.struct.MemoryUnit.GB;
import static org.terracotta.common.struct.TimeUnit.SECONDS;
import static org.terracotta.dynamic_config.api.model.FailoverPriority.consistency;
import static org.terracotta.dynamic_config.api.model.Testing.newTestCluster;
import static org.terracotta.dynamic_config.api.model.Testing.newTestNode;
import static org.terracotta.dynamic_config.api.model.Testing.newTestStripe;
import static org.terracotta.testing.ExceptionMatcher.throwing;

public class ClusterValidatorTest {

  private static final String securityDirError = "Within a cluster, all nodes must have a security root directory defined or no security root directory defined";
  private static final String minimumSecurityError = "When security root directories are configured across the cluster at least one of authc, ssl-tls or whitelist must also be configured";
  private static final String certificateSslTlsError = "When authc=certificate ssl-tls must be configured";
  private static final String securityDisallowedError = "When no security root directories are configured all other security settings should also be unconfigured (unset)";
  private static final String auditLogDirError = "Within a cluster, all nodes must have an audit log directory defined or no audit log directory defined";
  private static final String auditLogDirDisallowedError = "When no security root directories are configured audit-log-dir should also be unconfigured (unset) for all nodes in the cluster";
  private static final String securityLogDirError = "Within a cluster, all nodes must have a security log directory defined or no security log directory defined";

  private final Random random = new Random();

  @Test
  public void testDuplicateNodeUIDs() {
    Node node1 = newTestNode("foo1", "localhost1", Testing.N_UIDS[1]);
    Node node2 = newTestNode("foo2", "localhost2", Testing.N_UIDS[1]);

    assertClusterValidationFails(
        "Duplicate UID for node: foo2 in stripe: stripe1. UID: jUhhu1kRQd-x6iNgpo9Xyw was used on node: foo1 in stripe: stripe1",
        newTestCluster("foo", newTestStripe("stripe1").addNodes(node1, node2)));
  }

  @Test
  public void testDuplicateNodeUIDsDifferentStripes() {
    Node node1 = newTestNode("foo1", "localhost1", Testing.N_UIDS[1]);
    Node node2 = newTestNode("foo2", "localhost2", Testing.N_UIDS[1]);

    assertClusterValidationFails(
        "Duplicate UID for node: foo2 in stripe: stripe2. UID: jUhhu1kRQd-x6iNgpo9Xyw was used on node: foo1 in stripe: stripe1",
        newTestCluster("foo", newTestStripe("stripe1").addNode(node1), newTestStripe("stripe2").setUID(Testing.S_UIDS[2]).addNode(node2)));
  }

  @Test
  public void testDuplicateStripeUIDs() {
    Node node1 = newTestNode("foo1", "localhost1", Testing.N_UIDS[1]);
    Node node2 = newTestNode("foo2", "localhost2", Testing.N_UIDS[2]);

    assertClusterValidationFails(
        "Duplicate UID for stripe: stripe2. UID: 5Zv3uphiRLavoGZthy7JNg was used on stripe: stripe1",
        newTestCluster("foo", newTestStripe("stripe1").addNode(node1), newTestStripe("stripe2").addNode(node2)));
  }

  @Test
  public void testDuplicateUIDs() {
    Node node1 = newTestNode("foo1", "localhost1", Testing.N_UIDS[1]);
    Node node2 = newTestNode("foo2", "localhost2", Testing.N_UIDS[2]);

    assertClusterValidationFails(
        "Duplicate UID for stripe: stripe2. UID: jUhhu1kRQd-x6iNgpo9Xyw was used on node: foo1 in stripe: stripe1",
        newTestCluster("foo", newTestStripe("stripe1").addNode(node1), newTestStripe("stripe2").setUID(Testing.N_UIDS[1]).addNode(node2)));

    assertClusterValidationFails(
        "Duplicate UID for node: foo1 in stripe: stripe1. UID: jUhhu1kRQd-x6iNgpo9Xyw was used on cluster",
        newTestCluster("foo", newTestStripe("stripe1").addNode(node1)).setUID(Testing.N_UIDS[1]));

    assertClusterValidationFails(
        "Duplicate UID for stripe: stripe1. UID: 5Zv3uphiRLavoGZthy7JNg was used on cluster",
        newTestCluster("foo", newTestStripe("stripe1").addNode(node1)).setUID(Testing.S_UIDS[1]));

    assertClusterValidationFails(
        "Duplicate UID for stripe: stripe1. UID: YLQguzhRSdS6y5M9vnA5mw was used on cluster",
        newTestCluster("foo", newTestStripe("stripe1").addNode(node1).setUID(Testing.C_UIDS[0])));

    assertClusterValidationFails(
        "Duplicate UID for node: foo1 in stripe: stripe1. UID: jUhhu1kRQd-x6iNgpo9Xyw was used on stripe: stripe1",
        newTestCluster("foo", newTestStripe("stripe1").addNode(node1).setUID(Testing.N_UIDS[1])));
  }

  @Test
  public void testDuplicateNodeNameSameStripe() {
    Node node1 = newTestNode("foo", "localhost1");
    Node node2 = newTestNode("foo", "localhost2", Testing.N_UIDS[2]);

    assertClusterValidationFails("Found duplicate node name: foo", newTestCluster("foo", newTestStripe("stripe1").addNodes(node1, node2)));
  }

  @Test
  public void testDuplicateNodeNameDifferentStripe() {
    Node node1 = newTestNode("foo", "localhost1");
    Node node2 = newTestNode("foo", "localhost2", Testing.N_UIDS[2]);

    assertClusterValidationFails("Found duplicate node name: foo", newTestCluster("foo", newTestStripe("stripe1").addNodes(node1), newTestStripe("stripe2", Testing.S_UIDS[2]).addNodes(node2)));
  }

  @Test
  public void testDuplicateAddress() {
    Node node1 = newTestNode("foo1", "localhost");
    Node node2 = newTestNode("foo2", "localhost", Testing.N_UIDS[2]);

    assertClusterValidationFails(
        "Nodes with names: foo1, foo2 have the same address: 'localhost:9410'",
        newTestCluster("foo", newTestStripe("stripe1").addNodes(node1, node2)));
  }

  @Test
  public void testDuplicatePublicAddress() {
    Node node1 = newTestNode("foo1", "host1").setPublicHostname("public-host").setPublicPort(9510);
    Node node2 = newTestNode("foo2", "host2", Testing.N_UIDS[2]).setPublicHostname("public-host").setPublicPort(9510);

    assertClusterValidationFails(
        "Nodes with names: foo1, foo2 have the same public address: 'public-host:9510'",
        newTestCluster("foo", newTestStripe("stripe1").addNodes(node1, node2)));
  }

  @Test
  public void testNotAllNodesHavePublicAddress() {
    Node node1 = newTestNode("foo1", "host1").setPublicHostname("public-host").setPublicPort(9510);
    Node node2 = newTestNode("foo2", "host2", Testing.N_UIDS[2]);

    assertClusterValidationFails(
        "Nodes with names: [foo2] don't have public addresses defined, but other nodes in the cluster do. Mutative operations on public addresses must be done simultaneously on every node in the cluster",
        newTestCluster("foo", newTestStripe("stripe1").addNodes(node1, node2)));
  }

  @Test
  public void testSamePublicAndPrivateAddressOnSameNode() {
    Node node = newTestNode("foo1", "host").setPort(9410).setPublicHostname("host").setPublicPort(9410);
    new ClusterValidator(newTestCluster("foo", newTestStripe("stripe1").addNodes(node))).validate(ClusterState.ACTIVATED);
  }

  @Test
  public void testSamePublicAndPrivateAddressAcrossNodes() {
    Node node1 = newTestNode("foo1", "host1").setPort(9410).setPublicHostname("host2").setPublicPort(9410);
    Node node2 = newTestNode("foo2", "host2", Testing.N_UIDS[2]).setPort(9410).setPublicHostname("host1").setPublicPort(9410);
    new ClusterValidator(newTestCluster("foo", newTestStripe("stripe1").addNodes(node1, node2))).validate(ClusterState.ACTIVATED);
  }

  @Test
  public void testDuplicatePrivateAddressWithDifferentPublicAddresses() {
    Node node1 = newTestNode("foo1", "localhost").setPublicHostname("public-host1").setPublicPort(9510);
    Node node2 = newTestNode("foo2", "localhost", Testing.N_UIDS[2]).setPublicHostname("public-host2").setPublicPort(9510);

    assertClusterValidationFails(
        "Nodes with names: foo1, foo2 have the same address: 'localhost:9410'",
        newTestCluster("foo", newTestStripe("stripe1").addNodes(node1, node2)));
  }

  @Test
  public void testMalformedPublicAddress_missingPublicPort() {
    Node node = newTestNode("foo", "localhost").setPublicHostname("public-host");
    assertClusterValidationFails("Public address: 'public-host:null' of node with name: foo isn't well-formed. Public hostname and port need to be set (or unset) together",
        newTestCluster("foo", newTestStripe("stripe1").addNodes(node)));
  }

  @Test
  public void testMalformedPublicAddress_missingPublicHostname() {
    Node node = newTestNode("foo", "localhost").setPublicPort(9410);
    assertClusterValidationFails("Public address: 'null:9410' of node with name: foo isn't well-formed. Public hostname and port need to be set (or unset) together",
        newTestCluster("foo", newTestStripe("stripe1").addNodes(node)));
  }

  @Test
  public void testDifferingDataDirectoryNames() {
    Node node1 = newTestNode("node1", "localhost1");
    Node node2 = newTestNode("node2", "localhost2", Testing.N_UIDS[2]);
    node1.putDataDir("dir-1", RawPath.valueOf("data"));
    node2.putDataDir("dir-2", RawPath.valueOf("data"));

    assertClusterValidationFails("Data directory names need to match across the cluster, but found the following mismatches: [[dir-2, main], [dir-1, main]]. Mutative operations on data dirs must be done simultaneously on every node in the cluster", newTestCluster("foo", newTestStripe("stripe1").addNodes(node1, node2)));
  }

  @Test
  public void testSetSameBackupPath_ok() {
    Node node1 = newTestNode("node1", "localhost1");
    Node node2 = newTestNode("node2", "localhost2", Testing.N_UIDS[2]);
    node1.setBackupDir(RawPath.valueOf("backup"));
    node2.setBackupDir(RawPath.valueOf("backup"));
    new ClusterValidator(newTestCluster("foo", newTestStripe("stripe1").addNodes(node1), newTestStripe("stripe2", Testing.S_UIDS[2]).addNodes(node2))).validate(ClusterState.ACTIVATED);
  }

  @Test
  public void testSetDifferentBackupPaths_ok() {
    Node node1 = newTestNode("node1", "localhost1");
    Node node2 = newTestNode("node2", "localhost2", Testing.N_UIDS[2]);
    node1.setBackupDir(RawPath.valueOf("backup-1"));
    node2.setBackupDir(RawPath.valueOf("backup-2"));
    new ClusterValidator(newTestCluster("foo", newTestStripe("stripe1").addNodes(node1), newTestStripe("stripe2", Testing.S_UIDS[2]).addNodes(node2))).validate(ClusterState.ACTIVATED);
  }

  @Test
  public void testSetBackupOnOneStripeOnly_fail() {
    Node node1 = newTestNode("foo", "localhost1");
    Node node2 = newTestNode("node2", "localhost2", Testing.N_UIDS[2]);
    node1.setBackupDir(RawPath.valueOf("backup"));

    assertClusterValidationFails(
        "Nodes: [foo] currently have (or will have) backup directories defined, while some nodes in the cluster do not (or will not). Within a cluster, all nodes must have a backup directory defined or no backup directory defined.",
        newTestCluster("foo", newTestStripe("stripe1").addNodes(node1, node2)));
  }

  @Test
  public void testValidCluster() {
    Node[] nodes = Stream.of(
        newTestNode("node1", "localhost1"),
        newTestNode("node2", "localhost2", Testing.N_UIDS[2])
    ).map(node -> node
        .setSecurityAuditLogDir(RawPath.valueOf("audit-" + random.nextInt()))
        .setSecurityLogDir(RawPath.valueOf("securitylog-" + random.nextInt()))
        .setSecurityDir(RawPath.valueOf("security-root" + random.nextInt()))
        .putDataDir("dir-1", RawPath.valueOf("some-path" + random.nextInt()))
        .setBackupDir(RawPath.valueOf("backup-" + random.nextInt()))
        .setMetadataDir(RawPath.valueOf("metadata-" + random.nextInt()))
        .setLogDir(RawPath.valueOf("logs-" + random.nextInt()))
        .setName("-" + random.nextInt())
        .setHostname("host-" + random.nextInt())
        .setPort(1 + random.nextInt(65500))
        .setGroupPort(1 + random.nextInt(65500))
        .setBindAddress(generateAddress())
        .setGroupBindAddress(generateAddress())
    ).toArray(Node[]::new);
    Cluster cluster = newTestCluster("foo", newTestStripe("stripe1").addNodes(nodes))
        .setSecurityAuthc("file")
        .setSecuritySslTls(true)
        .setSecurityWhitelist(false)
        .putOffheapResource("main", 1L, GB)
        .setFailoverPriority(consistency())
        .setClientReconnectWindow(100L, SECONDS)
        .setClientLeaseDuration(100L, SECONDS);
    new ClusterValidator(cluster).validate(ClusterState.ACTIVATED);
  }

  @Test
  public void testGoodSecurity_1() {
    Node node1 = newTestNode("node1", "localhost1").setSecurityDir(RawPath.valueOf("security-dir")).setSecurityAuditLogDir(RawPath.valueOf("security-audit-dir")).setSecurityLogDir(RawPath.valueOf("security-securitylog-dir"));
    Node node2 = newTestNode("node2", "localhost2", Testing.N_UIDS[2]).setSecurityDir(RawPath.valueOf("security-dir")).setSecurityAuditLogDir(RawPath.valueOf("security-audit-dir")).setSecurityLogDir(RawPath.valueOf("security-securitylog-dir"));

    Cluster cluster = newTestCluster("foo", newTestStripe("stripe1").addNodes(node1, node2)).setSecuritySslTls(false).setSecurityWhitelist(true);
    new ClusterValidator(cluster).validate(ClusterState.ACTIVATED);
  }

  @Test
  public void testGoodSecurity_2() {
    Node node1 = newTestNode("node1", "localhost1").setSecurityDir(RawPath.valueOf("security-dir")).setSecurityAuditLogDir(RawPath.valueOf("security-audit-dir")).setSecurityLogDir(RawPath.valueOf("security-securitylog-dir"));
    Node node2 = newTestNode("node2", "localhost2", Testing.N_UIDS[2]).setSecurityDir(RawPath.valueOf("security-dir")).setSecurityAuditLogDir(RawPath.valueOf("security-audit-dir")).setSecurityLogDir(RawPath.valueOf("security-securitylog-dir"));

    Cluster cluster = newTestCluster("foo", newTestStripe("stripe1").addNodes(node1, node2)).setSecurityWhitelist(true);
    new ClusterValidator(cluster).validate(ClusterState.ACTIVATED);
  }

  @Test
  public void testGoodSecurity_3() {
    Node node1 = newTestNode("node1", "localhost1").setSecurityDir(RawPath.valueOf("security-root-dir"));
    Node node2 = newTestNode("node2", "localhost2", Testing.N_UIDS[2]).setSecurityDir(RawPath.valueOf("security-root-dir"));
    Cluster cluster = newTestCluster("foo", newTestStripe("stripe1").addNodes(node1, node2)).setSecurityAuthc("file");
    new ClusterValidator(cluster).validate(ClusterState.ACTIVATED);
  }

  @Test
  public void testGoodSecurity_4() {
    Node node1 = newTestNode("node1", "localhost1").setSecurityDir(RawPath.valueOf("security-root-dir"));
    Node node2 = newTestNode("node2", "localhost2", Testing.N_UIDS[2]).setSecurityDir(RawPath.valueOf("security-root-dir"));

    Cluster cluster = newTestCluster("foo", newTestStripe("stripe1").addNodes(node1, node2)).setSecuritySslTls(true).setSecurityAuthc("certificate");
    new ClusterValidator(cluster).validate(ClusterState.ACTIVATED);
  }

  @Test
  public void testGoodSecurity_5() {
    Node node1 = newTestNode("node1", "localhost1").setSecurityDir(RawPath.valueOf("security-root-dir")).setSecurityAuditLogDir(RawPath.valueOf("security-audit-dir")).setSecurityLogDir(RawPath.valueOf("security-securitylog-dir"));
    Node node2 = newTestNode("node2", "localhost2", Testing.N_UIDS[2]).setSecurityDir(RawPath.valueOf("security-root-dir")).setSecurityAuditLogDir(RawPath.valueOf("security-audit-dir")).setSecurityLogDir(RawPath.valueOf("security-securitylog-dir"));

    Cluster cluster = newTestCluster("foo", newTestStripe("stripe1").addNodes(node1, node2))
        .setSecuritySslTls(true)
        .setSecurityAuthc("certificate")
        .setSecurityWhitelist(true);
    new ClusterValidator(cluster).validate(ClusterState.ACTIVATED);
  }

  @Test
  public void testBadSecurity_notAllNodesHaveSecurityDir() {
    Node node1 = newTestNode("node1", "localhost1").setSecurityDir(RawPath.valueOf("security-dir"));
    Node node2 = newTestNode("node2", "localhost2");
    Cluster cluster = newTestCluster("foo", newTestStripe("stripe1").addNodes(node1, node2));

    assertClusterValidationFailsContainsMessage(securityDirError, cluster);
  }

  @Test
  public void testBadSecurity_authcWithoutSslTlsWithoutSecurityDir() {
    Node node = newTestNode("node1", "localhost1");
    Cluster cluster = newTestCluster("foo", newTestStripe("stripe1").addNodes(node))
        .setSecuritySslTls(false)
        .setSecurityAuthc("certificate");

    assertClusterValidationFailsContainsMessage(securityDisallowedError, cluster);
  }

  @Test
  public void testBadSecurity_authcWithoutSslTlsWithSecurityDir() {
    Node node = newTestNode("node1", "localhost1").setSecurityDir(RawPath.valueOf("security-dir"));
    Cluster cluster = newTestCluster("foo", newTestStripe("stripe1").addNodes(node))
        .setSecuritySslTls(false)
        .setSecurityAuthc("certificate");

    assertClusterValidationFailsContainsMessage(certificateSslTlsError, cluster);
  }

  @Test
  public void testBadSecurity_sslTlsAuthcWithoutSecurityDir() {
    Node node = newTestNode("node1", "localhost1");
    Cluster cluster = newTestCluster("foo", newTestStripe("stripe1").addNodes(node))
        .setSecuritySslTls(true)
        .setSecurityAuthc("certificate");

    assertClusterValidationFailsContainsMessage(securityDisallowedError, cluster);
  }

  @Test
  public void testBadSecurity_sslTlsWithoutSecurityDir() {
    Node node = newTestNode("node1", "localhost1");
    Cluster cluster = newTestCluster("foo", newTestStripe("stripe1").addNodes(node)).setSecuritySslTls(true);

    assertClusterValidationFailsContainsMessage(securityDisallowedError, cluster);
  }

  @Test
  public void testBadSecurity_authcWithoutSecurityDir() {
    Node node = newTestNode("node1", "localhost1");
    Cluster cluster = newTestCluster("foo", newTestStripe("stripe1").addNodes(node)).setSecurityAuthc("file");

    assertClusterValidationFailsContainsMessage(securityDisallowedError, cluster);
  }

  @Test
  public void testBadSecurity_auditLogDirWithoutSecurityDir() {
    Node node = newTestNode("node1", "localhost1").setSecurityAuditLogDir(RawPath.valueOf("."));
    Cluster cluster = newTestCluster("foo", newTestStripe("stripe1").addNodes(node));

    assertClusterValidationFailsContainsMessage(auditLogDirDisallowedError, cluster);
  }

  @Test
  public void testBadSecurity_whitelistWithoutSecurityDir() {
    Node node = newTestNode("node1", "localhost1");
    Cluster cluster = newTestCluster("foo", newTestStripe("stripe1").addNodes(node)).setSecurityWhitelist(true);

    assertClusterValidationFailsContainsMessage(securityDisallowedError, cluster);
  }

  @Test
  public void testBadSecurity_securityDirWithoutSecurity() {
    Node node = newTestNode("node1", "localhost1").setSecurityDir(RawPath.valueOf("security-dir"));
    Cluster cluster = newTestCluster("foo", newTestStripe("stripe1").addNodes(node));

    assertClusterValidationFailsContainsMessage(minimumSecurityError, cluster);
  }

  @Test
  public void testBadSecurity_notAllNodesHaveAuditLogDirWithSecurityDir() {
    Node node1 = newTestNode("node1", "localhost1").setSecurityDir(RawPath.valueOf("security-dir")).setSecurityAuditLogDir(RawPath.valueOf("audit"));
    Node node2 = newTestNode("node2", "localhost2", Testing.N_UIDS[2]).setSecurityDir(RawPath.valueOf("security-dir"));
    Cluster cluster = newTestCluster("foo", newTestStripe("stripe1").addNodes(node1, node2)).setSecurityWhitelist(true);

    assertClusterValidationFailsContainsMessage(auditLogDirError, cluster);
  }

  @Test
  public void testBadSecurity_notAllNodesHaveSecurityLogDirWithSecurityDir() {
    Node node1 = newTestNode("node1", "localhost1").setSecurityDir(RawPath.valueOf("security-dir")).setSecurityLogDir(RawPath.valueOf("securitylog"));
    Node node2 = newTestNode("node2", "localhost2", Testing.N_UIDS[2]).setSecurityDir(RawPath.valueOf("security-dir"));
    Cluster cluster = newTestCluster("foo", newTestStripe("stripe1").addNodes(node1, node2)).setSecurityWhitelist(true);

    assertClusterValidationFailsContainsMessage(securityLogDirError, cluster);
  }

  @Test
  public void testBadSecurity_notAllNodesHaveAuditLogDirWithoutSecurityDir() {
    Node node1 = newTestNode("node1", "localhost1").setSecurityAuditLogDir(RawPath.valueOf("audit"));
    Node node2 = newTestNode("node2", "localhost2", Testing.N_UIDS[2]);
    Cluster cluster = newTestCluster("foo", newTestStripe("stripe1").addNodes(node1, node2));

    assertClusterValidationFailsContainsMessage(auditLogDirDisallowedError, cluster);
  }

  @Test
  public void testBadNames() {
    Stream.of("CON", "PRN", "AUX", "NUL", "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9", "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9").forEach(word -> {
      assertClusterValidationFailsContainsMessage("Invalid name for cluster: '" + word + "' is a reserved word", newTestCluster(word, newTestStripe("my-stripe").addNodes(newTestNode("my-node", "localhost1"))));
      assertClusterValidationFailsContainsMessage("Invalid name for stripe: '" + word + "' is a reserved word", newTestCluster("my-cluster", newTestStripe(word).addNodes(newTestNode("my-node", "localhost1"))));
      assertClusterValidationFailsContainsMessage("Invalid name for node: '" + word + "' is a reserved word", newTestCluster("my-cluster", newTestStripe("my-stripe").addNodes(newTestNode(word, "localhost1"))));
    });
    Stream.of('%', ' ', '\t', ':', '/', '\\', '<', '>', '"', '|', '*', '?', ' ', ',', ':', '=', '\u0000', '\u0001', '\u0002', '\u0003', '\u0004', '\u0005', '\u0006', '\u0007', '\u0008', '\u0009', '\n', '\u000B', '\u000C', '\r', '\u000E', '\u000F', '\u0010', '\u0011', '\u0012', '\u0013', '\u0014', '\u0015', '\u0016', '\u0017', '\u0018', '\u0019', '\u001A', '\u001B', '\u001C', '\u001D', '\u001E', '\u001F').forEach(c -> {
      assertClusterValidationFailsContainsMessage("Invalid character in cluster name: '" + c + "'", newTestCluster("bad" + c + "char", newTestStripe("my-stripe").addNodes(newTestNode("my-node", "localhost1"))));
      assertClusterValidationFailsContainsMessage("Invalid character in stripe name: '" + c + "'", newTestCluster("my-cluster", newTestStripe("bad" + c + "char").addNodes(newTestNode("my-node", "localhost1"))));
      assertClusterValidationFailsContainsMessage("Invalid character in node name: '" + c + "'", newTestCluster("my-cluster", newTestStripe("my-stripe").addNodes(newTestNode("bad" + c + "char", "localhost1"))));
    });
    assertClusterValidationFailsContainsMessage("Invalid ending character in cluster name: '.'", newTestCluster("end-by-.", newTestStripe("my-stripe").addNodes(newTestNode("my-node", "localhost1"))));
    assertClusterValidationFailsContainsMessage("Invalid ending character in stripe name: '.'", newTestCluster("my-cluster", newTestStripe("end-by-.").addNodes(newTestNode("my-node", "localhost1"))));
    assertClusterValidationFailsContainsMessage("Invalid ending character in node name: '.'", newTestCluster("my-cluster", newTestStripe("my-stripe").addNodes(newTestNode("end-by-.", "localhost1"))));

    new ClusterValidator(newTestCluster("my.company.com", newTestStripe("my-stripe").addNodes(newTestNode("my-node", "localhost1")))).validate(ClusterState.ACTIVATED);
    new ClusterValidator(newTestCluster("m-cluster", newTestStripe("my.company.com").addNodes(newTestNode("my-node", "localhost1")))).validate(ClusterState.ACTIVATED);
    new ClusterValidator(newTestCluster("m-cluster", newTestStripe("my-stripe").addNodes(newTestNode("my.company.com", "localhost1")))).validate(ClusterState.ACTIVATED);

    new ClusterValidator(newTestCluster("foo@my.company.com", newTestStripe("my-stripe").addNodes(newTestNode("my-node", "localhost1")))).validate(ClusterState.ACTIVATED);
    new ClusterValidator(newTestCluster("m-cluster", newTestStripe("foo@my.company.com").addNodes(newTestNode("my-node", "localhost1")))).validate(ClusterState.ACTIVATED);
    new ClusterValidator(newTestCluster("m-cluster", newTestStripe("my-stripe").addNodes(newTestNode("foo@my.company.com", "localhost1")))).validate(ClusterState.ACTIVATED);
  }

  @Test
  public void testGoodDR_relay() {
    // Single node with relay enabled: allowed while configuring, so that it can be attached to a stripe
    Node node1 = newTestNode("node1", "localhost1", Testing.N_UIDS[1])
      .setRelay(true)
      .setReplicaHostname("replica-host")
      .setReplicaPort(9410);
    new ClusterValidator(newTestCluster("cluster1", newTestStripe("stripe1").addNodes(node1))).validate(ClusterState.CONFIGURING);

    Node node3 = newTestNode("node3", "localhost3", Testing.N_UIDS[3])
      .setRelay(true)
      .setReplicaHostname("replica-host")
      .setReplicaPort(9410);

    // Multiple nodes with relay in same stripe, while configuring
    new ClusterValidator(newTestCluster("cluster1", newTestStripe("stripe1").addNodes(node1, node3))).validate(ClusterState.CONFIGURING);

    // Mixed nodes with and without relay
    Node node4 = newTestNode("node4", "localhost4", Testing.N_UIDS[4]).setRelay(false);
    Node node5 = newTestNode("node5", "localhost5", Testing.N_UIDS[5]);
    Node node6 = newTestNode("node6", "localhost6", Testing.N_UIDS[6])
      .setRelay(true)
      .setReplicaHostname("replica-host")
      .setReplicaPort(9411);
    new ClusterValidator(newTestCluster("cluster1", newTestStripe("stripe1").addNodes(node1, node4, node6))).validate(ClusterState.ACTIVATED);

    // Relay nodes in different stripes, each stripe with a non-relay node
    new ClusterValidator(newTestCluster("cluster1", newTestStripe("stripe1").addNodes(node1, node4),
      newTestStripe("stripe2", Testing.S_UIDS[2]).addNodes(node3, node5))).validate(ClusterState.ACTIVATED);

    // No DR properties configured
    new ClusterValidator(newTestCluster("cluster1", newTestStripe("stripe1").addNodes(node4, node5))).validate(ClusterState.ACTIVATED);
  }

  @Test
  public void testBadDR_activatedStripeWithOnlyRelayNodes() {
    Node node1 = newTestNode("node1", "localhost1", Testing.N_UIDS[1])
      .setRelay(true)
      .setReplicaHostname("replica-host")
      .setReplicaPort(9410);
    Node node2 = newTestNode("node2", "localhost2", Testing.N_UIDS[2])
      .setRelay(true)
      .setReplicaHostname("replica-host")
      .setReplicaPort(9411);
    Node node3 = newTestNode("node3", "localhost3", Testing.N_UIDS[3]);

    // single relay node in a stripe
    assertClusterValidationFails(
      "Stripe with name: stripe1 has only relay nodes: [node1]. A stripe must have at least 1 non-relay node.",
      newTestCluster("cluster1", newTestStripe("stripe1").addNodes(node1)));

    // all the nodes of a stripe are relays
    assertClusterValidationFails(
      "Stripe with name: stripe1 has only relay nodes: [node1, node2]. A stripe must have at least 1 non-relay node.",
      newTestCluster("cluster1", newTestStripe("stripe1").addNodes(node1, node2)));

    // the other stripe has a non-relay node
    assertClusterValidationFails(
      "Stripe with name: stripe2 has only relay nodes: [node2]. A stripe must have at least 1 non-relay node.",
      newTestCluster("cluster1",
        newTestStripe("stripe1").addNodes(node1, node3),
        newTestStripe("stripe2", Testing.S_UIDS[2]).addNodes(node2)));
  }

  @Test
  public void testGoodDR_replicaCluster() {
    // Single replica node in single stripe cluster
    Node node1 = newTestNode("node1", "localhost1", Testing.N_UIDS[1])
      .setReplica(true)
      .setRelayHostname("relay-host")
      .setRelayPort(9410)
      .setRelayGroupPort(9430);
    Cluster cluster1 = newTestCluster("cluster1", newTestStripe("stripe1").addNodes(node1));
    new ClusterValidator(cluster1).validate(ClusterState.CONFIGURING);

    // Multiple replica nodes in different stripes (1 per stripe)
    Node node2 = newTestNode("node2", "localhost2", Testing.N_UIDS[2])
      .setReplica(true)
      .setRelayHostname("relay-host2")
      .setRelayPort(9411)
      .setRelayGroupPort(9431);
    Cluster cluster2 = newTestCluster("cluster2",
      newTestStripe("stripe1").addNodes(node1),
      newTestStripe("stripe2", Testing.S_UIDS[2]).addNodes(node2));
    new ClusterValidator(cluster2).validate(ClusterState.CONFIGURING);
  }

  @Test
  public void testBadDR_incompleteConfiguration() {
    // Incomplete relay, missing hostname
    Node node1 = newTestNode("node1", "localhost1")
      .setRelay(true)
      .setReplicaPort(9410);
    assertClusterValidationFailsContainsMessage(
      "The relay setting is enabled for node with name: node1, relay properties: {replica-hostname=null, replica-port=9410} aren't well-formed",
      newTestCluster("cluster1", newTestStripe("stripe1").addNodes(node1)));

    // Incomplete relay, missing port
    Node node2 = newTestNode("node2", "localhost2")
      .setRelay(true)
      .setReplicaHostname("replica-host");
    assertClusterValidationFailsContainsMessage(
      "The relay setting is enabled for node with name: node2, relay properties: {replica-hostname=replica-host, replica-port=null} aren't well-formed",
      newTestCluster("cluster1", newTestStripe("stripe1").addNodes(node2)));

    // Incomplete replica (node-level), missing hostname
    Node node3 = newTestNode("node3", "localhost3")
      .setReplica(true)
      .setRelayPort(9410)
      .setRelayGroupPort(9430);
    assertClusterValidationFailsContainsMessage(
      "The replica setting is enabled for node with name: node3, replica properties: {relay-hostname=null, relay-port=9410, relay-group-port=9430} aren't well-formed",
      newTestCluster("cluster1", newTestStripe("stripe1").addNodes(node3)));

    // Incomplete replica (node-level), missing multiple properties
    Node node6 = newTestNode("node6", "localhost4")
      .setReplica(true)
      .setRelayHostname("relay-host");
    assertClusterValidationFailsContainsMessage(
      "The replica setting is enabled for node with name: node6, replica properties: {relay-hostname=relay-host, relay-port=null, relay-group-port=null} aren't well-formed",
      newTestCluster("cluster1", newTestStripe("stripe1").addNodes(node6)));

    // Node with replica=true but no relay properties configured
    Node node7 = newTestNode("node7", "localhost1")
      .setReplica(true);
    assertClusterValidationFailsContainsMessage(
      "The replica setting is enabled for node with name: node7, replica properties: {relay-hostname=null, relay-port=null, relay-group-port=null} aren't well-formed",
      newTestCluster("cluster1", newTestStripe("stripe1").addNodes(node7)));
  }

  @Test
  public void testBadDR_mutualExclusivityWithinNode() {
    // Both relay (node-level) and replica (node-level) enabled
    Node node1 = newTestNode("node1", "localhost1")
      .setRelay(true)
      .setReplica(true)
      .setReplicaHostname("replica-host")
      .setReplicaPort(9410)
      .setRelayHostname("relay-host")
      .setRelayPort(9410)
      .setRelayGroupPort(9430);
    assertClusterValidationFailsContainsMessage(
      "Node with name: node1 has both relay and replica settings enabled",
      newTestCluster("cluster1", newTestStripe("stripe1").addNodes(node1)));
  }

  @Test
  public void testBadDR_replicaClusterWithMultipleNodesPerStripe() {
    // Multiple replica nodes in same stripe
    Node node1 = newTestNode("node1", "localhost1")
      .setReplica(true)
      .setRelayHostname("relay-host")
      .setRelayPort(9410)
      .setRelayGroupPort(9430);
    Node node2 = newTestNode("node2", "localhost2", Testing.N_UIDS[2])
      .setReplica(true)
      .setRelayHostname("relay-host2")
      .setRelayPort(9411)
      .setRelayGroupPort(9431);
    Cluster cluster = newTestCluster("cluster1", newTestStripe("stripe1").addNodes(node1, node2));
    assertClusterValidationFailsContainsMessage(
      "Stripe with name: stripe1 has 2 replica nodes: [node1, node2]. A stripe can have at most 1 replica node.",
      cluster);

    // Multiple replica nodes in second stripe (while first stripe has 1), alongside a normal node
    Node node3 = newTestNode("node3", "localhost3", Testing.N_UIDS[3])
      .setReplica(true)
      .setRelayHostname("relay-host3")
      .setRelayPort(9412)
      .setRelayGroupPort(9432);
    Node node4 = newTestNode("node4", "localhost4", Testing.N_UIDS[4]);
    Cluster cluster2 = newTestCluster("cluster2",
      newTestStripe("stripe1").addNodes(node1),
      newTestStripe("stripe2", Testing.S_UIDS[2]).addNodes(node2, node3, node4));
    assertClusterValidationFailsContainsMessage(
      "Stripe with name: stripe2 has 2 replica nodes: [node2, node3]. A stripe can have at most 1 replica node.",
      cluster2);
  }

  @Test
  public void testGoodDR_replicaClusterWithExtraNodesPerStripe() {
    // Replica node alongside normal nodes in same stripe
    Node node1 = newTestNode("node1", "localhost1", Testing.N_UIDS[1])
      .setReplica(true)
      .setRelayHostname("relay-host")
      .setRelayPort(9410)
      .setRelayGroupPort(9430);
    Node node2 = newTestNode("node2", "localhost2", Testing.N_UIDS[2]);
    Node node3 = newTestNode("node3", "localhost3", Testing.N_UIDS[3]);
    new ClusterValidator(newTestCluster("cluster1", newTestStripe("stripe1").addNodes(node1, node2, node3))).validate(ClusterState.ACTIVATED);

    // multiple stripes
    Node node4 = newTestNode("node4", "localhost4", Testing.N_UIDS[4])
      .setReplica(true)
      .setRelayHostname("relay-host2")
      .setRelayPort(9411)
      .setRelayGroupPort(9431);
    Cluster cluster2 = newTestCluster("cluster2",
      newTestStripe("stripe1").addNodes(node1, node2),
      newTestStripe("stripe2", Testing.S_UIDS[2]).addNodes(node3, node4));
    new ClusterValidator(cluster2).validate(ClusterState.ACTIVATED);
  }

  @Test
  public void testBadDR_relayAndReplicaInSameCluster() {
    Node replica = newTestNode("node1", "localhost1", Testing.N_UIDS[1])
      .setReplica(true)
      .setRelayHostname("relay-host")
      .setRelayPort(9410)
      .setRelayGroupPort(9430);
    Node relay = newTestNode("node2", "localhost2", Testing.N_UIDS[2])
      .setRelay(true)
      .setReplicaHostname("replica-host")
      .setReplicaPort(9410);

    // relay and replica in the same stripe
    assertClusterValidationFailsContainsMessage(
      "A cluster cannot have both relay and replica nodes. Relay nodes: [node2]. Replica nodes: [node1]",
      newTestCluster("cluster1", newTestStripe("stripe1").addNodes(replica, relay)));

    // relay and replica in different stripes
    Node replica2 = newTestNode("node3", "localhost3", Testing.N_UIDS[3])
      .setReplica(true)
      .setRelayHostname("relay-host2")
      .setRelayPort(9411)
      .setRelayGroupPort(9431);
    assertClusterValidationFailsContainsMessage(
      "A cluster cannot have both relay and replica nodes. Relay nodes: [node2]. Replica nodes: [node1, node3]",
      newTestCluster("cluster1",
        newTestStripe("stripe1").addNodes(replica),
        newTestStripe("stripe2", Testing.S_UIDS[2]).addNodes(replica2, relay)));
  }

  @Test
  public void testBadDR_replicaClusterMissingReplicaNodeInSomeStripes() {
    // Stripe1 has a replica node but stripe2 has only a normal node — violates all-or-nothing per stripe
    Node node1 = newTestNode("node1", "localhost1")
      .setReplica(true)
      .setRelayHostname("relay-host")
      .setRelayPort(9410)
      .setRelayGroupPort(9430);
    Node node2 = newTestNode("node2", "localhost2", Testing.N_UIDS[2]);
    Cluster cluster = newTestCluster("cluster1",
      newTestStripe("stripe1").addNodes(node1),
      newTestStripe("stripe2", Testing.S_UIDS[2]).addNodes(node2));
    assertClusterValidationFailsContainsMessage(
      "If any stripe has a replica node, all stripes must have exactly 1 replica node. Stripes with a replica: [stripe1]. Stripes missing a replica: [stripe2]",
      cluster);
  }

  @Test
  public void testBadDR_replicaClusterWithRelayNode() {
    // Node with both relay=true and replica=true
    Node node1 = newTestNode("node1", "localhost1")
      .setRelay(true)
      .setReplica(true)
      .setReplicaHostname("replica-host")
      .setReplicaPort(9410);
    Cluster cluster = newTestCluster("cluster1", newTestStripe("stripe1").addNodes(node1));
    assertClusterValidationFailsContainsMessage(
      "Node with name: node1 has both relay and replica settings enabled",
      cluster);
  }


  @Test
  public void testBadDR_partialRelayConfigWithRelayDisabled() {
    // Partial relay config (only hostname) when relay is disabled
    Node node1 = newTestNode("node1", "localhost1")
      .setRelay(false)
      .setReplicaHostname("replica-host");
    assertClusterValidationFailsContainsMessage(
      "The relay setting is disabled for node with name: node1, properties: {replica-hostname=replica-host, replica-port=null} are partially configured",
      newTestCluster("cluster1", newTestStripe("stripe1").addNodes(node1)));

    Node node2 = newTestNode("node2", "localhost1")
      .setReplicaPort(9410);
    assertClusterValidationFailsContainsMessage(
      "The relay setting is disabled for node with name: node2, properties: {replica-hostname=null, replica-port=9410} are partially configured",
      newTestCluster("cluster1", newTestStripe("stripe1").addNodes(node2)));
  }

  @Test
  public void testBadDR_partialReplicaConfigWithReplicaDisabled() {
    // Partial replica config when node replica is not set
    Node node1 = newTestNode("node1", "localhost1")
      .setRelayHostname("relay-host")
      .setRelayPort(9410);
    assertClusterValidationFailsContainsMessage(
      "The replica setting is disabled for node with name: node1, " +
        "properties: {relay-hostname=relay-host, relay-port=9410, relay-group-port=null} are partially configured",
      newTestCluster("cluster1", newTestStripe("stripe1").addNodes(node1)));

    Node node2 = newTestNode("node2", "localhost1")
      .setRelayPort(9410);
    assertClusterValidationFailsContainsMessage(
      "The replica setting is disabled for node with name: node2, " +
        "properties: {relay-hostname=null, relay-port=9410, relay-group-port=null} are partially configured",
      newTestCluster("cluster1", newTestStripe("stripe1").addNodes(node2)));

    // Explicitly set node replica to false
    Node node3 = newTestNode("node3", "localhost3", Testing.N_UIDS[3])
      .setReplica(false)
      .setRelayHostname("relay-host")
      .setRelayGroupPort(9430);
    assertClusterValidationFailsContainsMessage(
      "The replica setting is disabled for node with name: node3, " +
        "properties: {relay-hostname=relay-host, relay-port=null, relay-group-port=9430} are partially configured",
      newTestCluster("cluster1", newTestStripe("stripe1").addNodes(node3)));
  }

  @Test
  public void testBadDR_partialRelayConfigWithReplicaNodeEnabled() {
    // Partial relay config on a node that also has replica=true
    Node node1 = newTestNode("node1", "localhost1")
      .setReplica(true)
      .setRelayHostname("relay-host")
      .setRelayPort(9410)
      .setRelayGroupPort(9430)
      .setReplicaHostname("replica-host");
    assertClusterValidationFailsContainsMessage(
      "The relay setting is disabled for node with name: node1, " +
        "properties: {replica-hostname=replica-host, replica-port=null} are partially configured",
      newTestCluster("cluster1", newTestStripe("stripe1").addNodes(node1)));
  }

  @Test
  public void testGoodDR_allPropertiesSetWithModeDisabled() {
    // All relay properties set even when relay is disabled
    Node node1 = newTestNode("node1", "localhost1")
      .setRelay(false)
      .setReplicaHostname("replica-host")
      .setReplicaPort(9410);
    new ClusterValidator(newTestCluster("cluster1", newTestStripe("stripe1").addNodes(node1))).validate(ClusterState.ACTIVATED);

    // All replica properties set even when node replica is disabled
    Node node2 = newTestNode("node2", "localhost2", Testing.N_UIDS[2])
      .setReplica(false)
      .setRelayHostname("relay-host")
      .setRelayPort(9410)
      .setRelayGroupPort(9430);
    new ClusterValidator(newTestCluster("cluster1", newTestStripe("stripe1").addNodes(node2))).validate(ClusterState.ACTIVATED);
  }

  private String generateAddress() {
    return random.nextInt(256) + "." + random.nextInt(256) + "." + random.nextInt(256) + "." + random.nextInt(256);
  }

  private void assertClusterValidationFails(String message, Cluster cluster) {
    assertThat(() -> new ClusterValidator(cluster).validate(ClusterState.ACTIVATED), is(throwing(instanceOf(MalformedClusterException.class)).andMessage(is(equalTo(message)))));
  }

  private void assertClusterValidationFailsContainsMessage(String message, Cluster cluster) {
    assertThat(() -> new ClusterValidator(cluster).validate(ClusterState.ACTIVATED), is(throwing(instanceOf(MalformedClusterException.class)).andMessage(is(containsString(message)))));
  }
}
