package com.citymate.reliability;

import static com.citymate.utils.RedisConstants.LOGIN_USER_KEY;
import static com.citymate.utils.RedisConstants.LOGIN_USER_TTL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

import com.citymate.dto.UserDTO;
import com.citymate.utils.RefreshTokenInterceptor;
import com.citymate.utils.UserHolder;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.mockito.Mockito;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RefreshTokenInterceptorTest {
  private static final String TOKEN = "test-session";
  private static final String KEY = LOGIN_USER_KEY + TOKEN;
  private final StringRedisTemplate redis =
      Mockito.mock(StringRedisTemplate.class, Answers.RETURNS_DEEP_STUBS);
  private final RefreshTokenInterceptor interceptor = new RefreshTokenInterceptor(redis);
  private final MockHttpServletResponse response = new MockHttpServletResponse();
  private final Object handler = new Object();

  @AfterEach
  void clearIdentity() {
    UserHolder.removeUser();
  }

  @Test
  void requestWithoutTokenClearsThreadIdentity() throws Exception {
    UserDTO previous = new UserDTO();
    previous.setId(5L);
    UserHolder.saveUser(previous);

    interceptor.preHandle(new MockHttpServletRequest(), response, handler);

    assertNull(UserHolder.getUser());
  }

  @Test
  void failedRenewalLeavesThreadWithoutIdentity() throws Exception {
    MockHttpServletRequest request = sessionRequest();
    when(redis.expire(KEY, LOGIN_USER_TTL, TimeUnit.MINUTES))
        .thenThrow(new DataAccessResourceFailureException("Redis unavailable"));

    assertFalse(interceptor.preHandle(request, response, handler));
    assertEquals(503, response.getStatus());
    assertNull(UserHolder.getUser());
  }

  @Test
  void redisReadTimeoutReturnsServiceUnavailableWithoutIdentity() throws Exception {
    MockHttpServletRequest request = sessionRequest();
    when(redis.opsForHash().entries(KEY)).thenThrow(new QueryTimeoutException("Redis timeout"));
    assertFalse(interceptor.preHandle(request, response, handler));
    assertEquals(503, response.getStatus());
    assertNull(UserHolder.getUser());
  }

  @Test
  void redisUnavailableDuringRenewalReturnsServiceUnavailableWithoutIdentity() throws Exception {
    MockHttpServletRequest request = sessionRequest();
    when(redis.expire(KEY, LOGIN_USER_TTL, TimeUnit.MINUTES))
        .thenThrow(new RedisConnectionFailureException("Redis unavailable"));
    assertFalse(interceptor.preHandle(request, response, handler));
    assertEquals(503, response.getStatus());
    assertNull(UserHolder.getUser());
  }

  @Test
  void publicCatalogContinuesAnonymouslyWhenRedisIsUnavailable() throws Exception {
    MockHttpServletRequest request = sessionRequest();
    request.setMethod("GET");
    request.setRequestURI("/voucher/catalog");
    when(redis.opsForHash().entries(KEY)).thenThrow(new QueryTimeoutException("Redis timeout"));
    assertTrue(interceptor.preHandle(request, response, handler));
    assertEquals(200, response.getStatus());
    assertNull(UserHolder.getUser());
  }

  @Test
  void disappearedSessionDoesNotBindIdentity() throws Exception {
    MockHttpServletRequest request = sessionRequest();
    when(redis.expire(KEY, LOGIN_USER_TTL, TimeUnit.MINUTES)).thenReturn(false);

    interceptor.preHandle(request, response, handler);

    assertNull(UserHolder.getUser());
  }

  @Test
  void renewedSessionBindsIdentityUntilCompletion() throws Exception {
    MockHttpServletRequest request = sessionRequest();
    when(redis.expire(KEY, LOGIN_USER_TTL, TimeUnit.MINUTES)).thenReturn(true);

    interceptor.preHandle(request, response, handler);
    assertEquals(7L, UserHolder.getUser().getId());

    interceptor.afterCompletion(request, response, handler, null);
    assertNull(UserHolder.getUser());
  }

  private MockHttpServletRequest sessionRequest() {
    when(redis.opsForHash().entries(KEY)).thenReturn(Collections.singletonMap("id", "7"));
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.addHeader("Authorization", TOKEN);
    return request;
  }
}
