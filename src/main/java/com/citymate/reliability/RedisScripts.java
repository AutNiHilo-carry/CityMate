package com.citymate.reliability;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.util.StreamUtils;
import org.springframework.util.StringUtils;

/** Deployment scripts are immutable snapshots; redeploy to apply changes. */
public final class RedisScripts {
  private RedisScripts() {}

  public static DefaultRedisScript<Long> number(String path) {
    return number(new ClassPathResource(path));
  }

  public static DefaultRedisScript<List> list(String path) {
    return load(new ClassPathResource(path), List.class);
  }

  static DefaultRedisScript<Long> number(Resource resource) {
    return load(resource, Long.class);
  }

  private static <T> DefaultRedisScript<T> load(Resource resource, Class<T> resultType) {
    try (InputStream input = resource.getInputStream()) {
      String text = StreamUtils.copyToString(input, StandardCharsets.UTF_8);
      if (!StringUtils.hasText(text)) {
        throw new IllegalStateException("Empty Redis script: " + resource.getDescription());
      }
      DefaultRedisScript<T> script = new DefaultRedisScript<>(text, resultType);
      // Compute once while loading, before publishing the instance to request threads.
      script.getSha1();
      return script;
    } catch (IOException failure) {
      throw new IllegalStateException(
          "Cannot load Redis script: " + resource.getDescription(), failure);
    }
  }
}
