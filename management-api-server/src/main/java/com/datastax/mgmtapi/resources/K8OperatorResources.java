/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package com.datastax.mgmtapi.resources;

import static com.datastax.mgmtapi.ManagementApplication.STATE.STARTED;

import com.datastax.mgmtapi.ManagementApplication;
import com.datastax.mgmtapi.UnixCmds;
import com.datastax.mgmtapi.resources.common.BaseResources;
import com.datastax.mgmtapi.resources.helpers.ResponseTools;
import com.datastax.mgmtapi.resources.models.Job;
import com.datastax.oss.driver.api.core.cql.ResultSet;
import com.datastax.oss.driver.api.core.cql.Row;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Path("/api/v0")
public class K8OperatorResources extends BaseResources {
  private static final Logger logger = LoggerFactory.getLogger(K8OperatorResources.class);

  private static final ObjectMapper jsonMapper = new ObjectMapper();

  private boolean bootStrapped = false;

  public K8OperatorResources(ManagementApplication application) {
    super(application);
  }

  @GET
  @Path("/probes/liveness")
  @Operation(summary = "Indicates whether this service is running", operationId = "checkLiveness")
  @Produces(MediaType.TEXT_PLAIN)
  @ApiResponse(
      responseCode = "200",
      description = "Service is running",
      content =
          @Content(
              mediaType = MediaType.TEXT_PLAIN,
              schema = @Schema(implementation = String.class),
              examples = @ExampleObject(value = "OK")))
  public Response checkLiveness() {
    if (app.getRequestedState() == STARTED) {
      // /start has been called, so the process must still be running. If it has crashed (for
      // example during a long startup), fail the probe so the Pod gets restarted.
      try {
        Optional<Integer> pid = UnixCmds.findPid(app.dbUnixSocketFile.getAbsolutePath());
        if (pid.isPresent() && UnixCmds.isPidRunning(pid.get())) {
          return Response.ok("OK").build();
        }
        logger.warn(
            "Liveness check failed, start was requested but the database process is not running (pid: {})",
            pid.map(String::valueOf).orElse("not found"));
      } catch (IOException e) {
        // NOOP
        logger.error("Unable to read the pid file, " + e.getMessage(), e);
      }
      return Response.serverError().build();
    }
    return Response.ok("OK").build();
  }

  @GET
  @Path("/probes/readiness")
  @Operation(
      summary = "Indicates whether the Cassandra service is ready to service requests",
      operationId = "checkReadiness")
  @Produces(MediaType.TEXT_PLAIN)
  @ApiResponse(
      responseCode = "200",
      description = "Service is ready to handle requests",
      content =
          @Content(
              mediaType = MediaType.TEXT_PLAIN,
              schema = @Schema(implementation = String.class),
              examples = @ExampleObject(value = "OK")))
  @ApiResponse(responseCode = "500", description = "Service is not ready to handle requests")
  public Response checkReadiness() {
    return handle(
        () -> {
          if (!bootStrapped) {
            ResultSet bootstrapped =
                app.cqlService.executeCql(
                    app.dbUnixSocketFile,
                    "SELECT bootstrapped FROM system.local WHERE key = 'local'");
            Row resultBootstrap = bootstrapped.one();
            if (resultBootstrap != null) {
              if ("COMPLETED".equalsIgnoreCase(resultBootstrap.getString("bootstrapped"))) {
                bootStrapped = true;
              }
            }
          }

          ResultSet resultSet =
              app.cqlService.executeCql(app.dbUnixSocketFile, "SELECT * from system.local");
          Row result = resultSet.one();

          if (result != null && bootStrapped) {
            return Response.ok("OK").build();
          } else {
            Response.ResponseBuilder rb = Response.status(Response.Status.INTERNAL_SERVER_ERROR);
            return rb.build();
          }
        });
  }

  @GET
  @Path("/probes/cluster")
  @Operation(
      summary =
          "Indicated whether the Cassandra cluster is able to achieve the specified consistency",
      operationId = "checkClusterConsistency")
  @Produces({MediaType.TEXT_PLAIN, MediaType.APPLICATION_JSON})
  @ApiResponse(
      responseCode = "200",
      description = "Cassandra is able to achieve the specified consistency")
  @ApiResponse(
      responseCode = "500",
      description = "Cassandra is unable to achieve the specified consistency",
      content =
          @Content(
              mediaType = MediaType.APPLICATION_JSON,
              schema = @Schema(implementation = Map.class),
              examples =
                  @ExampleObject(
                      value =
                          "{\n"
                              + "    \"[-8842966077830801609, -7599446072150209635]\": [\n"
                              + "        \"2 replicas required, but only 1 nodes in the ring\"\n"
                              + "    ],\n"
                              + "    \"[-7599446072150209635, -6632081829071674136]\": [\n"
                              + "        \"2 replicas required, but only 1 nodes in the ring\"\n"
                              + "    ]}")))
  public Response checkClusterConsistency(
      @QueryParam(value = "consistency_level") String consistencyLevelStr,
      @QueryParam(value = "rf_per_dc") Integer rfPerDcVal) {
    return handle(
        () -> {
          String consistencyLevel = consistencyLevelStr;
          if (consistencyLevel == null) consistencyLevel = "LOCAL_QUORUM";

          Integer rfPerDc = rfPerDcVal;
          if (rfPerDc == null) rfPerDc = 3;

          ResultSet result =
              app.cqlService.executePreparedStatement(
                  app.dbUnixSocketFile,
                  "CALL NodeOps.checkConsistencyLevel(?, ?)",
                  consistencyLevel,
                  rfPerDc);

          Map<List, List> response = result.one().getMap("result", List.class, List.class);

          if (response.isEmpty()) return Response.ok().build();

          return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
              .entity(jsonMapper.writeValueAsString(response))
              .type(MediaType.APPLICATION_JSON)
              .build();
        });
  }

