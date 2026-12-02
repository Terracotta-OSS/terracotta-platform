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
import org.junit.Ignore;
import org.junit.Test;
import org.terracotta.dynamic_config.test_support.ClusterDefinition;
import org.terracotta.dynamic_config.test_support.DynamicConfigIT;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.terracotta.angela.client.support.hamcrest.AngelaMatchers.successful;


@ClusterDefinition(nodesPerStripe = 3, autoActivate = true)
public class SetReplica1x3IT extends DynamicConfigIT {

  @Before
  public void before() throws Exception {
    waitForActive(1);
    waitForNPassives(1, 2);
  }

  @Test
  @Ignore("requires new core version")
  public void testSetReplicaOnActivatedCluster() {
    String replica = getNodeName(1, 1);
    assertThat(configTool("set", "-s", "localhost:" + getNodePort(),
      "-c", replica + ":replica=" + "true",
      "-c", replica + ":relay-hostname=" + "localhost",
      "-c", replica + ":relay-port=" + "1234",
      "-c", replica + ":relay-group-port=" + "5678"), is(successful()));
    waitForPassiveReplicaStart(1, 1);
    waitForDiagnostic(1, 2);
    waitForDiagnostic(1, 3);
  }
}
