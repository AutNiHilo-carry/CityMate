package com.citymate.reliability;

import cn.hutool.json.JSONUtil;
import com.citymate.dto.Result;
import com.citymate.service.IOperationAuditService;
import com.citymate.utils.UserHolder;
import io.lettuce.core.RedisCommandTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.annotation.Resource;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.util.UrlPathHelper;

@Component
public class AccessGuard implements HandlerInterceptor {
  private static final UrlPathHelper PATHS = new UrlPathHelper();
  private static final long DEGRADED_KNOWLEDGE_WINDOW = TimeUnit.MINUTES.toNanos(1);
  private static final int DEGRADED_KNOWLEDGE_PER_IP = 6;
  private static final int DEGRADED_KNOWLEDGE_TOTAL = 30;

  @Resource
  private IOperationAuditService operationAuditService;

  private final RateLimiter limits;
  private final Map<String, Integer> degradedKnowledgeByIp = new HashMap<>();
  private long degradedKnowledgeWindowStarted = System.nanoTime();
  private int degradedKnowledgeTotal;

  @Value("${citymate.catalog-admin-ids:}")
  private String admins;

  @Value("${hmdp.monitor-token:}")
  private String monitorToken;

  public AccessGuard(RateLimiter limits) {
    this.limits = limits;
  }

  public boolean isAdmin() {
    return UserHolder.getUser() != null
        && Arrays.stream(admins.split(","))
            .map(String::trim)
            .anyMatch(id -> id.equals(UserHolder.getUser().getId().toString()));
  }

  @Override
  public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler)
      throws Exception {
    String path = PATHS.getPathWithinApplication(req);
    String method = req.getMethod();
    if (path.equals("/actuator/prometheus")
        && "GET".equals(method)
        && monitorToken != null
        && !monitorToken.isEmpty()) {
      String authorization = req.getHeader("Authorization");
      if (authorization != null
          && MessageDigest.isEqual(
              ("Bearer " + monitorToken).getBytes(StandardCharsets.UTF_8),
              authorization.getBytes(StandardCharsets.UTF_8))) {
        return true;
      }
    }
    boolean read = "GET".equals(method) || "HEAD".equals(method);
    boolean experiencePublic =
        (read
                && (path.equals("/experience/capabilities")
                    || path.equals("/experience/cache")
                    || path.equals("/experience/visits")))
            || ("POST".equals(method) && path.equals("/experience/visits"));
    if (path.startsWith("/experience/")
        && !limits.allow("experience-ip:" + req.getRemoteAddr(), 60, 60000)) {
      return reject(res, 429, "体验请求较多，请稍后重试");
    }
    if (read && isPublicKnowledgeRead(path) && !allowPublicKnowledgeRead(req.getRemoteAddr())) {
      return reject(res, 429, "知识查询较多，请稍后重试");
    }
    boolean login = path.equals("/user/code") || path.equals("/user/login");
    if (!isPublicRead(req) && !experiencePublic && !login && UserHolder.getUser() == null) {
      return reject(res, 401, "请先登录");
    }
    if ("POST".equals(method) && path.equals("/knowledge/answer")) {
      if (!limits.allow("knowledge-answer-user:" + UserHolder.getUser().getId(), 6, 60000)
          || !limits.allow("knowledge-answer-ip:" + req.getRemoteAddr(), 12, 60000)) {
        return reject(res, 429, "问答请求较多，请稍后重试");
      }
    }
    if ((path.startsWith("/ops/")
            || path.equals("/actuator/prometheus")
            || (!read && (path.equals("/shop") || path.startsWith("/shop/"))))
        && !isAdmin()) {
      return reject(res, 403, "当前账号没有管理权限");
    }
    if (login && !limits.allow("auth-ip:" + req.getRemoteAddr(), 30, 60000)) {
      return reject(res, 429, "请求过于频繁");
    }
    if ("POST".equals(method)
        && path.equals("/assistant/claim-ticket")
        && !limits.allow("claim-ticket-user:" + UserHolder.getUser().getId(), 20, 60000)) {
      return reject(res, 429, "确认请求较多，请稍后再试");
    }
    if (path.startsWith("/voucher-order/seckill/") && !read) {
      if (!limits.allow("claim-user:" + UserHolder.getUser().getId(), 10, 1000)
          || !limits.allow("claim-global", 1000, 1000)) {
        return reject(res, 429, "抢购繁忙，请稍后重试");
      }
    }
    if (read
        && path.startsWith("/voucher-order/")
        && !limits.allow("order-read:" + UserHolder.getUser().getId(), 30, 1000)) {
      return reject(res, 429, "查询过于频繁");
    }
    return true;
  }

  private boolean allowPublicKnowledgeRead(String address) {
    try {
      return limits.allow("knowledge-ip:" + address, 60, 60000);
    } catch (RedisConnectionFailureException | QueryTimeoutException unavailable) {
      if (unavailable instanceof QueryTimeoutException
          && !(unavailable.getMostSpecificCause() instanceof RedisCommandTimeoutException)) {
        throw unavailable;
      }
      return allowDegradedKnowledgeRead(address);
    }
  }

  private synchronized boolean allowDegradedKnowledgeRead(String address) {
    long now = System.nanoTime();
    if (now - degradedKnowledgeWindowStarted >= DEGRADED_KNOWLEDGE_WINDOW) {
      degradedKnowledgeWindowStarted = now;
      degradedKnowledgeTotal = 0;
      degradedKnowledgeByIp.clear();
    }
    int used = degradedKnowledgeByIp.getOrDefault(address, 0);
    if (degradedKnowledgeTotal >= DEGRADED_KNOWLEDGE_TOTAL
        || used >= DEGRADED_KNOWLEDGE_PER_IP) {
      return false;
    }
    // Store only successful admissions, bounding the map by the per-instance budget.
    degradedKnowledgeByIp.put(address, used + 1);
    degradedKnowledgeTotal++;
    return true;
  }

  private static boolean isPublicKnowledgeRead(String path) {
    return path.equals("/knowledge/search") || path.startsWith("/knowledge/sources/");
  }

  public static boolean isPublicRead(HttpServletRequest request) {
    String method = request.getMethod();
    String path = PATHS.getPathWithinApplication(request);
    boolean read = "GET".equals(method) || "HEAD".equals(method);
    return
        read
            && (path.startsWith("/shop/")
                || path.startsWith("/shop-type/")
                || path.startsWith("/voucher/")
                || isPublicKnowledgeRead(path)
                || path.equals("/blog/hot")
                || path.equals("/blog/of/shop")
                || path.equals("/blog/search")
                || path.equals("/actuator/health"));
  }

  private boolean reject(HttpServletResponse res, int status, String text) throws Exception {
    res.setStatus(status);
    res.setContentType("application/json;charset=UTF-8");
    res.getWriter().write(JSONUtil.toJsonStr(Result.fail(text)));
    return false;
  }

  @Override
  public void afterCompletion(
      HttpServletRequest req, HttpServletResponse res, Object handler, Exception ex) {
    String path = PATHS.getPathWithinApplication(req);
    if (!(path.startsWith("/ops/") || path.equals("/shop")) || "GET".equals(req.getMethod())) {
      return;
    }
    // No request body, authentication token or personal text is stored in the audit.
    operationAuditService.recordAudit(
        UserHolder.getUser() == null ? null : UserHolder.getUser().getId(),
        req.getMethod(),
        path,
        res.getStatus());
  }
}
