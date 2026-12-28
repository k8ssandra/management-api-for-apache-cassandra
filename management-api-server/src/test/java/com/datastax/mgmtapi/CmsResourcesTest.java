/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package com.datastax.mgmtapi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datastax.oss.driver.api.core.cql.ResultSet;
import com.datastax.oss.driver.api.core.cql.Row;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.collect.ImmutableMap;
import java.util.Arrays;
import java.util.Collections;
import org.apache.http.HttpStatus;
import org.jboss.resteasy.mock.MockHttpRequest;
import org.jboss.resteasy.mock.MockHttpResponse;
import org.junit.Before;
import org.junit.Test;

public class CmsResourcesTest {
  private static final String PATH = "/api/v1/ops/cms";
  private static final String JOB_ID = "34034d36-3c1e-4bdb-8a8f-f92291a64cb3";

  private K8OperatorResourcesTest.Context context;
  private CqlService cqlService;

  @Before
  public void setUp() throws Exception {
    context = K8OperatorResourcesTest.setup();
    cqlService = context.cqlService;
    mockReleaseVersion("6.0-alpha3-SNAPSHOT");
  }

  @Test
  public void returnsStatus() throws Exception {
    Row row = mockStatus();
    when(row.getString("serviceState")).thenReturn("LOCAL");
    when(row.getMap("members", String.class, String.class))
        .thenReturn(ImmutableMap.of("1", "10.0.0.1:7000"));
    when(row.getMap("replication", String.class, Integer.class))
        .thenReturn(ImmutableMap.of("dc1", 3));
    when(row.getBoolean("member")).thenReturn(true);
    when(row.getLong("epoch")).thenReturn(42L);

    MockHttpResponse response = context.invoke(MockHttpRequest.get(PATH));

    assertEquals(HttpStatus.SC_OK, response.getStatus());
    JsonNode status = new ObjectMapper().readTree(response.getContentAsString());
    assertEquals("LOCAL", status.get("service_state").asText());
    assertEquals("1", status.at("/members/0/node_id").asText());
    assertEquals("10.0.0.1:7000", status.at("/members/0/address").asText());
    assertEquals("dc1", status.at("/replication_settings/0/dc_name").asText());
    assertEquals(3, status.at("/replication_settings/0/replication_factor").asInt());
    assertTrue(status.get("is_member").asBoolean());
    assertEquals(42L, status.get("epoch").asLong());
    assertFalse(status.has("reconfiguration"));
    assertFalse(status.has("initiator"));
  }

  @Test
  public void returnsUnfinishedReconfiguration() throws Exception {
    Row row = mockStatus();
    when(row.getBoolean("reconfiguring")).thenReturn(true);
    when(row.getString("reconfigurationActive")).thenReturn("10.0.0.2:7000");
    when(row.getList("reconfigurationAdditions", String.class))
        .thenReturn(Arrays.asList("10.0.0.3:7000"));

    MockHttpResponse response = context.invoke(MockHttpRequest.get(PATH));

    JsonNode reconfiguration =
        new ObjectMapper().readTree(response.getContentAsString()).get("reconfiguration");
    assertEquals("10.0.0.2:7000", reconfiguration.get("active").asText());
    assertEquals("10.0.0.3:7000", reconfiguration.at("/additions/0").asText());
    assertEquals(0, reconfiguration.get("removals").size());
  }

  @Test
  public void initializes() throws Exception {
    mockJob("CALL NodeOps.initializeCms(?, ?)");

    MockHttpResponse response = context.invoke(MockHttpRequest.post(PATH + "/initialize"));

    assertEquals(HttpStatus.SC_ACCEPTED, response.getStatus());
    assertEquals(JOB_ID, response.getContentAsString());
    verify(cqlService)
        .executePreparedStatement(
            any(), eq("CALL NodeOps.initializeCms(?, ?)"), eq(Collections.emptyList()), eq(true));
  }

  @Test
  public void initializesWithIgnoredEndpoints() throws Exception {
    mockJob("CALL NodeOps.initializeCms(?, ?)");

    MockHttpResponse response =
        context.invoke(
            MockHttpRequest.post(
                PATH + "/initialize?ignored_endpoint=10.0.0.1&ignored_endpoint=10.0.0.2"));

    assertEquals(HttpStatus.SC_ACCEPTED, response.getStatus());
    verify(cqlService)
        .executePreparedStatement(
            any(),
            eq("CALL NodeOps.initializeCms(?, ?)"),
            eq(Arrays.asList("10.0.0.1", "10.0.0.2")),
            eq(true));
  }

  @Test
  public void abortsInitialization() throws Exception {
    mockJob("CALL NodeOps.abortCmsInitialization(?)");

    MockHttpResponse response =
        context.invoke(MockHttpRequest.post(PATH + "/initialize/abort?initiator=10.0.0.1:7000"));

    assertEquals(HttpStatus.SC_ACCEPTED, response.getStatus());
    assertEquals(JOB_ID, response.getContentAsString());
    verify(cqlService)
        .executePreparedStatement(
            any(), eq("CALL NodeOps.abortCmsInitialization(?)"), eq("10.0.0.1:7000"));
  }

  @Test
  public void abortRequiresInitiator() throws Exception {
    assertBadRequest(
        "initiator must be specified",
        context.invoke(MockHttpRequest.post(PATH + "/initialize/abort")));
  }

