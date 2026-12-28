/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package com.datastax.mgmtapi.resources.v1;

import com.datastax.mgmtapi.ManagementApplication;
import com.datastax.mgmtapi.resources.common.BaseResources;
import com.datastax.mgmtapi.resources.helpers.ResponseTools;
import com.datastax.mgmtapi.resources.models.ReplicationSetting;
import com.datastax.mgmtapi.resources.v1.models.CmsReconfigureRequest;
import com.datastax.mgmtapi.resources.v1.models.CmsStatusResponse;
import com.datastax.oss.driver.api.core.cql.Row;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;
import org.apache.commons.lang3.StringUtils;

/** Cluster Metadata Service (CMS) operations, needed to finish an upgrade to Cassandra 6.0. */
@Path("/api/v1/ops/cms")
public class CmsResources extends BaseResources {
  private static final String UNSUPPORTED_MESSAGE =
      "Cluster Metadata Service operations are only supported on Cassandra 6.0 or newer";

  public CmsResources(ManagementApplication application) {
    super(application);
  }

  @GET
  @Operation(
      summary = "Returns the state of the Cluster Metadata Service as this node sees it",
      operationId = "getCmsStatus")
  @Produces(MediaType.APPLICATION_JSON)
  @ApiResponse(
      responseCode = "200",
      description = "Cluster Metadata Service state",
      content =
          @Content(
              mediaType = MediaType.APPLICATION_JSON,
              schema = @Schema(implementation = CmsStatusResponse.class)))
  @ApiResponse(
      responseCode = "400",
      description = "Unsupported Cassandra version",
      content =
          @Content(
              mediaType = MediaType.TEXT_PLAIN,
              schema = @Schema(implementation = String.class),
              examples = @ExampleObject(value = UNSUPPORTED_MESSAGE)))
  public Response getStatus() {
    return handleCms(
        () -> {
          Row row =
              app.cqlService.executeCql(app.dbUnixSocketFile, "CALL NodeOps.getCmsStatus()").one();
          return Response.ok(toStatus(row), MediaType.APPLICATION_JSON).build();
        });
  }

  @POST
  @Path("/initialize")
  @Operation(
      summary =
          "Finishes the upgrade to Cassandra 6.0 by initializing the Cluster Metadata Service, with this node as its only member. Run it on one node after every node has been upgraded. This operation returns immediately with a job id.",
      operationId = "initializeCms")
  @Produces(MediaType.TEXT_PLAIN)
  @ApiResponse(
      responseCode = "202",
      description = "Job ID for successfully scheduled initialization",
      content =
          @Content(
              mediaType = MediaType.TEXT_PLAIN,
              schema = @Schema(implementation = String.class),
              examples = @ExampleObject(value = "34034d36-3c1e-4bdb-8a8f-f92291a64cb3")))
  @ApiResponse(responseCode = "400", description = "Unsupported Cassandra version")
  public Response initialize(
      @Parameter(
              description =
                  "Address of a node to leave out because it is down, can be repeated. Any metadata changes only that node knows about are lost.")
          @QueryParam("ignored_endpoint")
          List<String> ignoredEndpoints) {
    return handleCms(() -> submitJob("CALL NodeOps.initializeCms(?, ?)", ignoredEndpoints, true));
  }

  @POST
  @Path("/initialize/abort")
  @Operation(
      summary =
          "Clears an initialization which was interrupted, for example because its initiator died, so that it can be started again. This operation returns immediately with a job id.",
      operationId = "abortCmsInitialization")
  @Produces(MediaType.TEXT_PLAIN)
  @ApiResponse(
      responseCode = "202",
      description = "Job ID for successfully scheduled abort",
      content =
          @Content(
              mediaType = MediaType.TEXT_PLAIN,
              schema = @Schema(implementation = String.class),
              examples = @ExampleObject(value = "34034d36-3c1e-4bdb-8a8f-f92291a64cb3")))
  @ApiResponse(
      responseCode = "400",
      description = "Missing initiator or unsupported Cassandra version")
  public Response abortInitialization(
      @Parameter(
              required = true,
              description =
                  "Address of the node which started the initialization, as reported by the CMS status")
          @QueryParam("initiator")
          String initiator) {
    if (StringUtils.isBlank(initiator)) {
      return badRequest("initiator must be specified");
    }
    return handleCms(() -> submitJob("CALL NodeOps.abortCmsInitialization(?)", initiator));
  }

