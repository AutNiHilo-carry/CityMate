package com.citymate.service;

import com.citymate.dto.AgentQueryRequest;
import com.citymate.dto.Result;
import java.util.Map;

/** Authenticated, bounded query orchestration; no business writes. */
public interface IReadOnlyAgentService {
  boolean allowClient(String address);

  Result<Map<String, Object>> query(AgentQueryRequest request);
}
