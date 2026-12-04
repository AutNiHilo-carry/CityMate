package com.citymate.service;

import com.citymate.dto.Result;
import java.util.Map;

public interface IVoucherBrowseService {
  Result search(String keyword, Long typeId, Long shopId, Integer page, Integer size);

  Result shops(Long typeId);

  Result<Map<String, Object>> preview(Long shopId, Long voucherId);
}
