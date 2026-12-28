/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package com.datastax.mgmtapi.resources.v1.models;

import com.datastax.mgmtapi.resources.models.ReplicationSetting;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

public class CmsReconfigureRequest {
  @JsonProperty(value = "replication_settings", required = true)
  @Schema(
      description =
          "Number of CMS members in each datacenter. Datacenters which are not listed get no members.")
  public final List<ReplicationSetting> replicationSettings;

  @JsonCreator
  public CmsReconfigureRequest(
      @JsonProperty("replication_settings") List<ReplicationSetting> replicationSettings) {
    this.replicationSettings = replicationSettings;
  }
}
