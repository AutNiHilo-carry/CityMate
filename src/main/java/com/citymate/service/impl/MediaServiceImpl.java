package com.citymate.service.impl;

import cn.hutool.core.util.StrUtil;
import com.citymate.dto.Result;
import com.citymate.mapper.MediaMapper;
import com.citymate.reliability.MediaStorage;
import com.citymate.service.IBusinessOutboxService;
import com.citymate.service.IMediaService;
import com.citymate.utils.SystemConstants;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.UUID;
import javax.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

@Slf4j
@Service
public class MediaServiceImpl implements IMediaService {

  @Resource
  private MediaMapper mediaMapper;

  private final TransactionTemplate transactions;
  private final IBusinessOutboxService outbox;

  public MediaServiceImpl(TransactionTemplate transactions, IBusinessOutboxService outbox) {
    this.transactions = transactions;
    this.outbox = outbox;
  }

  private SortedSet<String> paths(String images) {
    SortedSet<String> paths = new TreeSet<>();
    for (String path : images.split(",")) {
      if (!path.isEmpty()) {
        paths.add(MediaStorage.normalize(path));
      }
    }
    return paths;
  }

  @Override
  public boolean lockOwnedImages(String images, long user) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("图片引用需要业务事务");
    }
    try {
      // All publishers lock paths in the same order; deletion locks the same owner row.
      for (String path : paths(images)) {
        List<Map<String, Object>> rows = mediaMapper.selectOwnerForUpdate(path);
        if (rows.isEmpty()
            || ((Number) rows.get(0).get("user_id")).longValue() != user
            || !"ACTIVE".equals(rows.get(0).get("state"))) {
          return false;
        }
      }
      return true;
    } catch (IllegalArgumentException invalid) {
      return false;
    }
  }

  @Override
  public void attach(long blog, String images) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("图片引用需要业务事务");
    }
    for (String path : paths(images)) {
      mediaMapper.insertBlogReference(blog, path);
    }
  }

  @Override
  public Result delete(String input, long user) {
    final String path;
    try {
      path = MediaStorage.normalize(input);
    } catch (IllegalArgumentException invalid) {
      return Result.fail(invalid.getMessage());
    }
    return transactions.execute(
        tx -> {
          List<Map<String, Object>> rows = mediaMapper.selectOwnerForUpdate(path);
          if (rows.isEmpty() || ((Number) rows.get(0).get("user_id")).longValue() != user) {
            return Result.fail("图片不存在或无权删除");
          }
          if (!"ACTIVE".equals(rows.get(0).get("state"))) {
            return Result.ok();
          }
          if (!mediaMapper.selectReferencesForUpdate(path).isEmpty()) {
            return Result.fail("图片已用于笔记，不能直接删除");
          }
          mediaMapper.markDeleting(path);
          outbox.appendMediaDeletionEvent(path, user);
          return Result.ok();
        });
  }

  @Value("${hmdp.upload-dir:" + SystemConstants.DEFAULT_IMAGE_UPLOAD_DIR + "}")
  private String uploadDir;

  @Value("${citymate.media.max-uploads-per-user:100}")
  private int maxUploads;

  @Scheduled(fixedDelay = 60000)
  public void recoverAbandonedUploads() {
    for (String path : mediaMapper.selectAbandonedUploads()) {
      try {
        transactions.executeWithoutResult(
            tx -> {
              List<Map<String, Object>> rows = mediaMapper.selectOwnerForUpdate(path);
              if (!rows.isEmpty() && "UPLOADING".equals(rows.get(0).get("state"))) {
                long user = ((Number) rows.get(0).get("user_id")).longValue();
                mediaMapper.markDeleting(path);
                outbox.appendMediaDeletionEvent(path, user);
              }
            });
      } catch (RuntimeException failure) {
        log.warn("中断上传回收失败：{}", path, failure);
      }
    }
  }

  @Override
  public Result upload(MultipartFile image, long user) {
    try {
      // 获取原始文件名称
      String originalFilename = image.getOriginalFilename();
      if (image.isEmpty()
          || image.getSize() > 5000000
          || originalFilename == null
          || !originalFilename.toLowerCase().matches(".*\\.(jpg|jpeg|png|webp)$")) {
        return Result.fail("图片类型或大小不合法");
      }
      byte[] signature = new byte[12];
      try (InputStream stream = image.getInputStream()) {
        if (stream.read(signature) < 12) {
          return Result.fail("图片内容不合法");
        }
      }
      String lower = originalFilename.toLowerCase(Locale.ROOT);
      boolean valid =
          (lower.endsWith(".png")
                  && signature[0] == (byte) 137
                  && signature[1] == 80
                  && signature[2] == 78
                  && signature[3] == 71)
              || ((lower.endsWith(".jpg") || lower.endsWith(".jpeg"))
                  && signature[0] == (byte) 255
                  && signature[1] == (byte) 216
                  && signature[2] == (byte) 255)
              || (lower.endsWith(".webp")
                  && new String(signature, 0, 4, StandardCharsets.US_ASCII).equals("RIFF")
                  && new String(signature, 8, 4, StandardCharsets.US_ASCII).equals("WEBP"));
      if (!valid) {
        return Result.fail("文件内容与图片类型不匹配");
      }
      String fileName = createNewFileName(lower);
      return storeUpload(image, fileName, user);
    } catch (IOException e) {
      throw new RuntimeException("文件上传失败", e);
    }
  }

  private Result storeUpload(MultipartFile image, String path, long user) {
    Result reserved =
        transactions.execute(
            tx -> {
              // Locking the account serializes quota checks across concurrent uploads.
              if (mediaMapper.lockUploader(user) == null) {
                return Result.fail("用户不存在");
              }
              if (mediaMapper.countStoredUploads(user) >= maxUploads) {
                return Result.fail("图片上传数量已达上限，请先删除未使用的图片");
              }
              mediaMapper.reserveUpload(path, user);
              return Result.ok();
            });
    if (!Boolean.TRUE.equals(reserved.getSuccess())) {
      return reserved;
    }
    return transactions.execute(
        tx -> {
          // Hold the same row as recovery while materializing the reserved file.
          List<Map<String, Object>> rows = mediaMapper.selectOwnerForUpdate(path);
          if (rows.isEmpty() || !"UPLOADING".equals(rows.get(0).get("state"))) {
            return Result.fail("上传已失效，请重试");
          }
          File target = new File(uploadDir, path.substring(1));
          try {
            Files.createDirectories(target.toPath().getParent());
            image.transferTo(target);
          } catch (IOException failure) {
            throw new UncheckedIOException("文件上传失败", failure);
          }
          if (mediaMapper.markActive(path) != 1) {
            throw new IllegalStateException("上传登记失败");
          }
          return Result.ok(path);
        });
  }

  private String createNewFileName(String originalFilename) {
    // 获取后缀
    String suffix = StrUtil.subAfter(originalFilename, ".", true);
    // 生成目录
    String name = UUID.randomUUID().toString();
    int hash = name.hashCode();
    int d1 = hash & 0xF;
    int d2 = (hash >> 4) & 0xF;
    return StrUtil.format("/blogs/{}/{}/{}.{}", d1, d2, name, suffix);
  }
}
