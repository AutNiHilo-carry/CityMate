package com.citymate.reliability;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.matches;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.citymate.dto.LoginFormDTO;
import com.citymate.service.impl.UserServiceImpl;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

class LoginCodeTest {
  @Test
  void defaultConfigurationDoesNotIssueDemoCodes() {
    UserServiceImpl service = new UserServiceImpl();
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    RateLimiter limiter = mock(RateLimiter.class);
    ReflectionTestUtils.setField(service, "stringRedisTemplate", redis);
    ReflectionTestUtils.setField(service, "rateLimiter", limiter);

    assertFalse(service.sendCode("13800000000", null).getSuccess());
    LoginFormDTO form = new LoginFormDTO();
    form.setPhone("13800000000");
    form.setCode("123456");
    assertFalse(service.login(form, null).getSuccess());

    verifyNoInteractions(redis, limiter);
  }

  @Test
  void enabledDemoIssuesExpiringCode() {
    UserServiceImpl service = new UserServiceImpl();
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    RateLimiter limiter = mock(RateLimiter.class);
    @SuppressWarnings("unchecked")
    ValueOperations<String, String> values = mock(ValueOperations.class);
    ReflectionTestUtils.setField(service, "stringRedisTemplate", redis);
    ReflectionTestUtils.setField(service, "rateLimiter", limiter);
    ReflectionTestUtils.setField(service, "demoCodeEnabled", true);
    when(limiter.allow("code-phone:13800000000", 1, 60000)).thenReturn(true);
    when(redis.opsForValue()).thenReturn(values);

    assertTrue(service.sendCode("13800000000", null).getSuccess());

    verify(values).set(
        eq("login:code:13800000000"), matches("[0-9]{6}"), eq(2L), eq(TimeUnit.MINUTES));
  }

  @Test
  void sendAndLoginAreLimitedBeforeGeneratingOrConsumingCode() {
    UserServiceImpl service = new UserServiceImpl();
    RateLimiter limiter = mock(RateLimiter.class);
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    ReflectionTestUtils.setField(service, "rateLimiter", limiter);
    ReflectionTestUtils.setField(service, "stringRedisTemplate", redis);
    ReflectionTestUtils.setField(service, "demoCodeEnabled", true);
    assertFalse(service.sendCode("13800000000", null).getSuccess());
    LoginFormDTO form = new LoginFormDTO();
    form.setPhone("13800000000");
    form.setCode("123456");
    assertFalse(service.login(form, null).getSuccess());
    verifyNoInteractions(redis);
  }
}
