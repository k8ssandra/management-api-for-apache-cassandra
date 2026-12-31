/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package io.k8ssandra.metrics.builder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.codahale.metrics.Gauge;
import com.google.common.collect.ImmutableMap;
import io.k8ssandra.metrics.builder.relabel.RelabelSpec;
import io.k8ssandra.metrics.config.ConfigReader;
import io.k8ssandra.metrics.config.Configuration;
import io.prometheus.client.Collector.MetricFamilySamples.Sample;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Before;
import org.junit.Test;

/** Uses the default rules, since they define the exported labels. */
public class CollectionGaugeTest {
  private static final String PREFIX = "org.apache.cassandra.metrics.";
  private static final String PENDING_TASKS = PREFIX + "Compaction.PendingTasksByTableName";
  private static final String CONNECTIONS = PREFIX + "Client.Connections";
  private static final String TABLE_GAUGE = PREFIX + "Table.PendingFlushes.";

  private static final Map<String, Map<String, Integer>> PENDING =
      ImmutableMap.of(
          "shop", ImmutableMap.of("orders", 3, "customers", 1),
          "system", ImmutableMap.of("local", 5));

  private final ConcurrentHashMap<String, RefreshableMetricFamilySamples> families =
      new ConcurrentHashMap<>();

  @Before
  public void useDefaultConfig() {
    System.clearProperty(ConfigReader.CONFIG_PATH_PROPERTY);
  }

  @Test
  public void exportsNestedMap() throws Exception {
    register(PENDING_TASKS, () -> PENDING);

    assertEquals(
        ImmutableMap.of(
            labels("keyspace", "shop", "table", "orders"), 3.0,
            labels("keyspace", "shop", "table", "customers"), 1.0,
            labels("keyspace", "system", "table", "local"), 5.0),
        samples("compaction_pending_tasks_by_table_name"));
  }

  @Test
  public void exportsHcdCompactionGauges() throws Exception {
    register(
        PREFIX + "Compaction.WriteAmplificationByTableName",
        () -> ImmutableMap.of("shop", ImmutableMap.of("orders", 2.5)));
    register(
        PREFIX + "Compaction.MaxOverlapsMap",
        () ->
            ImmutableMap.of(
                "shop",
                ImmutableMap.of(
                    "orders", ImmutableMap.of("all", "3 (per shard: [1, 3])", "REPAIRED-L0", "2"),
                    "broken", ImmutableMap.of("all", "unknown"))));

    assertEquals(
        ImmutableMap.of(labels("keyspace", "shop", "table", "orders"), 2.5),
        samples("compaction_write_amplification_by_table_name"));
    assertEquals(
        ImmutableMap.of(
            labels("keyspace", "shop", "table", "orders", "region", "all"), 3.0,
            labels("keyspace", "shop", "table", "orders", "region", "REPAIRED-L0"), 2.0),
        samples("compaction_max_overlaps_map"));
  }

  /** Cassandra uses null as the user of the connections which aren't authenticated yet. */
  @Test
  public void exportsClientsByUser() throws Exception {
    Map<String, Integer> clients = new HashMap<>();
    clients.put("CN=alice,OU=Users", 3);
    clients.put("bob@example", 2);
    clients.put(null, 1);
    // DSE 6.8 uses the lower case name
    register(PREFIX + "Client.connectedNativeClientsByUser", () -> clients);

    assertEquals(
        ImmutableMap.of(
            labels("user", "CN=alice,OU=Users"), 3.0,
            labels("user", "bob@example"), 2.0,
            labels("user", ""), 1.0),
        samples("client_connected_native_clients_by_user"));
  }

  @Test
  public void countsConnectionsWithSameLabels() throws Exception {
    register(CONNECTIONS, () -> connections());

    assertEquals(
        ImmutableMap.of(
            connectionLabels("alice", "java", "shop"), 2.0, connectionLabels("bob", "go", ""), 1.0),
        samples("client_connections"));
  }

  @Test
  public void countsClientsByProtocolVersion() throws Exception {
    register(
        PREFIX + "Client.ClientsByProtocolVersion",
        () ->
            Arrays.asList(
                ImmutableMap.of(
                    "inetAddress", "/10.0.0.1", "protocolVersion", "5/v5", "lastSeenTime", "1"),
                ImmutableMap.of(
                    "inetAddress", "/10.0.0.2", "protocolVersion", "5/v5", "lastSeenTime", "2")));

    assertEquals(
        ImmutableMap.of(labels("protocol_version", "5/v5"), 2.0),
        samples("client_clients_by_protocol_version"));
  }

  /** Custom rules have to give the same result as with the metrics which have the table in name. */
  @Test
  public void customRulesApplyLikeInTableMetrics() throws Exception {
    List<RelabelSpec> rules =
        Arrays.asList(
            rule("keyspace", "(.+)", "replace", "ks", "$1"),
            rule("keyspace", "system", "drop", null, null),
            rule("table", "orders", "keep", null, null));
    RelabelSpec[] custom = rules.toArray(new RelabelSpec[0]);
    register(PENDING_TASKS, () -> PENDING, custom);
    register(TABLE_GAUGE + "shop.orders", () -> 3, custom);
    register(TABLE_GAUGE + "shop.customers", () -> 1, custom);
    register(TABLE_GAUGE + "system.local", () -> 5, custom);

    Map<Map<String, String>, Double> expected =
        ImmutableMap.of(labels("keyspace", "shop", "table", "orders", "ks", "shop"), 3.0);
    assertEquals(expected, samples("table_pending_flushes"));
    assertEquals(expected, samples("compaction_pending_tasks_by_table_name"));
  }

