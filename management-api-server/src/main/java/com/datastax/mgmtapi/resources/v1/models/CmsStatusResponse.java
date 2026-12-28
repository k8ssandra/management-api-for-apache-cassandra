/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package com.datastax.mgmtapi.resources.v1.models;

import com.datastax.mgmtapi.resources.models.ReplicationSetting;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/** Cluster Metadata Service as seen by the node which was asked. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CmsStatusResponse {

  @JsonProperty(value = "service_state", required = true)
  @Schema(
      description =
          "GOSSIP if the CMS has not been initialized, LOCAL if this node is a CMS member, REMOTE if it is not",
      example = "LOCAL")
  public final String serviceState;

  @JsonProperty("cms_id")
  public final String cmsId;

  @JsonProperty(value = "members", required = true)
  public final List<Member> members;

  @JsonProperty(value = "replication_settings", required = true)
  @Schema(description = "Requested number of CMS members in each datacenter")
  public final List<ReplicationSetting> replicationSettings;

  @JsonProperty(value = "is_member", required = true)
  public final boolean member;

  @JsonProperty(value = "needs_reconfiguration", required = true)
  @Schema(
      description =
          "True if the members do not match replication_settings. This is false right after the initialization, even though the CMS then has only a single member.")
  public final boolean needsReconfiguration;

  @JsonProperty(value = "is_migrating", required = true)
  @Schema(description = "True while an initialization is in progress or was interrupted")
  public final boolean migrating;

  @JsonProperty("initiator")
  @Schema(description = "Address of the node which started the unfinished initialization")
  public final String initiator;

  @JsonProperty(value = "epoch", required = true)
  public final long epoch;

  @JsonProperty(value = "local_pending", required = true)
  @Schema(description = "Metadata changes this node has received but not yet applied")
  public final int localPending;

  @JsonProperty(value = "commits_paused", required = true)
  public final boolean commitsPaused;

  @JsonProperty("reconfiguration")
  @Schema(description = "Unfinished reconfiguration, missing if there is none")
  public final Reconfiguration reconfiguration;

  @JsonCreator
  public CmsStatusResponse(
      @JsonProperty("service_state") String serviceState,
      @JsonProperty("cms_id") String cmsId,
      @JsonProperty("members") List<Member> members,
      @JsonProperty("replication_settings") List<ReplicationSetting> replicationSettings,
      @JsonProperty("is_member") boolean member,
      @JsonProperty("needs_reconfiguration") boolean needsReconfiguration,
      @JsonProperty("is_migrating") boolean migrating,
      @JsonProperty("initiator") String initiator,
      @JsonProperty("epoch") long epoch,
      @JsonProperty("local_pending") int localPending,
      @JsonProperty("commits_paused") boolean commitsPaused,
      @JsonProperty("reconfiguration") Reconfiguration reconfiguration) {
    this.serviceState = serviceState;
    this.cmsId = cmsId;
    this.members = members;
    this.replicationSettings = replicationSettings;
    this.member = member;
    this.needsReconfiguration = needsReconfiguration;
    this.migrating = migrating;
    this.initiator = initiator;
    this.epoch = epoch;
    this.localPending = localPending;
    this.commitsPaused = commitsPaused;
    this.reconfiguration = reconfiguration;
  }

  @Schema(name = "CmsMember")
  public static class Member {
    @JsonProperty(value = "node_id", required = true)
    public final String nodeId;

    @JsonProperty(value = "address", required = true)
    @Schema(example = "10.244.1.4:7000")
    public final String address;

    @JsonCreator
    public Member(@JsonProperty("node_id") String nodeId, @JsonProperty("address") String address) {
      this.nodeId = nodeId;
      this.address = address;
    }
  }

  @Schema(name = "CmsReconfiguration")
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public static class Reconfiguration {
    @JsonProperty("active")
    @Schema(description = "Address of the node being added at the moment")
    public final String active;

    @JsonProperty(value = "additions", required = true)
    @Schema(description = "Addresses of nodes still to be added")
    public final List<String> additions;

    @JsonProperty(value = "removals", required = true)
    @Schema(description = "Addresses of nodes still to be removed")
    public final List<String> removals;

    @JsonCreator
    public Reconfiguration(
        @JsonProperty("active") String active,
        @JsonProperty("additions") List<String> additions,
        @JsonProperty("removals") List<String> removals) {
      this.active = active;
      this.additions = additions;
      this.removals = removals;
    }
  }
}
