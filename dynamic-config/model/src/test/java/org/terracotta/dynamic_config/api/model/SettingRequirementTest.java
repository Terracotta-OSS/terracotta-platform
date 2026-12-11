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
package org.terracotta.dynamic_config.api.model;

import org.junit.Test;

import java.util.Set;
import java.util.stream.Stream;

import static java.util.stream.Collectors.toSet;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.terracotta.dynamic_config.api.model.ClusterState.ACTIVATED;
import static org.terracotta.dynamic_config.api.model.Requirement.NODE_LOCAL_VALIDATION;
import static org.terracotta.dynamic_config.api.model.Scope.NODE;
import static org.terracotta.dynamic_config.api.model.Setting.DATA_DIRS;
import static org.terracotta.dynamic_config.api.model.Setting.NODE_BACKUP_DIR;
import static org.terracotta.dynamic_config.api.model.Setting.NODE_LOG_DIR;
import static org.terracotta.dynamic_config.api.model.Setting.NODE_METADATA_DIR;
import static org.terracotta.dynamic_config.api.model.Setting.SECURITY_AUDIT_LOG_DIR;
import static org.terracotta.dynamic_config.api.model.Setting.SECURITY_DIR;
import static org.terracotta.dynamic_config.api.model.Setting.SECURITY_LOG_DIR;

public class SettingRequirementTest {

  @Test
  public void test_node_local_validation_settings() {
    Set<Setting> settings = Stream.of(Setting.values()).filter(setting -> setting.requires(NODE_LOCAL_VALIDATION)).collect(toSet());
    assertThat(settings, containsInAnyOrder(NODE_METADATA_DIR, NODE_LOG_DIR, NODE_BACKUP_DIR, DATA_DIRS, SECURITY_DIR, SECURITY_AUDIT_LOG_DIR, SECURITY_LOG_DIR));
  }

  @Test
  public void test_node_local_validation_only_on_node_settings() {
    Set<Setting> invalid = Stream.of(Setting.values())
        .filter(setting -> setting.requires(NODE_LOCAL_VALIDATION))
        .filter(setting -> !setting.isScope(NODE))
        .collect(toSet());
    assertThat(invalid, is(empty()));
  }

  @Test
  public void test_all_runtime_writable_node_directories_require_node_local_validation() {
    Set<Setting> missing = Stream.of(Setting.values())
        .filter(setting -> setting.isScope(NODE))
        .filter(setting -> setting.isWritableWhen(ACTIVATED))
        .filter(setting -> setting.toString().endsWith("-dir") || setting.toString().endsWith("-dirs"))
        .filter(setting -> !setting.requires(NODE_LOCAL_VALIDATION))
        .collect(toSet());
    assertThat(missing, is(empty()));
  }
}
