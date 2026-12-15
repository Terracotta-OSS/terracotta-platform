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
package org.terracotta.dynamic_config.system_tests.performance;

import org.terracotta.angela.common.TerracottaCommandLineEnvironment;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Server JVM environment for the Angela performance comparison tests.
 * Gives every Angela server process a fixed 512 MB heap, matching Galvan's
 * {@code withServerHeap(512)}, while preserving all other default JVM options.
 */
final class AngelaPerformanceServerEnvironment {

  private AngelaPerformanceServerEnvironment() {
  }

  static TerracottaCommandLineEnvironment serverHeap512() {
    Set<String> opts = new LinkedHashSet<>(TerracottaCommandLineEnvironment.DEFAULT.getJavaOpts());
    opts.removeIf(opt -> opt.startsWith("-Xms") || opt.startsWith("-Xmx"));
    opts.add("-Xms512m");
    opts.add("-Xmx512m");
    return TerracottaCommandLineEnvironment.DEFAULT.withJavaOpts(opts.toArray(new String[0]));
  }
}