  @Test
  public void reconfigures() throws Exception {
    mockJob("CALL NodeOps.reconfigureCms(?, ?)");

    MockHttpResponse response =
        post(
            "/reconfigure",
            "{\"replication_settings\":[{\"dc_name\":\"dc1\",\"replication_factor\":3},"
                + "{\"dc_name\":\"dc2\",\"replication_factor\":1}]}");

    assertEquals(HttpStatus.SC_ACCEPTED, response.getStatus());
    assertEquals(JOB_ID, response.getContentAsString());
    verify(cqlService)
        .executePreparedStatement(
            any(),
            eq("CALL NodeOps.reconfigureCms(?, ?)"),
            eq(ImmutableMap.of("dc1", 3, "dc2", 1)),
            eq(true));
  }

  @Test
  public void reconfigureRejectsInvalidInput() throws Exception {
    assertBadRequest("Request body is empty", post("/reconfigure", ""));
    assertBadRequest("replication_settings must be specified", post("/reconfigure", "{}"));
    assertBadRequest(
        "replication_settings must be specified",
        post("/reconfigure", "{\"replication_settings\":[]}"));
    assertBadRequest(
        "dc_name must be specified",
        post("/reconfigure", "{\"replication_settings\":[{\"replication_factor\":3}]}"));
    assertBadRequest(
        "replication_factor must be at least 1",
        post("/reconfigure", "{\"replication_settings\":[{\"dc_name\":\"dc1\"}]}"));
    assertBadRequest(
        "dc_name dc1 is specified more than once",
        post(
            "/reconfigure",
            "{\"replication_settings\":[{\"dc_name\":\"dc1\",\"replication_factor\":3},"
                + "{\"dc_name\":\"dc1\",\"replication_factor\":1}]}"));
  }

  @Test
  public void resumesReconfiguration() throws Exception {
    mockJob("CALL NodeOps.resumeCmsReconfiguration(?)");

    MockHttpResponse response = context.invoke(MockHttpRequest.post(PATH + "/reconfigure/resume"));

    assertEquals(HttpStatus.SC_ACCEPTED, response.getStatus());
    assertEquals(JOB_ID, response.getContentAsString());
  }

  @Test
  public void cancelsReconfiguration() throws Exception {
    mockJob("CALL NodeOps.cancelCmsReconfiguration()");

    MockHttpResponse response = context.invoke(MockHttpRequest.post(PATH + "/reconfigure/cancel"));

    assertEquals(HttpStatus.SC_ACCEPTED, response.getStatus());
    assertEquals(JOB_ID, response.getContentAsString());
  }

  @Test
  public void rejectsOlderCassandra() throws Exception {
    mockReleaseVersion("5.0.9");
    String message =
        "Cluster Metadata Service operations are only supported on Cassandra 6.0 or newer";

    assertBadRequest(message, context.invoke(MockHttpRequest.get(PATH)));
    assertBadRequest(message, context.invoke(MockHttpRequest.post(PATH + "/initialize")));
    assertBadRequest(
        message, context.invoke(MockHttpRequest.post(PATH + "/initialize/abort?initiator=a")));
    assertBadRequest(
        message,
        post(
            "/reconfigure",
            "{\"replication_settings\":[{\"dc_name\":\"dc1\",\"replication_factor\":3}]}"));
    assertBadRequest(message, context.invoke(MockHttpRequest.post(PATH + "/reconfigure/resume")));
    assertBadRequest(message, context.invoke(MockHttpRequest.post(PATH + "/reconfigure/cancel")));
    verify(cqlService, never()).executePreparedStatement(any(), any(), any());
  }

  private MockHttpResponse post(String path, String body) throws Exception {
    return context.invoke(
        MockHttpRequest.post(PATH + path).contentType("application/json").content(body.getBytes()));
  }

  private static void assertBadRequest(String message, MockHttpResponse response) throws Exception {
    assertEquals(HttpStatus.SC_BAD_REQUEST, response.getStatus());
    assertEquals(message, response.getContentAsString());
  }

  private void mockReleaseVersion(String releaseVersion) throws Exception {
    Row row = mock(Row.class);
    when(row.getString(0)).thenReturn(releaseVersion);
    ResultSet resultSet = resultSetOf(row);
    when(cqlService.executeCql(any(), eq("CALL NodeOps.getReleaseVersion()")))
        .thenReturn(resultSet);
  }

  private Row mockStatus() throws Exception {
    Row row = mock(Row.class);
    ResultSet resultSet = resultSetOf(row);
    when(cqlService.executeCql(any(), eq("CALL NodeOps.getCmsStatus()"))).thenReturn(resultSet);
    return row;
  }

  private void mockJob(String query) throws Exception {
    Row row = mock(Row.class);
    when(row.getString(0)).thenReturn(JOB_ID);
    ResultSet resultSet = resultSetOf(row);
    when(cqlService.executeCql(any(), eq(query))).thenReturn(resultSet);
    when(cqlService.executePreparedStatement(any(), eq(query), any())).thenReturn(resultSet);
    when(cqlService.executePreparedStatement(any(), eq(query), any(), any())).thenReturn(resultSet);
  }

  private static ResultSet resultSetOf(Row row) {
    ResultSet resultSet = mock(ResultSet.class);
    when(resultSet.one()).thenReturn(row);
    return resultSet;
  }
}
