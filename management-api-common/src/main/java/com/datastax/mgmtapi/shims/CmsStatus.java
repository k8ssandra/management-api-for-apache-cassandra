/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package com.datastax.mgmtapi.shims;

import java.util.List;
import java.util.Map;

/**
 * This node's view of the Cluster Metadata Service (CMS), introduced in Cassandra 6.0.
 *
 * <p>The RPC layer serializes every public field as a result column of the same name, so field
 * names are part of the contract with the REST server.
 */
public class CmsStatus {
  /** GOSSIP until the CMS has been initialized, after that LOCAL (CMS member) or REMOTE. */
  public String serviceState;

  public String cmsId;

  /** Node id to address (with port) of each current CMS member. */
  public Map<String, String> members;

  /** Requested number of CMS members per datacenter. Empty until the CMS has been initialized. */
  public Map<String, Integer> replication;

  public boolean member;
  public boolean needsReconfiguration;
  public boolean migrating;

  /** Address of the node which started a still unfinished initialization, null if there is none. */
  public String initiator;

  public long epoch;
  public int localPending;
  public boolean commitsPaused;

  public boolean reconfiguring;

  /** Address of the node currently being added to the CMS, null if there is none. */
  public String reconfigurationActive;

  public List<String> reconfigurationAdditions;
  public List<String> reconfigurationRemovals;
}
