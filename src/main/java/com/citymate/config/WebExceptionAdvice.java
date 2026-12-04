package com.citymate.config;

import com.citymate.dto.Result;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@Slf4j
@RestControllerAdvice
public class WebExceptionAdvice {

  @ExceptionHandler({DataAccessResourceFailureException.class, QueryTimeoutException.class})
  public ResponseEntity<Result> handleDependencyUnavailable(RuntimeException failure) {
    log.warn("Request dependency unavailable: {}", failure.getClass().getSimpleName());
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
        .body(Result.fail("服务暂时不可用，请稍后重试"));
  }

  @ExceptionHandler(RuntimeException.class)
  public Result handleRuntimeException(RuntimeException e) {
    log.error(e.toString(), e);
    return Result.fail("服务器异常");
  }
}