  @POST
  @Path("/ops/seeds/reload")
  @Operation(
      summary = "Reload the seed node list from the seed provider",
      operationId = "seedReload")
  @Produces(MediaType.APPLICATION_JSON)
  @ApiResponse(
      responseCode = "200",
      description = "List of new seeds after reload",
      content =
          @Content(
              mediaType = MediaType.APPLICATION_JSON,
              schema = @Schema(implementation = String.class),
              examples = @ExampleObject(value = "[127.0.0.1, 127.0.0.2]")))
  public Response seedReload() {
    return handle(
        () -> {
          ResultSet result =
              app.cqlService.executeCql(app.dbUnixSocketFile, "CALL NodeOps.reloadSeeds()");

          List<String> response = result.one().getList("result", String.class);

          return Response.ok(jsonMapper.writeValueAsString(response), MediaType.APPLICATION_JSON)
              .build();
        });
  }

  @POST
  @Path("/ops/executor/job/cancel")
  @Operation(
      summary =
          "Cancels the job with the supplied Job ID. Queued jobs are cancelled immediately. Running"
              + " compaction, cleanup, scrub, upgradesstables, garbagecollect and repair jobs are"
              + " stopped on Cassandra 5.0 and newer, the job status turns to CANCELLED once the"
              + " operation has stopped.",
      operationId = "cancelJob")
  @Produces(MediaType.TEXT_PLAIN)
  @ApiResponse(
      responseCode = "200",
      description = "Queued job was cancelled",
      content =
          @Content(
              mediaType = MediaType.TEXT_PLAIN,
              schema = @Schema(implementation = String.class),
              examples = @ExampleObject(value = "CANCELLED")))
  @ApiResponse(
      responseCode = "202",
      description = "Running job is being stopped",
      content =
          @Content(
              mediaType = MediaType.TEXT_PLAIN,
              schema = @Schema(implementation = String.class),
              examples = @ExampleObject(value = "CANCEL_REQUESTED")))
  @ApiResponse(
      responseCode = "400",
      description = "Running job can not be cancelled",
      content =
          @Content(
              mediaType = MediaType.TEXT_PLAIN,
              schema = @Schema(implementation = String.class),
              examples = @ExampleObject(value = "NOT_CANCELLABLE")))
  @ApiResponse(
      responseCode = "404",
      description = "Job not found",
      content =
          @Content(
              mediaType = MediaType.TEXT_PLAIN,
              schema = @Schema(implementation = String.class),
              examples = @ExampleObject(value = "NOT_FOUND")))
  @ApiResponse(
      responseCode = "409",
      description = "Job has already finished",
      content =
          @Content(
              mediaType = MediaType.TEXT_PLAIN,
              schema = @Schema(implementation = String.class),
              examples = @ExampleObject(value = "ALREADY_FINISHED")))
  public Response cancelJob(
      @Parameter(required = true) @QueryParam(value = "job_id") String jobId) {
    return handle(
        () -> {
          String result =
              ResponseTools.getSingleRowStringResponse(
                  app.dbUnixSocketFile, app.cqlService, "CALL NodeOps.cancelJob(?)", jobId);
          Response.Status status;
          switch (String.valueOf(result)) {
            case "CANCELLED":
              status = Response.Status.OK;
              break;
            case "CANCEL_REQUESTED":
              status = Response.Status.ACCEPTED;
              break;
            case "NOT_CANCELLABLE":
              status = Response.Status.BAD_REQUEST;
              break;
            case "NOT_FOUND":
              status = Response.Status.NOT_FOUND;
              break;
            case "ALREADY_FINISHED":
              status = Response.Status.CONFLICT;
              break;
            default:
              status = Response.Status.INTERNAL_SERVER_ERROR;
              break;
          }
          return Response.status(status).entity(result).build();
        });
  }

  @GET
  @Path("/ops/executor/job")
  @Operation(summary = "Returns Job details for the supplied Job ID", operationId = "getJobStatus")
  @Produces({MediaType.APPLICATION_JSON, MediaType.TEXT_PLAIN})
  @ApiResponse(
      responseCode = "200",
      description = "Map of job details",
      content =
          @Content(
              mediaType = MediaType.APPLICATION_JSON,
              schema = @Schema(implementation = Job.class)))
  @ApiResponse(
      responseCode = "404",
      description = "Job not found",
      content =
          @Content(
              mediaType = MediaType.APPLICATION_JSON,
              schema = @Schema(implementation = Job.class)))
  public Response getJobStatus(
      @Parameter(required = true) @QueryParam(value = "job_id") String jobId) {
    return handle(
        () -> {
          Map<String, String> jobResponse =
              (Map<String, String>)
                  ResponseTools.getSingleRowResponse(
                      app.dbUnixSocketFile, app.cqlService, "CALL NodeOps.getJobStatus(?)", jobId);
          if (jobResponse.isEmpty()) {
            return Response.status(Response.Status.NOT_FOUND).entity(jobResponse).build();
          }

          TypeReference listOfJobStatus = new TypeReference<List<Job.StatusChange>>() {};
          try {
            Job outJob =
                new Job(
                    jobResponse.get("id"),
                    jobResponse.get("type"),
                    jobResponse.get("status"),
                    Long.parseLong(jobResponse.get("submit_time")),
                    Long.parseLong(jobResponse.get("end_time")),
                    jobResponse.get("error"),
                    (List<Job.StatusChange>)
                        jsonMapper.readValue(jobResponse.get("status_changes"), listOfJobStatus));
            return Response.ok(outJob, MediaType.APPLICATION_JSON).build();
          } catch (Exception e) {
            throw new RuntimeException(e);
          }
        });
  }
}