  @POST
  @Path("/reconfigure")
  @Operation(
      summary =
          "Changes the number of Cluster Metadata Service members in each datacenter. This operation returns immediately with a job id.",
      operationId = "reconfigureCms")
  @Consumes(MediaType.APPLICATION_JSON)
  @Produces(MediaType.TEXT_PLAIN)
  @ApiResponse(
      responseCode = "202",
      description = "Job ID for successfully scheduled reconfiguration",
      content =
          @Content(
              mediaType = MediaType.TEXT_PLAIN,
              schema = @Schema(implementation = String.class),
              examples = @ExampleObject(value = "34034d36-3c1e-4bdb-8a8f-f92291a64cb3")))
  @ApiResponse(responseCode = "400", description = "Invalid input or unsupported Cassandra version")
  public Response reconfigure(@RequestBody(required = true) CmsReconfigureRequest request) {
    if (request == null) {
      return emptyRequestBodyResponse();
    }
    if (request.replicationSettings == null || request.replicationSettings.isEmpty()) {
      return badRequest("replication_settings must be specified");
    }
    Map<String, Integer> replication = new HashMap<>();
    for (ReplicationSetting setting : request.replicationSettings) {
      if (setting == null || StringUtils.isBlank(setting.dcName)) {
        return badRequest("dc_name must be specified");
      }
      if (setting.replicationFactor < 1) {
        return badRequest("replication_factor must be at least 1");
      }
      if (replication.put(setting.dcName, setting.replicationFactor) != null) {
        return badRequest("dc_name " + setting.dcName + " is specified more than once");
      }
    }
    return handleCms(() -> submitJob("CALL NodeOps.reconfigureCms(?, ?)", replication, true));
  }

  @POST
  @Path("/reconfigure/resume")
  @Operation(
      summary =
          "Resumes an interrupted Cluster Metadata Service reconfiguration. This operation returns immediately with a job id.",
      operationId = "resumeCmsReconfiguration")
  @Produces(MediaType.TEXT_PLAIN)
  @ApiResponse(
      responseCode = "202",
      description = "Job ID for successfully scheduled resume",
      content =
          @Content(
              mediaType = MediaType.TEXT_PLAIN,
              schema = @Schema(implementation = String.class),
              examples = @ExampleObject(value = "34034d36-3c1e-4bdb-8a8f-f92291a64cb3")))
  @ApiResponse(responseCode = "400", description = "Unsupported Cassandra version")
  public Response resumeReconfiguration() {
    return handleCms(() -> submitJob("CALL NodeOps.resumeCmsReconfiguration(?)", true));
  }

  @POST
  @Path("/reconfigure/cancel")
  @Operation(
      summary =
          "Cancels an unfinished Cluster Metadata Service reconfiguration. With fewer than three members, the node being added must be up for this to succeed; otherwise it is retried until that node returns. This operation returns immediately with a job id.",
      operationId = "cancelCmsReconfiguration")
  @Produces(MediaType.TEXT_PLAIN)
  @ApiResponse(
      responseCode = "202",
      description = "Job ID for successfully scheduled cancellation",
      content =
          @Content(
              mediaType = MediaType.TEXT_PLAIN,
              schema = @Schema(implementation = String.class),
              examples = @ExampleObject(value = "34034d36-3c1e-4bdb-8a8f-f92291a64cb3")))
  @ApiResponse(responseCode = "400", description = "Unsupported Cassandra version")
  public Response cancelReconfiguration() {
    return handleCms(() -> submitJob("CALL NodeOps.cancelCmsReconfiguration()"));
  }

  private Response handleCms(Callable<Response> action) {
    return handle(
        () -> isCassandraVersionAtLeast(6) ? action.call() : badRequest(UNSUPPORTED_MESSAGE));
  }

  private Response submitJob(String query, Object... params) throws Exception {
    return Response.accepted(
            ResponseTools.getSingleRowStringResponse(
                app.dbUnixSocketFile, app.cqlService, query, params))
        .build();
  }

  private static Response badRequest(String message) {
    // The type is explicit because getStatus() otherwise only produces JSON
    return Response.status(Response.Status.BAD_REQUEST)
        .entity(message)
        .type(MediaType.TEXT_PLAIN)
        .build();
  }

  private static CmsStatusResponse toStatus(Row row) {
    List<CmsStatusResponse.Member> members =
        row.getMap("members", String.class, String.class).entrySet().stream()
            .map(member -> new CmsStatusResponse.Member(member.getKey(), member.getValue()))
            .collect(Collectors.toList());
    List<ReplicationSetting> replicationSettings =
        row.getMap("replication", String.class, Integer.class).entrySet().stream()
            .map(dc -> new ReplicationSetting(dc.getKey(), dc.getValue()))
            .collect(Collectors.toList());
    CmsStatusResponse.Reconfiguration reconfiguration =
        row.getBoolean("reconfiguring")
            ? new CmsStatusResponse.Reconfiguration(
                row.getString("reconfigurationActive"),
                row.getList("reconfigurationAdditions", String.class),
                row.getList("reconfigurationRemovals", String.class))
            : null;
    return new CmsStatusResponse(
        row.getString("serviceState"),
        row.getString("cmsId"),
        members,
        replicationSettings,
        row.getBoolean("member"),
        row.getBoolean("needsReconfiguration"),
        row.getBoolean("migrating"),
        row.getString("initiator"),
        row.getLong("epoch"),
        row.getInt("localPending"),
        row.getBoolean("commitsPaused"),
        reconfiguration);
  }
}