  @Test
  public void entriesAreSummedWhenRuleRemovesLabel() throws Exception {
    register(
        PENDING_TASKS,
        () -> PENDING,
        rule("__origname__", ".*PendingTasksByTableName", "replace", "table", ""));

    assertEquals(
        ImmutableMap.of(
            labels("keyspace", "shop", "table", ""), 4.0,
            labels("keyspace", "system", "table", ""), 5.0),
        samples("compaction_pending_tasks_by_table_name"));
  }

  @Test
  public void gaugeCanBeRenamed() throws Exception {
    register(
        PENDING_TASKS,
        () -> PENDING,
        rule("__origname__", ".*PendingTasksByTableName", "replace", "__name__", "pending"));

    assertEquals(Collections.singleton("pending"), families.keySet());
    families.get("pending").refreshSamples();
    assertEquals(3, families.get("pending").samples.size());
    families.get("pending").samples.forEach(s -> assertEquals("pending", s.name));
  }

  /** The value of the dropped gauge should not be calculated in the scrapes. */
  @Test
  public void gaugeDroppedByNameIsNotRegistered() throws Exception {
    register(
        PENDING_TASKS,
        () -> PENDING,
        rule("__name__", ".*pending_tasks_by_table_name", "drop", null, null));

    assertTrue(families.isEmpty());
  }

  @Test
  public void unsupportedGaugesHaveNoSamples() throws Exception {
    register(PREFIX + "Client.SomeFutureMap", () -> ImmutableMap.of("key", 1));
    register(PREFIX + "Compaction.AggregateCompactions", () -> Arrays.asList(new Object()));

    assertTrue(samples("client_some_future_map").isEmpty());
    assertTrue(samples("compaction_aggregate_compactions").isEmpty());
  }

  @Test
  public void followsChangesBetweenScrapes() throws Exception {
    Map<String, Integer> clients = new HashMap<>();
    register(PREFIX + "Client.ConnectedNativeClientsByUser", () -> clients);
    assertTrue(samples("client_connected_native_clients_by_user").isEmpty());

    clients.put("alice", 1);
    assertEquals(
        ImmutableMap.of(labels("user", "alice"), 1.0),
        samples("client_connected_native_clients_by_user"));

    clients.put("alice", 2);
    assertEquals(
        ImmutableMap.of(labels("user", "alice"), 2.0),
        samples("client_connected_native_clients_by_user"));

    clients.clear();
    assertTrue(samples("client_connected_native_clients_by_user").isEmpty());
  }

  @Test
  public void readsValueOnceWhenRegistering() throws Exception {
    AtomicInteger reads = new AtomicInteger();
    register(TABLE_GAUGE + "shop.orders", reads::incrementAndGet);
    assertEquals(1, reads.get());
  }

  private void register(String name, Gauge<?> gauge, RelabelSpec... customRules) throws Exception {
    Configuration config = ConfigReader.readConfig();
    config.getRelabels().addAll(Arrays.asList(customRules));
    new CassandraMetricRegistryListener(families, config).onGaugeAdded(name, gauge);
  }

  private static RelabelSpec rule(
      String sourceLabel, String regex, String action, String targetLabel, String replacement) {
    return new RelabelSpec(
        Collections.singletonList(sourceLabel), "@", regex, action, targetLabel, replacement);
  }

  /** Returns the value of each sample by its labels, without the common ones. */
  private Map<Map<String, String>, Double> samples(String name) {
    RefreshableMetricFamilySamples family = families.get("org_apache_cassandra_metrics_" + name);
    family.refreshSamples();
    Map<Map<String, String>, Double> values = new HashMap<>();
    for (Sample sample : family.samples) {
      assertEquals(
          "Duplicate label names",
          sample.labelNames.size(),
          new HashSet<>(sample.labelNames).size());
      List<String> common = new ArrayList<>(CassandraMetricsTools.DEFAULT_LABEL_NAMES);
      assertTrue(sample.labelNames.containsAll(common));
      common.addAll(Arrays.asList("pod_name", "node_name"));
      Map<String, String> labels = new HashMap<>();
      for (int i = 0; i < sample.labelNames.size(); i++) {
        if (!common.contains(sample.labelNames.get(i))) {
          labels.put(sample.labelNames.get(i), sample.labelValues.get(i));
        }
      }
      assertEquals("Duplicate sample", null, values.put(labels, sample.value));
    }
    return values;
  }

  private static Map<String, String> labels(String... namesAndValues) {
    Map<String, String> labels = new HashMap<>();
    for (int i = 0; i < namesAndValues.length; i += 2) {
      labels.put(namesAndValues[i], namesAndValues[i + 1]);
    }
    return labels;
  }

  private static List<Map<String, String>> connections() {
    return Arrays.asList(
        connection("/10.0.0.1:50001", "alice", "java", "shop", "12"),
        connection("/10.0.0.2:50002", "alice", "java", "shop", "7"),
        connection("/10.0.0.3:50003", "bob", "go", "", "5"));
  }

  private static Map<String, String> connection(
      String address, String user, String driver, String keyspace, String requests) {
    return ImmutableMap.<String, String>builder()
        .put("address", address)
        .put("user", user)
        .put("version", "5")
        .put("clientOptions", "DRIVER_VERSION=4.15.0")
        .put("driverName", driver)
        .put("driverVersion", "4.15.0")
        .put("requests", requests)
        .put("keyspace", keyspace)
        .put("ssl", "false")
        .put("cipher", "undefined")
        .put("protocol", "undefined")
        .build();
  }

  private static Map<String, String> connectionLabels(String user, String driver, String keyspace) {
    return labels(
        "user",
        user,
        "driver_name",
        driver,
        "driver_version",
        "4.15.0",
        "protocol_version",
        "5",
        "keyspace",
        keyspace,
        "ssl",
        "false");
  }
}
