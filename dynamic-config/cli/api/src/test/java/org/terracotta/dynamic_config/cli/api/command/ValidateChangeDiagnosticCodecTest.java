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

import org.junit.Test;
import org.terracotta.diagnostic.common.DiagnosticRequest;
import org.terracotta.diagnostic.common.JsonDiagnosticCodec;
import org.terracotta.dynamic_config.api.json.DynamicConfigJsonModule;
import org.terracotta.dynamic_config.api.model.nomad.Applicability;
import org.terracotta.dynamic_config.api.model.nomad.DynamicConfigNomadChange;
import org.terracotta.dynamic_config.api.model.nomad.MultiSettingNomadChange;
import org.terracotta.dynamic_config.api.model.nomad.SettingNomadChange;
import org.terracotta.dynamic_config.api.service.DynamicConfigService;
import org.terracotta.json.DefaultJsonFactory;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.terracotta.dynamic_config.api.model.Setting.NODE_LOG_DIR;
import static org.terracotta.dynamic_config.api.model.Testing.N_UIDS;

public class ValidateChangeDiagnosticCodecTest {

  private final JsonDiagnosticCodec codec = new JsonDiagnosticCodec(new DefaultJsonFactory().withModule(new DynamicConfigJsonModule()));

  @Test
  public void test_request_with_multi_setting_change() throws Exception {
    DynamicConfigNomadChange change = new MultiSettingNomadChange(SettingNomadChange.set(Applicability.node(N_UIDS[1]), NODE_LOG_DIR, "logs"));

    DiagnosticRequest request = new DiagnosticRequest(DynamicConfigService.class, "validateChange", change);
    DiagnosticRequest parsed = codec.deserialize(codec.serialize(request), DiagnosticRequest.class);

    assertThat(parsed.getArguments().length, is(1));
    assertThat(parsed.getArguments()[0], is(equalTo(change)));
  }
}
