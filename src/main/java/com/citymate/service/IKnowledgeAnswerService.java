package com.citymate.service;

import com.citymate.dto.KnowledgeSearchRequest;
import com.citymate.dto.Result;
import java.util.Map;

public interface IKnowledgeAnswerService {
  Result<Map<String, Object>> answer(KnowledgeSearchRequest request);
}
