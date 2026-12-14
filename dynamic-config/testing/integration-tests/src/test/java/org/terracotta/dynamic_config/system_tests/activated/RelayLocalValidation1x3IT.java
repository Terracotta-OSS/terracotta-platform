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
package org.terracotta.dynamic_config.system_tests.activated;

import org.junit.Before;
import org.junit.Test;
import org.terracotta.dynamic_config.api.model.LockContext;
import org.terracotta.dynamic_config.test_support.ClusterDefinition;
import org.terracotta.dynamic_config.test_support.DynamicConfigIT;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.terracotta.angela.client.support.hamcrest.AngelaMatchers.containsOutput;
import static org.terracotta.angela.client.support.hamcrest.AngelaMatchers.successful;

@ClusterDefinition(nodesPerStripe = 3)
public class RelayLocalValidation1x3IT extends DynamicConfigIT {
  private static final Duration WAIT_UNTIL = Duration.ofMinutes(5);

  private Path notADirectory;

  @Before
  public void setup() throws Exception {
    assertThat(configTool("attach", "-d", "localhost:" + getNodePort(1, 1), "-s", "localhost:" + getNodePort(1, 2)), is(successful()));
    assertThat(configTool("attach", "-d", "localhost:" + getNodePort(1, 1), "-s", "localhost:" + getNodePort(1, 3)), is(successful()));
    assertThat(configTool("set", "-s", "localhost:" + getNodePort(), "-c", "stripe.1.node.3.relay=true", "-c", "stripe.1.node.3.replica-hostname=localhost", "-c", "stripe.1.node.3.replica-port=9410"), is(successful()));

    activateCluster();
    waitForActive(1);
    waitForNPassives(1, 1);
    waitForPassiveRelay(1, 3);

    // a log-dir pointing to a regular file is rejected by the node validating it ("exists, but is not a directory")
    notADirectory = Files.createFile(getBaseDir().resolve("not-a-directory"));
  }

  @Test
  public void testInvalidRelayLogDirIsRejectedAtAnyLevel() {
    // node level
    assertRejectedByRelay(getNodeName(1, 3) + ":log-dir=" + notADirectory);
    // stripe level
    assertRejectedByRelay("stripe.1.log-dir=" + notADirectory);
    // cluster level
    assertRejectedByRelay("log-dir=" + notADirectory);
  }

  @Test
  public void testValidRelayLogDirIsApplied() {
    Path logDir = getBaseDir().resolve("relay-logs");

    assertThat(configTool("set", "-s", "localhost:" + getNodePort(), "-c", getNodeName(1, 3) + ":log-dir=" + logDir),
      allOf(is(successful()), containsOutput("Performing automatic restart of relay nodes")));

    waitForPassiveRelay(1, 3);
    waitUntil(() -> configTool("get", "-s", "localhost:" + getNodePort(1, 3), "-c", getNodeName(1, 3) + ":log-dir"),
      allOf(successful(), containsOutput(logDir.toString())), WAIT_UNTIL);
  }

  @Test
  public void testMixedChangeIsRejectedAsAWholeWhenRelayRejects() {
    Path activeLogDir = getBaseDir().resolve("active-logs");

    assertThat(configTool("set", "-s", "localhost:" + getNodePort(),
        "-c", getNodeName(1, 1) + ":log-dir=" + activeLogDir,
        "-c", getNodeName(1, 3) + ":log-dir=" + notADirectory),
      allOf(not(successful()),
        containsOutput("rejected by relay node(s)"),
        containsOutput("exists, but is not a directory")));

    // nothing was committed, not even the change targeting the active node
    assertThat(configTool("get", "-s", "localhost:" + getNodePort(), "-c", getNodeName(1, 1) + ":log-dir"),
      allOf(successful(), not(containsOutput(activeLogDir.toString()))));
  }

  @Test
  public void testUnreachableRelayRequiresForce() {
    Path logDir = getBaseDir().resolve("relay-logs");
    stopNode(1, 3);
    waitForStopped(1, 3);

    assertThat(configTool("set", "-s", "localhost:" + getNodePort(), "-c", getNodeName(1, 3) + ":log-dir=" + logDir),
      allOf(not(successful()),
        containsOutput("could not be asked to"),
        containsOutput("node is not reachable")));

    // with -force
    assertThat(configTool("set", "-connect-to", "localhost:" + getNodePort(), "-setting", getNodeName(1, 3) + ":log-dir=" + logDir, "-force"),
      allOf(is(successful()), containsOutput("The change was not validated on relay node(s):")));

    // the relay node syncs the change when it restarts
    startNode(1, 3);
    waitForPassiveRelay(1, 3);
    waitUntil(() -> configTool("get", "-s", "localhost:" + getNodePort(1, 3), "-c", getNodeName(1, 3) + ":log-dir"),
      allOf(successful(), containsOutput(logDir.toString())), WAIT_UNTIL);
  }

  @Test
  public void testRelayValidatesChangeWhenConfigIsLocked() {
    // relay nodes do not receive the lock and unlock changes: the validation must not check the lock
    LockContext lockContext = new LockContext(UUID.randomUUID().toString(), "owner", "my-tag");
    assertThat(configTool("lock-config", "-s", "localhost:" + getNodePort(), "--lock-context", lockContext.toString()), is(successful()));

    // lock token not required as relay can have stale lock
    assertThat(configTool("set", "-s", "localhost:" + getNodePort(), "-c", getNodeName(1, 3) + ":log-dir=" + notADirectory),
      allOf(not(successful()),
        containsOutput("rejected by relay node(s)"),
        containsOutput("exists, but is not a directory")));

    Path logDir = getBaseDir().resolve("relay-logs");
    // valid change on any node fails without lock token
    assertThat(configTool("set", "-s", "localhost:" + getNodePort(), "-c", getNodeName(1, 3) + ":log-dir=" + logDir),
      allOf(not(successful()),
        containsOutput("changes are not allowed as config is locked")));

    // lock token required
    assertThat(configTool("--lock-token", lockContext.getToken(), "set", "-s", "localhost:" + getNodePort(), "-c", getNodeName(1, 3) + ":log-dir=" + logDir),
      is(successful()));
    // the relay node is automatically restarted to sync the change
    waitUntil(() -> configTool("get", "-s", "localhost:" + getNodePort(1, 3), "-c", getNodeName(1, 3) + ":log-dir"),
      allOf(successful(), containsOutput(logDir.toString())), WAIT_UNTIL);
    waitForPassiveRelay(1, 3);
    waitUntil(() -> configTool("--lock-token", lockContext.getToken(), "unlock-config", "-s", "localhost:" + getNodePort()),
      is(successful()), WAIT_UNTIL);
  }

  private void assertRejectedByRelay(String setting) {
    assertThat(configTool("set", "-s", "localhost:" + getNodePort(), "-c", setting),
      allOf(not(successful()),
        containsOutput("rejected by relay node(s)"),
        containsOutput("exists, but is not a directory")));

    // nothing was committed
    assertThat(configTool("get", "-s", "localhost:" + getNodePort(), "-c", getNodeName(1, 3) + ":log-dir"),
      allOf(successful(), not(containsOutput(notADirectory.toString()))));

    // and the relay node is still running
    waitForPassiveRelay(1, 3);
  }
}
