package com.citymate.knowledge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.citymate.dto.UserDTO;
import com.citymate.reliability.AccessGuard;
import com.citymate.reliability.RateLimiter;
import com.citymate.utils.UserHolder;
import io.lettuce.core.RedisCommandTimeoutException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

class KnowledgeAccessTest {
  private final RateLimiter limiter = mock(RateLimiter.class);
  private final AccessGuard guard = new AccessGuard(limiter);

  @AfterEach
  void clear() {
    UserHolder.removeUser();
  }

  @Test
  void publicReadIsLimitedAndDoesNotGrantPublicationRights() throws Exception {
    ReflectionTestUtils.setField(guard, "admins", "");
    when(limiter.allow(anyString(), anyInt(), anyLong())).thenReturn(true);
    assertTrue(
        guard.preHandle(
            new MockHttpServletRequest("GET", "/knowledge/search"),
            new MockHttpServletResponse(),
            new Object()));
    MockHttpServletResponse anonymous = new MockHttpServletResponse();
    assertFalse(
        guard.preHandle(
            new MockHttpServletRequest("POST", "/ops/knowledge"), anonymous, new Object()));
    assertEquals(401, anonymous.getStatus());
    UserDTO user = new UserDTO();
    user.setId(7L);
    UserHolder.saveUser(user);
    MockHttpServletResponse ordinary = new MockHttpServletResponse();
    assertFalse(
        guard.preHandle(
            new MockHttpServletRequest("POST", "/ops/knowledge"), ordinary, new Object()));
    assertEquals(403, ordinary.getStatus());
    ReflectionTestUtils.setField(guard, "admins", "7");
    assertTrue(
        guard.preHandle(
            new MockHttpServletRequest("POST", "/ops/knowledge"),
            new MockHttpServletResponse(),
            new Object()));
  }

  @Test
  void publicKnowledgeReadCanBeThrottled() throws Exception {
    when(limiter.allow(anyString(), anyInt(), anyLong())).thenReturn(false);
    MockHttpServletResponse response = new MockHttpServletResponse();
    assertFalse(
        guard.preHandle(
            new MockHttpServletRequest("GET", "/knowledge/search"), response, new Object()));
    assertEquals(429, response.getStatus());
  }

  @Test
  void redisFailureLeavesBoundedKnowledgeReadsAcrossAddresses() throws Exception {
    when(limiter.allow(anyString(), anyInt(), anyLong()))
        .thenThrow(new RedisConnectionFailureException("Redis unavailable"));
    for (int ip = 1; ip <= 5; ip++) {
      for (int count = 0; count < 6; count++) {
        assertEquals(200, requestStatus("GET", "/knowledge/search", "192.0.2." + ip));
      }
      assertEquals(429, requestStatus("HEAD", "/knowledge/sources/faq", "192.0.2." + ip));
    }
    assertEquals(429, requestStatus("GET", "/knowledge/search", "192.0.2.6"));
    ReflectionTestUtils.setField(
        guard, "degradedKnowledgeWindowStarted", System.nanoTime() - TimeUnit.MINUTES.toNanos(1));
    assertEquals(200, requestStatus("GET", "/knowledge/search", "192.0.2.1"));
  }

  @Test
  void onlyRedisTimeoutsActivateDegradedKnowledgeLimit() throws Exception {
    QueryTimeoutException redisTimeout =
        new QueryTimeoutException("Redis timeout", new RedisCommandTimeoutException("test"));
    when(limiter.allow(anyString(), anyInt(), anyLong()))
        .thenThrow(redisTimeout)
        .thenThrow(new QueryTimeoutException("unrelated timeout"));
    assertEquals(200, requestStatus("GET", "/knowledge/sources/faq", "192.0.2.1"));
    assertThrows(
        QueryTimeoutException.class,
        () -> requestStatus("GET", "/knowledge/sources/faq", "192.0.2.1"));
  }

  @Test
  void redisFailureDoesNotEnableModelCallsAuthenticationOrSeckill() throws Exception {
    when(limiter.allow(anyString(), anyInt(), anyLong()))
        .thenThrow(new RedisConnectionFailureException("Redis unavailable"));
    assertEquals(401, requestStatus("POST", "/knowledge/answer", "192.0.2.1"));
    assertThrows(
        RedisConnectionFailureException.class,
        () -> requestStatus("POST", "/user/login", "192.0.2.1"));

    UserDTO user = new UserDTO();
    user.setId(7L);
    UserHolder.saveUser(user);
    assertThrows(
        RedisConnectionFailureException.class,
        () -> requestStatus("POST", "/knowledge/answer", "192.0.2.1"));
    assertThrows(
        RedisConnectionFailureException.class,
        () -> requestStatus("POST", "/voucher-order/seckill/10", "192.0.2.1"));
  }

  private int requestStatus(String method, String path, String address) throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest(method, path);
    request.setRemoteAddr(address);
    MockHttpServletResponse response = new MockHttpServletResponse();
    boolean allowed = guard.preHandle(request, response, new Object());
    assertEquals(allowed, response.getStatus() == 200);
    return response.getStatus();
  }
}
