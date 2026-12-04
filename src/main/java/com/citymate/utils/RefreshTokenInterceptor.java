package com.citymate.utils;

import static com.citymate.utils.RedisConstants.LOGIN_USER_KEY;
import static com.citymate.utils.RedisConstants.LOGIN_USER_TTL;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONUtil;
import com.citymate.dto.Result;
import com.citymate.dto.UserDTO;
import com.citymate.reliability.AccessGuard;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.servlet.HandlerInterceptor;

public class RefreshTokenInterceptor implements HandlerInterceptor {

  private final StringRedisTemplate stringRedisTemplate;

  public RefreshTokenInterceptor(StringRedisTemplate stringRedisTemplate) {
    this.stringRedisTemplate = stringRedisTemplate;
  }

  @Override
  public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
      throws Exception {
    UserHolder.removeUser();
    String token = request.getHeader("authorization");
    if (StrUtil.isBlank(token)) {
      return true;
    }

    String key = LOGIN_USER_KEY + token;
    try {
      Map<Object, Object> userMap = stringRedisTemplate.opsForHash().entries(key);
      if (userMap.isEmpty()) {
        return true;
      }

      UserDTO user = BeanUtil.fillBeanWithMap(userMap, new UserDTO(), false);
      // Bind identity only after Redis confirms the session still exists.
      if (Boolean.TRUE.equals(stringRedisTemplate.expire(key, LOGIN_USER_TTL, TimeUnit.MINUTES))) {
        UserHolder.saveUser(user);
      }
      return true;
    } catch (DataAccessResourceFailureException | QueryTimeoutException unavailable) {
      if (AccessGuard.isPublicRead(request)) {
        // Only already-public routes can proceed without a verified session.
        return true;
      }
      response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
      response.setContentType("application/json;charset=UTF-8");
      response.getWriter().write(JSONUtil.toJsonStr(Result.fail("会话服务暂时不可用，请稍后重试")));
      return false;
    }
  }

  @Override
  public void afterCompletion(
      HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex)
      throws Exception {
    // 移除用户
    UserHolder.removeUser();
  }
}
