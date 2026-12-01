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

import org.terracotta.connection.Connection;
import org.terracotta.connection.ConnectionFactory;
import org.terracotta.connection.ConnectionPropertyNames;
import org.terracotta.connection.Diagnostics;

import java.net.InetSocketAddress;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static java.util.Collections.singletonList;

final class DiagnosticsRootStateAssert {

  private static final long TIMEOUT_MILLIS = 120_000L;
  private static final long POLL_INTERVAL_MILLIS = 100L;

  private DiagnosticsRootStateAssert() {
  }

  static void assertActiveCoordinator(InetSocketAddress address) throws Exception {
    waitForState(address, "ACTIVE-COORDINATOR");
  }

  static String readState(InetSocketAddress address) throws Exception {
    Properties props = new Properties();
    props.setProperty(ConnectionPropertyNames.CONNECTION_TYPE, "diagnostic");
    try (Connection connection = ConnectionFactory.connect(singletonList(address), props);
         Diagnostics diagnostics = connection.<Diagnostics, Object, Void>getEntityRef(Diagnostics.class, 1, "root").fetchEntity(null)) {
      return diagnostics.getState();
    }
  }

  static void waitForState(InetSocketAddress address, String expectedState) throws Exception {
    waitForAnyState(singletonList(address), expectedState);
  }

  static InetSocketAddress waitForAnyState(List<InetSocketAddress> addresses, String expectedState) throws Exception {
    Objects.requireNonNull(addresses, "addresses must not be null");
    if (addresses.isEmpty()) {
      throw new IllegalArgumentException("addresses must not be empty");
    }
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MILLIS);
    Map<InetSocketAddress, String> lastStates = new LinkedHashMap<>();
    Map<InetSocketAddress, Exception> lastFailures = new LinkedHashMap<>();
    while (true) {
      for (InetSocketAddress address : addresses) {
        try {
          String state = readState(address);
          lastStates.put(address, state);
          lastFailures.remove(address);
          if (expectedState.equals(state)) {
            return address;
          }
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw e;
        } catch (Exception e) {
          lastFailures.put(address, e);
        }
      }
      if (System.nanoTime() - deadline >= 0) {
        StringBuilder message = new StringBuilder("Timed out after ")
            .append(TIMEOUT_MILLIS)
            .append(" ms waiting for root diagnostics state <")
            .append(expectedState)
            .append("> across ")
            .append(addresses)
            .append(". Results:");
        for (InetSocketAddress address : addresses) {
          message.append("\n - ").append(address)
              .append(": last observed state <")
              .append(lastStates.get(address))
              .append(">");
          if (lastFailures.containsKey(address)) {
            message.append(", last transient failure: ").append(lastFailures.get(address));
          }
        }
        AssertionError timeoutError = new AssertionError(message.toString());
        for (Exception failure : lastFailures.values()) {
          timeoutError.addSuppressed(failure);
        }
        throw timeoutError;
      }
      Thread.sleep(POLL_INTERVAL_MILLIS);
    }
  }
}
